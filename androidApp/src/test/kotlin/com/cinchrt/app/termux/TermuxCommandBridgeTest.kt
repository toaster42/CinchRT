package com.cinchrt.app.termux

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxReadinessStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TermuxCommandBridgeTest {

    private lateinit var application: Application
    private var fakeNanoTime: Long = 1_000_000_000L

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        TermuxExecutionRegistry.clear()
        fakeNanoTime = 1_000_000_000L
    }

    @After
    fun tearDown() {
        TermuxExecutionRegistry.clear()
    }

    @Test
    fun `manifest declares termux queries run command permission and non exported receiver`() {
        val packageManager = application.packageManager
        val permissionsInfo = packageManager.getPackageInfo(
            application.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        assertTrue(
            permissionsInfo.requestedPermissions.orEmpty()
                .contains(TermuxCommandBridge.PERMISSION_RUN_COMMAND),
        )

        val receiversInfo = packageManager.getPackageInfo(
            application.packageName,
            PackageManager.GET_RECEIVERS,
        )
        val resultReceiver = receiversInfo.receivers.orEmpty()
            .firstOrNull { it.name == TermuxResultReceiver::class.java.name }
        assertNotNull("TermuxResultReceiver must be registered in AndroidManifest.xml", resultReceiver)
        assertFalse("TermuxResultReceiver must be android:exported=\"false\"", resultReceiver!!.exported)

        var inQueries = false
        var hasTermuxQueryPackage = false
        application.assets.openXmlResourceParser("AndroidManifest.xml").use { parser ->
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name == "queries") {
                            inQueries = true
                        } else if (inQueries && parser.name == "package") {
                            for (i in 0 until parser.attributeCount) {
                                if (parser.getAttributeName(i) == "name" &&
                                    parser.getAttributeValue(i) == TermuxCommandBridge.TERMUX_PACKAGE_NAME
                                ) {
                                    hasTermuxQueryPackage = true
                                }
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        if (parser.name == "queries") {
                            inQueries = false
                        }
                    }
                }
                eventType = parser.next()
            }
        }
        assertTrue(
            "<queries><package android:name=\"com.termux\" /></queries> must be declared",
            hasTermuxQueryPackage,
        )
    }

    @Test
    fun `checkEnvironment reports TERMUX_NOT_INSTALLED PERMISSION_DENIED and READY states`() = runTest {
        val bridge = TermuxCommandBridge(application)

        val notInstalled = bridge.checkEnvironment()
        assertEquals(TermuxReadinessStatus.TERMUX_NOT_INSTALLED, notInstalled.status)
        assertFalse(notInstalled.termuxInstalled)
        assertFalse(notInstalled.runCommandPermissionGranted)

        installTermuxPackage()
        shadowOf(application).denyPermissions(TermuxCommandBridge.PERMISSION_RUN_COMMAND)

        val denied = bridge.checkEnvironment()
        assertEquals(TermuxReadinessStatus.PERMISSION_DENIED, denied.status)
        assertTrue(denied.termuxInstalled)
        assertFalse(denied.runCommandPermissionGranted)

        shadowOf(application).grantPermissions(TermuxCommandBridge.PERMISSION_RUN_COMMAND)

        val ready = bridge.checkEnvironment()
        assertEquals(TermuxReadinessStatus.READY, ready.status)
        assertTrue(ready.termuxInstalled)
        assertTrue(ready.runCommandPermissionGranted)
        assertFalse(ready.externalAppsConfirmed)
    }

    @Test
    fun `execute dispatches explicit RunCommandService intent with mutable one shot PendingIntent`() = runTest {
        installTermuxPackage()
        shadowOf(application).grantPermissions(TermuxCommandBridge.PERMISSION_RUN_COMMAND)
        val bridge = TermuxCommandBridge(application, nanoTimeProvider = { fakeNanoTime })

        val request = CommandRequest(
            executablePath = "/data/data/com.termux/files/usr/bin/git",
            arguments = listOf("status", "--porcelain=v1"),
            workingDir = "/data/data/com.termux/files/home/cinchrt-workspaces/demo",
            background = true,
            timeoutMs = 15_000L,
        )

        val deferredResult = async { bridge.execute(request) }
        runCurrent()

        val startedIntent = shadowOf(application).nextStartedService
        assertNotNull(startedIntent)
        assertEquals(TermuxCommandBridge.ACTION_RUN_COMMAND, startedIntent.action)
        assertEquals(
            ComponentName(
                TermuxCommandBridge.TERMUX_PACKAGE_NAME,
                TermuxCommandBridge.TERMUX_RUN_COMMAND_SERVICE,
            ),
            startedIntent.component,
        )
        assertEquals(request.executablePath, startedIntent.getStringExtra(TermuxCommandBridge.EXTRA_PATH))
        assertArrayEquals(
            request.arguments.toTypedArray(),
            startedIntent.getStringArrayExtra(TermuxCommandBridge.EXTRA_ARGUMENTS),
        )
        assertEquals(request.workingDir, startedIntent.getStringExtra(TermuxCommandBridge.EXTRA_WORKDIR))
        assertEquals(true, startedIntent.getBooleanExtra(TermuxCommandBridge.EXTRA_BACKGROUND, false))

        val pendingIntent = IntentCompat.getParcelableExtra(
            startedIntent,
            TermuxCommandBridge.EXTRA_PENDING_INTENT,
            PendingIntent::class.java,
        )
        assertNotNull(pendingIntent)

        val shadowPendingIntent = shadowOf(pendingIntent!!)
        assertTrue(shadowPendingIntent.isBroadcastIntent)
        assertTrue((shadowPendingIntent.flags and PendingIntent.FLAG_MUTABLE) != 0)
        assertTrue((shadowPendingIntent.flags and PendingIntent.FLAG_ONE_SHOT) != 0)

        val savedIntent = shadowPendingIntent.savedIntent
        assertEquals(
            ComponentName(application, TermuxResultReceiver::class.java),
            savedIntent.component,
        )
        val executionId = savedIntent.getStringExtra(TermuxResultReceiver.EXTRA_EXECUTION_ID)
        val nonce = savedIntent.getStringExtra(TermuxResultReceiver.EXTRA_NONCE)
        assertFalse(executionId.isNullOrBlank())
        assertFalse(nonce.isNullOrBlank())
        assertFalse(nonce!!.contains("\n"))

        fakeNanoTime += 42_000_000L
        val callbackIntent = buildCallbackIntent(
            savedIntent = savedIntent,
            resultBundle = Bundle().apply {
                putString(TermuxResultReceiver.BUNDLE_STDOUT, "## main\n")
                putString(TermuxResultReceiver.BUNDLE_STDERR, "")
                putInt(TermuxResultReceiver.BUNDLE_EXIT_CODE, 0)
                putInt(TermuxResultReceiver.BUNDLE_ERR, -1)
            },
        )
        TermuxResultReceiver().onReceive(application, callbackIntent)
        runCurrent()

        val result = deferredResult.await()
        assertTrue(result.succeeded)
        assertEquals(0, result.exitCode)
        assertEquals("## main\n", result.stdout)
        assertEquals(42L, result.durationMs)
        assertEquals(0, TermuxExecutionRegistry.activeCount())
    }

    @Test
    fun `receiver rejects wrong nonce without evicting pending entry and rejects replays`() = runTest {
        val bridge = TermuxCommandBridge(application)
        val deferredResult = async {
            bridge.execute(
                CommandRequest(
                    executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                    arguments = listOf("hello"),
                    workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
                )
            )
        }
        runCurrent()

        val startedIntent = shadowOf(application).nextStartedService
        val pendingIntent = IntentCompat.getParcelableExtra(
            startedIntent,
            TermuxCommandBridge.EXTRA_PENDING_INTENT,
            PendingIntent::class.java,
        )!!
        val savedIntent = shadowOf(pendingIntent).savedIntent
        val receiver = TermuxResultReceiver()

        // Spoofed nonce must be rejected AND must not remove the genuine pending entry.
        val spoofedNonceIntent = Intent(savedIntent).apply {
            putExtra(TermuxResultReceiver.EXTRA_NONCE, "forged-wrong-nonce")
            putExtra(
                TermuxResultReceiver.EXTRA_RESULT_BUNDLE,
                Bundle().apply {
                    putString(TermuxResultReceiver.BUNDLE_STDOUT, "pwned")
                    putInt(TermuxResultReceiver.BUNDLE_EXIT_CODE, 0)
                },
            )
        }
        receiver.onReceive(application, spoofedNonceIntent)
        runCurrent()
        assertFalse(deferredResult.isCompleted)
        assertEquals(1, TermuxExecutionRegistry.activeCount())

        // Unknown executionId must also be ignored.
        val unknownIdIntent = Intent(savedIntent).apply {
            putExtra(TermuxResultReceiver.EXTRA_EXECUTION_ID, "unknown-exec-id")
        }
        receiver.onReceive(application, unknownIdIntent)
        runCurrent()
        assertFalse(deferredResult.isCompleted)
        assertEquals(1, TermuxExecutionRegistry.activeCount())

        // Genuine callback succeeds.
        val genuineIntent = buildCallbackIntent(
            savedIntent = savedIntent,
            resultBundle = Bundle().apply {
                putString(TermuxResultReceiver.BUNDLE_STDOUT, "hello\n")
                putInt(TermuxResultReceiver.BUNDLE_EXIT_CODE, 0)
                putInt(TermuxResultReceiver.BUNDLE_ERR, -1)
            },
        )
        receiver.onReceive(application, genuineIntent)
        runCurrent()
        assertTrue(deferredResult.isCompleted)
        assertEquals("hello\n", deferredResult.await().stdout)
        assertEquals(0, TermuxExecutionRegistry.activeCount())

        // Replayed callback with genuine nonce is rejected because the entry was atomically removed.
        val replayIntent = buildCallbackIntent(
            savedIntent = savedIntent,
            resultBundle = Bundle().apply {
                putString(TermuxResultReceiver.BUNDLE_STDOUT, "replayed")
                putInt(TermuxResultReceiver.BUNDLE_EXIT_CODE, 99)
            },
        )
        receiver.onReceive(application, replayIntent)
        assertEquals(0, TermuxExecutionRegistry.activeCount())
    }

    @Test
    fun `receiver parses Int Long and String extras and computes truncation flags`() {
        val intBundle = Bundle().apply {
            putString(TermuxResultReceiver.BUNDLE_STDOUT, "abcde")
            putString(TermuxResultReceiver.BUNDLE_STDERR, "warn")
            putInt(TermuxResultReceiver.BUNDLE_EXIT_CODE, 0)
            putInt(TermuxResultReceiver.BUNDLE_ERR, -1)
            putInt(TermuxResultReceiver.BUNDLE_STDOUT_ORIGINAL_LENGTH, 100)
            putInt(TermuxResultReceiver.BUNDLE_STDERR_ORIGINAL_LENGTH, 4)
        }
        val intParsed = TermuxResultReceiver.parseResultBundle(intBundle)
        assertTrue(intParsed.stdoutTruncated)
        assertEquals(100, intParsed.stdoutOriginalLength)
        assertFalse(intParsed.stderrTruncated)
        assertEquals(4, intParsed.stderrOriginalLength)
        assertEquals(0, intParsed.exitCode)
        assertEquals(-1, intParsed.internalErrorCode)

        val longBundle = Bundle().apply {
            putString(TermuxResultReceiver.BUNDLE_STDOUT, "chunk")
            putString(TermuxResultReceiver.BUNDLE_STDERR, "err")
            putLong(TermuxResultReceiver.BUNDLE_EXIT_CODE, 2L)
            putLong(TermuxResultReceiver.BUNDLE_ERR, -1L)
            putLong(TermuxResultReceiver.BUNDLE_STDOUT_ORIGINAL_LENGTH, 250_000L)
            putLong(TermuxResultReceiver.BUNDLE_STDERR_ORIGINAL_LENGTH, 50_000L)
        }
        val longParsed = TermuxResultReceiver.parseResultBundle(longBundle)
        assertEquals(2, longParsed.exitCode)
        assertTrue(longParsed.stdoutTruncated)
        assertEquals(250_000, longParsed.stdoutOriginalLength)
        assertTrue(longParsed.stderrTruncated)
        assertEquals(50_000, longParsed.stderrOriginalLength)

        val stringBundle = Bundle().apply {
            putString(TermuxResultReceiver.BUNDLE_STDOUT, "out")
            putString(TermuxResultReceiver.BUNDLE_STDERR, "er")
            putString(TermuxResultReceiver.BUNDLE_EXIT_CODE, "7")
            putString(TermuxResultReceiver.BUNDLE_ERR, "2")
            putString(TermuxResultReceiver.BUNDLE_ERRMSG, "allow-external-apps denied")
            putString(TermuxResultReceiver.BUNDLE_STDOUT_ORIGINAL_LENGTH, "128")
            putString(TermuxResultReceiver.BUNDLE_STDERR_ORIGINAL_LENGTH, "64")
        }
        val stringParsed = TermuxResultReceiver.parseResultBundle(stringBundle)
        assertEquals(7, stringParsed.exitCode)
        assertEquals(2, stringParsed.internalErrorCode)
        assertEquals("allow-external-apps denied", stringParsed.internalErrorMessage)
        assertTrue(stringParsed.stdoutTruncated)
        assertEquals(128, stringParsed.stdoutOriginalLength)
        assertTrue(stringParsed.stderrTruncated)
        assertEquals(64, stringParsed.stderrOriginalLength)

        val missingBundle = TermuxResultReceiver.parseResultBundle(null)
        assertFalse(missingBundle.succeeded)
        assertEquals(1, missingBundle.internalErrorCode)
    }

    @Test
    fun `errCode 2 updates environment to EXTERNAL_APPS_DISABLED and verifyBridge confirms READY`() = runTest {
        installTermuxPackage()
        shadowOf(application).grantPermissions(TermuxCommandBridge.PERMISSION_RUN_COMMAND)
        val bridge = TermuxCommandBridge(application)

        // First call returns err == 2 (allow-external-apps=true missing).
        val firstJob = async {
            bridge.execute(
                CommandRequest(
                    executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                    arguments = listOf("hi"),
                    workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
                )
            )
        }
        runCurrent()
        deliverCallbackFromNextStartedService(
            Bundle().apply {
                putInt(TermuxResultReceiver.BUNDLE_EXIT_CODE, -1)
                putInt(TermuxResultReceiver.BUNDLE_ERR, 2)
                putString(
                    TermuxResultReceiver.BUNDLE_ERRMSG,
                    "Termux requires allow-external-apps property to be set to true",
                )
            }
        )
        runCurrent()
        val firstResult = firstJob.await()
        assertFalse(firstResult.succeeded)
        assertEquals(2, firstResult.internalErrorCode)

        val blockedStatus = bridge.checkEnvironment()
        assertEquals(TermuxReadinessStatus.EXTERNAL_APPS_DISABLED, blockedStatus.status)
        assertFalse(blockedStatus.externalAppsConfirmed)
        assertTrue(blockedStatus.diagnosticMessage.contains("allow-external-apps=true"))
        assertTrue(blockedStatus.diagnosticMessage.contains("termux-reload-settings"))

        // User enables allow-external-apps=true and invokes verifyBridge().
        val verifyJob = async { bridge.verifyBridge() }
        runCurrent()

        val probeIntent = shadowOf(application).nextStartedService
        assertEquals(
            TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
            probeIntent.getStringExtra(TermuxCommandBridge.EXTRA_PATH),
        )
        assertArrayEquals(
            arrayOf(TermuxCommandBridge.VERIFY_PROBE_ARG),
            probeIntent.getStringArrayExtra(TermuxCommandBridge.EXTRA_ARGUMENTS),
        )
        deliverCallbackFromIntent(
            serviceIntent = probeIntent,
            resultBundle = Bundle().apply {
                putString(TermuxResultReceiver.BUNDLE_STDOUT, "cinchrt-ready\n")
                putInt(TermuxResultReceiver.BUNDLE_EXIT_CODE, 0)
                putInt(TermuxResultReceiver.BUNDLE_ERR, -1)
            },
        )
        runCurrent()

        val confirmedStatus = verifyJob.await()
        assertEquals(TermuxReadinessStatus.READY, confirmedStatus.status)
        assertTrue(confirmedStatus.externalAppsConfirmed)
    }

    @Test
    fun `execute clamps timeouts and cleans up registry and PendingIntent on timeout`() = runTest {
        val bridge = TermuxCommandBridge(application)

        // Too-small timeout is clamped up to MIN_TIMEOUT_MS (1_000L).
        val shortTimeoutJob = async {
            bridge.execute(
                CommandRequest(
                    executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                    workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
                    timeoutMs = 100L,
                )
            )
        }
        runCurrent()
        val shortServiceIntent = shadowOf(application).nextStartedService
        val shortPendingIntent = IntentCompat.getParcelableExtra(
            shortServiceIntent,
            TermuxCommandBridge.EXTRA_PENDING_INTENT,
            PendingIntent::class.java,
        )!!

        advanceTimeBy(999L)
        runCurrent()
        assertFalse(shortTimeoutJob.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(shortTimeoutJob.isCompleted)

        val shortResult = shortTimeoutJob.await()
        assertTrue(shortResult.timedOut)
        assertFalse(shortResult.succeeded)
        assertEquals(0, TermuxExecutionRegistry.activeCount())
        assertTrue(shadowOf(shortPendingIntent).isCanceled)

        // Too-large timeout is clamped down to MAX_TIMEOUT_MS (300_000L).
        val maxTimeoutJob = async {
            bridge.execute(
                CommandRequest(
                    executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                    workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
                    timeoutMs = 999_999L,
                )
            )
        }
        runCurrent()
        shadowOf(application).nextStartedService

        advanceTimeBy(TermuxCommandBridge.MAX_TIMEOUT_MS - 1L)
        runCurrent()
        assertFalse(maxTimeoutJob.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(maxTimeoutJob.isCompleted)
        assertTrue(maxTimeoutJob.await().timedOut)
        assertEquals(0, TermuxExecutionRegistry.activeCount())
    }

    @Test
    fun `execute cancellation cleans up registry and PendingIntent cleanly`() = runTest {
        val bridge = TermuxCommandBridge(application)
        val job = async {
            bridge.execute(
                CommandRequest(
                    executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                    workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
                )
            )
        }
        runCurrent()

        assertEquals(1, TermuxExecutionRegistry.activeCount())
        val serviceIntent = shadowOf(application).nextStartedService
        val pendingIntent = IntentCompat.getParcelableExtra(
            serviceIntent,
            TermuxCommandBridge.EXTRA_PENDING_INTENT,
            PendingIntent::class.java,
        )!!

        job.cancel()
        runCurrent()

        assertTrue(job.isCancelled)
        assertEquals(0, TermuxExecutionRegistry.activeCount())
        assertTrue(shadowOf(pendingIntent).isCanceled)
    }

    @Test
    fun `execute handles SecurityException and IllegalStateException on service start without crashing`() = runTest {
        val securityThrowingContext = object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent?): ComponentName? {
                throw SecurityException("Missing com.termux.permission.RUN_COMMAND")
            }
        }
        val securityBridge = TermuxCommandBridge(securityThrowingContext)
        val securityResult = securityBridge.execute(
            CommandRequest(
                executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
            )
        )
        assertFalse(securityResult.succeeded)
        assertEquals(TermuxCommandBridge.ERROR_SERVICE_START_FAILED, securityResult.internalErrorCode)
        assertTrue(securityResult.internalErrorMessage!!.contains("RUN_COMMAND"))
        assertEquals(0, TermuxExecutionRegistry.activeCount())

        val illegalStateContext = object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent?): ComponentName? {
                throw IllegalStateException("Background start restricted")
            }

            override fun startService(service: Intent?): ComponentName? {
                throw IllegalStateException("Fallback startService also blocked")
            }
        }
        val illegalBridge = TermuxCommandBridge(illegalStateContext)
        val illegalResult = illegalBridge.execute(
            CommandRequest(
                executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
            )
        )
        assertFalse(illegalResult.succeeded)
        assertEquals(TermuxCommandBridge.ERROR_SERVICE_START_FAILED, illegalResult.internalErrorCode)
        assertTrue(illegalResult.internalErrorMessage!!.contains("Fallback startService"))
        assertEquals(0, TermuxExecutionRegistry.activeCount())
    }

    private fun installTermuxPackage() {
        val termuxPackage = PackageInfo().apply {
            packageName = TermuxCommandBridge.TERMUX_PACKAGE_NAME
            versionName = "0.118.0"
        }
        shadowOf(application.packageManager).installPackage(termuxPackage)
    }

    private fun deliverCallbackFromNextStartedService(resultBundle: Bundle) {
        val serviceIntent = shadowOf(application).nextStartedService
        assertNotNull(serviceIntent)
        deliverCallbackFromIntent(serviceIntent, resultBundle)
    }

    private fun deliverCallbackFromIntent(serviceIntent: Intent, resultBundle: Bundle) {
        val pendingIntent = IntentCompat.getParcelableExtra(
            serviceIntent,
            TermuxCommandBridge.EXTRA_PENDING_INTENT,
            PendingIntent::class.java,
        )!!
        val savedIntent = shadowOf(pendingIntent).savedIntent
        TermuxResultReceiver().onReceive(application, buildCallbackIntent(savedIntent, resultBundle))
    }

    private fun buildCallbackIntent(savedIntent: Intent, resultBundle: Bundle): Intent {
        val fillInIntent = Intent().apply {
            putExtra(TermuxResultReceiver.EXTRA_RESULT_BUNDLE, resultBundle)
        }
        return Intent(savedIntent).apply {
            fillIn(fillInIntent, 0)
        }
    }
}
