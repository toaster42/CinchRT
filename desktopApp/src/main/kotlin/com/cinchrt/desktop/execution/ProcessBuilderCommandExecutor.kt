package com.cinchrt.desktop.execution

import com.cinchrt.app.workspace.VerifiableCommandExecutor
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitWorkflowService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.Locale

/**
 * Desktop JVM [CommandExecutor] executing commands directly via [ProcessBuilder].
 *
 * Enforces working-directory existence and optional canonical root confinement, strips sensitive
 * inherited environment variables, supports cross-platform `mkdir -p` and Windows shell flag
 * translation for `RunCommandTool` / `GitWorkflowService`, enforces hard stdout/stderr byte caps
 * and wall-clock timeouts, destroys the full descendant process tree on timeout or cooperative
 * coroutine cancellation, and redacts secrets from all surfaced outputs and error messages.
 */
class ProcessBuilderCommandExecutor(
    private val allowedRootProvider: () -> File? = { null },
    private val secretRedactor: (String) -> String = { it },
    private val maxOutputBytes: Int = ProcessExecutionSupport.DEFAULT_MAX_OUTPUT_BYTES,
    private val envAllowlist: Set<String> = ProcessExecutionSupport.DEFAULT_ENV_ALLOWLIST,
    private val inheritedEnvProvider: () -> Map<String, String> = System::getenv,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockNanos: () -> Long = System::nanoTime,
) : VerifiableCommandExecutor {

    init {
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive (got $maxOutputBytes)" }
    }

    override suspend fun checkEnvironment(): TermuxEnvironmentStatus =
        TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Desktop native process executor is ready.",
        )

    override suspend fun verifyBridge(): TermuxEnvironmentStatus = checkEnvironment()

    override suspend fun execute(request: CommandRequest): CommandExecutionResult =
        execute(request = request, extraEnv = emptyMap())

    suspend fun execute(
        request: CommandRequest,
        extraEnv: Map<String, String>,
    ): CommandExecutionResult {
        currentCoroutineContext().ensureActive()
        val startedAtNanos = clockNanos()

        if (request.executablePath.isBlank()) {
            return invalidRequest("Executable path must not be blank")
        }
        if ('\u0000' in request.executablePath) {
            return invalidRequest("Executable path must not contain NUL bytes")
        }
        for ((index, arg) in request.arguments.withIndex()) {
            if ('\u0000' in arg) {
                return invalidRequest("Command argument at index $index contains NUL bytes")
            }
        }
        if ('\u0000' in request.workingDir) {
            return invalidRequest("Working directory contains NUL bytes")
        }
        for ((key, value) in extraEnv) {
            if ('\u0000' in key || '\u0000' in value) {
                return invalidRequest("Environment variable contains NUL bytes")
            }
        }

        if (isMkdirRequest(request.executablePath)) {
            return executeMkdir(request, startedAtNanos)
        }

        val allowedRoot = allowedRootProvider()
        val resolvedWorkDir = ProcessExecutionSupport.resolveExistingWorkingDir(
            workingDir = request.workingDir,
            allowedRoot = allowedRoot,
        ).getOrElse { err ->
            val message = err.message ?: "Invalid working directory"
            val code = if (message.contains("escapes", ignoreCase = true)) {
                ERROR_CONFINEMENT_VIOLATION
            } else {
                ERROR_INVALID_WORKING_DIR
            }
            return CommandExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = elapsedMillisSince(startedAtNanos),
                internalErrorCode = code,
                internalErrorMessage = secretRedactor(message),
            )
        }

        val effectiveArgs = translateShellArguments(request.executablePath, request.arguments)
        val timeoutMs = request.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

        return runProcess(
            command = listOf(request.executablePath) + effectiveArgs,
            workingDir = resolvedWorkDir,
            extraEnv = extraEnv,
            timeoutMs = timeoutMs,
            startedAtNanos = startedAtNanos,
        )
    }

    private suspend fun executeMkdir(
        request: CommandRequest,
        startedAtNanos: Long,
    ): CommandExecutionResult = withContext(ioDispatcher) {
        val args = request.arguments
        val targetArg = when {
            args.size == 2 && args[0] == "-p" -> args[1]
            args.size == 1 && !args[0].startsWith("-") -> args[0]
            else -> return@withContext invalidRequest("Unsupported mkdir arguments")
        }
        if (targetArg.isBlank() || ProcessExecutionSupport.hasControlOrNul(targetArg)) {
            return@withContext invalidRequest("Invalid mkdir target directory")
        }

        return@withContext try {
            val targetPath = Paths.get(targetArg)
            val allowedRoot = allowedRootProvider()
            if (allowedRoot != null) {
                ProcessExecutionSupport.verifyTargetDirInsideAllowedRoot(
                    targetPath = targetPath,
                    allowedRoot = allowedRoot,
                )
            }
            Files.createDirectories(targetPath)
            CommandExecutionResult(
                exitCode = 0,
                stdout = "",
                stderr = "",
                durationMs = elapsedMillisSince(startedAtNanos),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val msg = error.message?.takeIf { it.isNotBlank() } ?: "Failed to create directory"
            val code = if (msg.contains("escapes", ignoreCase = true) ||
                msg.contains("symbolic link", ignoreCase = true)
            ) {
                ERROR_CONFINEMENT_VIOLATION
            } else {
                ERROR_EXECUTION_FAILED
            }
            CommandExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = elapsedMillisSince(startedAtNanos),
                internalErrorCode = code,
                internalErrorMessage = secretRedactor(msg),
            )
        }
    }

    private suspend fun runProcess(
        command: List<String>,
        workingDir: File,
        extraEnv: Map<String, String>,
        timeoutMs: Long,
        startedAtNanos: Long,
    ): CommandExecutionResult = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()

        val processBuilder = ProcessBuilder(command).directory(workingDir)
        ProcessExecutionSupport.populateSanitizedEnvironment(
            targetEnv = processBuilder.environment(),
            inheritedEnv = inheritedEnvProvider(),
            allowlist = envAllowlist,
            extraEnv = extraEnv,
        )

        val process = try {
            processBuilder.start()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return@withContext CommandExecutionResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                durationMs = elapsedMillisSince(startedAtNanos),
                internalErrorCode = ERROR_EXECUTION_FAILED,
                internalErrorMessage = secretRedactor(
                    error.message?.takeIf { it.isNotBlank() } ?: "Failed to start process",
                ),
            )
        }

        runCatching { process.outputStream.close() }

        try {
            coroutineScope {
                val stdoutDeferred = async(ioDispatcher) {
                    ProcessExecutionSupport.readBoundedStream(process.inputStream, maxOutputBytes)
                }
                val stderrDeferred = async(ioDispatcher) {
                    ProcessExecutionSupport.readBoundedStream(process.errorStream, maxOutputBytes)
                }

                val exitCode = ProcessExecutionSupport.awaitProcessWithTimeout(
                    process = process,
                    timeoutMs = timeoutMs,
                    ioDispatcher = ioDispatcher,
                )

                val (stdoutResult, stderrResult) = ProcessExecutionSupport.collectOutputsAfterExit(
                    stdoutDeferred = stdoutDeferred,
                    stderrDeferred = stderrDeferred,
                )

                val timedOut = exitCode == null
                val redactedStdout = secretRedactor(stdoutResult.text)
                val redactedStderr = secretRedactor(stderrResult.text)

                CommandExecutionResult(
                    exitCode = exitCode ?: -1,
                    stdout = redactedStdout,
                    stderr = redactedStderr,
                    stdoutTruncated = stdoutResult.truncated,
                    stderrTruncated = stderrResult.truncated,
                    stdoutOriginalLength = if (stdoutResult.truncated) {
                        stdoutResult.originalLength
                    } else {
                        redactedStdout.length
                    },
                    stderrOriginalLength = if (stderrResult.truncated) {
                        stderrResult.originalLength
                    } else {
                        redactedStderr.length
                    },
                    durationMs = elapsedMillisSince(startedAtNanos),
                    timedOut = timedOut,
                )
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                ProcessExecutionSupport.destroyProcessTree(process)
            }
            throw cancelled
        }
    }

    private fun invalidRequest(message: String): CommandExecutionResult =
        CommandExecutionResult(
            exitCode = -1,
            stdout = "",
            stderr = "",
            durationMs = 0L,
            internalErrorCode = ERROR_INVALID_REQUEST,
            internalErrorMessage = secretRedactor(message),
        )

    private fun elapsedMillisSince(startedAtNanos: Long): Long =
        ((clockNanos() - startedAtNanos).coerceAtLeast(0L)) / 1_000_000L

    companion object {
        const val MIN_TIMEOUT_MS = 100L
        const val MAX_TIMEOUT_MS = 600_000L
        const val ERROR_INVALID_REQUEST = 1001
        const val ERROR_INVALID_WORKING_DIR = 1002
        const val ERROR_CONFINEMENT_VIOLATION = 1003
        const val ERROR_EXECUTION_FAILED = 1004

        internal fun isMkdirRequest(executablePath: String): Boolean =
            executablePath == GitWorkflowService.DEFAULT_MKDIR_EXECUTABLE ||
                executablePath == "mkdir"

        internal fun translateShellArguments(
            executablePath: String,
            arguments: List<String>,
        ): List<String> {
            val exeName = File(executablePath).name.lowercase(Locale.ROOT)
            if (arguments.size >= 2 && arguments[0] == "-c") {
                return when (exeName) {
                    "cmd.exe", "cmd" -> listOf("/c") + arguments.drop(1)
                    "powershell.exe", "powershell", "pwsh.exe", "pwsh" ->
                        listOf("-NoProfile", "-Command") + arguments.drop(1)
                    else -> arguments
                }
            }
            return arguments
        }
    }
}
