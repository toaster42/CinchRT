package com.cinchrt.app.termux

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import androidx.core.content.ContextCompat
import com.cinchrt.app.workspace.TermuxBridgeConstants
import com.cinchrt.app.workspace.VerifiableCommandExecutor
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android [CommandExecutor] dispatching non-shell commands to Termux's `RunCommandService`
 * via explicit Intents and nonce-protected one-shot `PendingIntent` callbacks.
 */
class TermuxCommandBridge(
    context: Context,
    private val secureRandom: SecureRandom = SecureRandom(),
    private val nanoTimeProvider: () -> Long = System::nanoTime,
) : VerifiableCommandExecutor {

    private val appContext: Context = context.applicationContext ?: context
    private val externalAppsBlocked = AtomicBoolean(false)
    private val externalAppsConfirmed = AtomicBoolean(false)
    private val requestCodeGenerator = AtomicInteger(1)

    override suspend fun checkEnvironment(): TermuxEnvironmentStatus {
        if (!isTermuxInstalled()) {
            return TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.TERMUX_NOT_INSTALLED,
                termuxInstalled = false,
                runCommandPermissionGranted = false,
                externalAppsConfirmed = false,
                diagnosticMessage = "Termux (com.termux) is not installed. Install Termux from F-Droid or GitHub Releases to enable command execution.",
            )
        }

        if (!hasRunCommandPermission()) {
            return TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.PERMISSION_DENIED,
                termuxInstalled = true,
                runCommandPermissionGranted = false,
                externalAppsConfirmed = externalAppsConfirmed.get(),
                diagnosticMessage = "Permission $PERMISSION_RUN_COMMAND is not granted. Grant the permission in Android settings or when prompted.",
            )
        }

        if (externalAppsBlocked.get()) {
            return TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.EXTERNAL_APPS_DISABLED,
                termuxInstalled = true,
                runCommandPermissionGranted = true,
                externalAppsConfirmed = false,
                diagnosticMessage = "Termux rejected external app execution. Run in Termux:\n$ALLOW_EXTERNAL_APPS_SETUP_COMMAND",
            )
        }

        val confirmed = externalAppsConfirmed.get()
        return TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = confirmed,
            diagnosticMessage = if (confirmed) {
                "Termux RUN_COMMAND bridge is ready and verified."
            } else {
                "Termux is installed and RUN_COMMAND permission is granted."
            },
        )
    }

    /**
     * Actively probes Termux with a harmless `echo` command to confirm `allow-external-apps=true`
     * and update [TermuxEnvironmentStatus.externalAppsConfirmed] / blocked diagnostics.
     */
    override suspend fun verifyBridge(): TermuxEnvironmentStatus {
        val precheck = checkEnvironment()
        if (precheck.status == TermuxReadinessStatus.TERMUX_NOT_INSTALLED ||
            precheck.status == TermuxReadinessStatus.PERMISSION_DENIED
        ) {
            return precheck
        }

        execute(
            CommandRequest(
                executablePath = TERMUX_ECHO_EXECUTABLE,
                arguments = listOf(VERIFY_PROBE_ARG),
                workingDir = TERMUX_HOME_DIR,
                background = true,
                timeoutMs = VERIFY_TIMEOUT_MS,
                label = "termux-bridge-verify",
            )
        )
        return checkEnvironment()
    }

    override suspend fun execute(request: CommandRequest): CommandExecutionResult {
        if (request.executablePath.isBlank()) {
            return CommandExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = 0L,
                internalErrorCode = ERROR_INVALID_REQUEST,
                internalErrorMessage = "Executable path must not be blank",
            )
        }

        val timeoutMs = request.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val executionId = generateRandomToken()
        val nonce = generateRandomToken()
        val deferred = CompletableDeferred<CommandExecutionResult>()
        val pending = PendingExecution(nonce = nonce, deferred = deferred)
        TermuxExecutionRegistry.register(executionId, pending)

        val receiverIntent = Intent(appContext, TermuxResultReceiver::class.java).apply {
            action = TermuxResultReceiver.ACTION_COMMAND_RESULT
            putExtra(TermuxResultReceiver.EXTRA_EXECUTION_ID, executionId)
            putExtra(TermuxResultReceiver.EXTRA_NONCE, nonce)
        }
        val requestCode = nextRequestCode()
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            receiverIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE,
        )

        val serviceIntent = Intent(ACTION_RUN_COMMAND).apply {
            component = ComponentName(TERMUX_PACKAGE_NAME, TERMUX_RUN_COMMAND_SERVICE)
            putExtra(EXTRA_PATH, request.executablePath)
            putExtra(EXTRA_ARGUMENTS, request.arguments.toTypedArray())
            putExtra(EXTRA_WORKDIR, request.workingDir)
            putExtra(EXTRA_BACKGROUND, request.background)
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }

        val startedAtNanos = nanoTimeProvider()
        var dispatchFailure: CommandExecutionResult? = null
        var receivedResult: CommandExecutionResult? = null

        try {
            try {
                startTermuxService(serviceIntent)
            } catch (e: SecurityException) {
                dispatchFailure = CommandExecutionResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    durationMs = elapsedMillisSince(startedAtNanos),
                    internalErrorCode = ERROR_SERVICE_START_FAILED,
                    internalErrorMessage = e.message ?: "SecurityException starting Termux RunCommandService",
                )
            } catch (e: IllegalStateException) {
                dispatchFailure = CommandExecutionResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    durationMs = elapsedMillisSince(startedAtNanos),
                    internalErrorCode = ERROR_SERVICE_START_FAILED,
                    internalErrorMessage = e.message ?: "IllegalStateException starting Termux RunCommandService",
                )
            }

            if (dispatchFailure == null) {
                receivedResult = withTimeoutOrNull(timeoutMs) {
                    deferred.await()
                }
            }
        } finally {
            withContext(NonCancellable) {
                TermuxExecutionRegistry.remove(executionId, pending)
                deferred.cancel()
                runCatching { pendingIntent.cancel() }
            }
            currentCoroutineContext().ensureActive()
        }

        if (dispatchFailure != null) {
            return dispatchFailure
        }

        val durationMs = elapsedMillisSince(startedAtNanos)
        val result = receivedResult
        if (result == null) {
            return CommandExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = durationMs,
                timedOut = true,
                internalErrorCode = TERMUX_ERR_OK,
                internalErrorMessage = "Termux command timed out after ${timeoutMs}ms",
            )
        }

        updateExternalAppsState(result)
        return result.copy(durationMs = durationMs)
    }

    private fun startTermuxService(serviceIntent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                appContext.startForegroundService(serviceIntent)
            } catch (_: IllegalStateException) {
                appContext.startService(serviceIntent)
            }
        } else {
            appContext.startService(serviceIntent)
        }
    }

    private fun updateExternalAppsState(result: CommandExecutionResult) {
        if (isExternalAppsDenial(result.internalErrorCode, result.internalErrorMessage)) {
            externalAppsBlocked.set(true)
            externalAppsConfirmed.set(false)
        } else if (result.internalErrorCode == TERMUX_ERR_OK && !result.timedOut) {
            externalAppsBlocked.set(false)
            externalAppsConfirmed.set(true)
        }
    }

    private fun isTermuxInstalled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageInfo(
                    TERMUX_PACKAGE_NAME,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(TERMUX_PACKAGE_NAME, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun hasRunCommandPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            PERMISSION_RUN_COMMAND,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun generateRandomToken(byteCount: Int = NONCE_BYTE_LENGTH): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    private fun nextRequestCode(): Int = requestCodeGenerator.getAndIncrement() and 0x7FFF_FFFF

    private fun elapsedMillisSince(startedAtNanos: Long): Long =
        ((nanoTimeProvider() - startedAtNanos) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val TERMUX_PACKAGE_NAME = "com.termux"
        const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val PERMISSION_RUN_COMMAND = TermuxBridgeConstants.PERMISSION_RUN_COMMAND

        const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

        const val TERMUX_HOME_DIR = TermuxBridgeConstants.TERMUX_HOME_DIR
        const val TERMUX_ECHO_EXECUTABLE = TermuxBridgeConstants.TERMUX_ECHO_EXECUTABLE
        const val VERIFY_PROBE_ARG = TermuxBridgeConstants.VERIFY_PROBE_ARG

        const val ALLOW_EXTERNAL_APPS_SETUP_COMMAND =
            TermuxBridgeConstants.ALLOW_EXTERNAL_APPS_SETUP_COMMAND

        const val MIN_TIMEOUT_MS = 1_000L
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val MAX_TIMEOUT_MS = 300_000L
        const val VERIFY_TIMEOUT_MS = TermuxBridgeConstants.VERIFY_TIMEOUT_MS

        const val TERMUX_ERR_OK = -1
        const val TERMUX_ERR_EXTERNAL_APPS_DISABLED =
            TermuxBridgeConstants.TERMUX_ERR_EXTERNAL_APPS_DISABLED
        const val ERROR_INVALID_REQUEST = 1001
        const val ERROR_SERVICE_START_FAILED = 1002

        private const val NONCE_BYTE_LENGTH = 16

        internal fun isExternalAppsDenial(
            internalErrorCode: Int,
            internalErrorMessage: String?,
        ): Boolean {
            if (internalErrorCode == TERMUX_ERR_EXTERNAL_APPS_DISABLED) return true
            val msg = internalErrorMessage ?: return false
            return msg.contains("allow-external-apps", ignoreCase = true)
        }
    }
}
