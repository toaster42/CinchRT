package com.cinchrt.desktop.runtime

import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DesktopGpuAcceleratorSetupControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `reports NotApplicable on non-Windows-x64 platforms and ignores startDownload`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64").apply { mkdirs() }
        File(nativeDir, WindowsDxcPreloader.DXIL_DLL).writeText("dxil")
        File(nativeDir, WindowsDxcPreloader.DXCOMPILER_DLL).writeText("dxcompiler")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val preloader = WindowsDxcPreloader(
                appConfigDir = appConfigDir,
                workingDir = tempFolder.newFolder("work"),
                osNameProvider = { "Linux" },
                osArchProvider = { "amd64" },
                envProvider = { null },
                sysPropProvider = { null },
            )
            assertFalse(preloader.isSupportedPlatform())
            assertNull(preloader.findInstalledDirectory())

            val downloadCalls = AtomicInteger(0)
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined,
                downloadRunner = {
                    downloadCalls.incrementAndGet()
                    Result.success(nativeDir)
                },
            )

            assertEquals(GpuAcceleratorSetupState.NotApplicable, controller.state.value)
            controller.startDownload()
            controller.refreshStatus()
            assertEquals(GpuAcceleratorSetupState.NotApplicable, controller.state.value)
            assertEquals(0, downloadCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initial state detects Ready when DLLs already exist without invoking System load`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64").apply { mkdirs() }
        File(nativeDir, WindowsDxcPreloader.DXIL_DLL).writeText("dxil")
        File(nativeDir, WindowsDxcPreloader.DXCOMPILER_DLL).writeText("dxcompiler")

        val loadedPaths = mutableListOf<String>()
        val preloader = createWindowsPreloader(appConfigDir, loadedPaths)
        assertTrue(preloader.isSupportedPlatform())
        assertEquals(nativeDir, preloader.findInstalledDirectory())
        assertTrue(loadedPaths.isEmpty())

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined,
                downloadRunner = { Result.success(nativeDir) },
            )
            assertEquals(GpuAcceleratorSetupState.Ready(nativeDir.absolutePath), controller.state.value)
            assertTrue(loadedPaths.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `transitions Missing to Downloading Verifying Extracting Ready ignores refresh mid-flight and deduplicates startDownload`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val observedStates = mutableListOf<GpuAcceleratorSetupState>()
            val downloadGate = CompletableDeferred<Unit>()
            val verifyGate = CompletableDeferred<Unit>()
            val extractGate = CompletableDeferred<Unit>()
            val downloadStarted = CompletableDeferred<Unit>()
            val invocationCount = AtomicInteger(0)

            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = { onProgress ->
                    invocationCount.incrementAndGet()
                    onProgress(DxcDownloadProgress.Downloading(512L, 1024L))
                    downloadStarted.complete(Unit)
                    downloadGate.await()

                    onProgress(DxcDownloadProgress.Verifying)
                    verifyGate.await()

                    onProgress(DxcDownloadProgress.Extracting)
                    extractGate.await()

                    nativeDir.mkdirs()
                    File(nativeDir, WindowsDxcPreloader.DXIL_DLL).writeText("dxil")
                    File(nativeDir, WindowsDxcPreloader.DXCOMPILER_DLL).writeText("dxcompiler")
                    Result.success(nativeDir)
                },
            )

            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)

            val collectorJob = launch(Dispatchers.Unconfined) {
                controller.state.collect { observedStates.add(it) }
            }

            controller.startDownload()
            withTimeout(3_000L) { downloadStarted.await() }

            // Duplicate startDownload and refreshStatus mid-flight must not launch another job or reset state
            controller.startDownload()
            controller.refreshStatus()
            assertEquals(1, invocationCount.get())
            assertTrue(controller.state.value is GpuAcceleratorSetupState.Downloading)

            downloadGate.complete(Unit)
            waitUntilState(controller) { it == GpuAcceleratorSetupState.Verifying }
            controller.refreshStatus()
            assertEquals(GpuAcceleratorSetupState.Verifying, controller.state.value)

            verifyGate.complete(Unit)
            waitUntilState(controller) { it == GpuAcceleratorSetupState.Extracting }
            controller.refreshStatus()
            assertEquals(GpuAcceleratorSetupState.Extracting, controller.state.value)

            extractGate.complete(Unit)
            waitUntilState(controller) { it is GpuAcceleratorSetupState.Ready }
            assertEquals(GpuAcceleratorSetupState.Ready(nativeDir.absolutePath), controller.state.value)

            collectorJob.cancel()
            assertTrue(observedStates.any { it is GpuAcceleratorSetupState.Missing })
            assertTrue(observedStates.any { it is GpuAcceleratorSetupState.Downloading })
            assertTrue(observedStates.any { it is GpuAcceleratorSetupState.Verifying })
            assertTrue(observedStates.any { it is GpuAcceleratorSetupState.Extracting })
            assertTrue(observedStates.any { it is GpuAcceleratorSetupState.Ready })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `error state surfaces safe message and retry transitions cleanly to Ready`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val attempts = AtomicInteger(0)
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = { onProgress ->
                    val attempt = attempts.incrementAndGet()
                    onProgress(DxcDownloadProgress.Downloading(128L, 1024L))
                    if (attempt == 1) {
                        Result.failure(IOException("Network connection reset\nstacktrace detail"))
                    } else {
                        onProgress(DxcDownloadProgress.Verifying)
                        onProgress(DxcDownloadProgress.Extracting)
                        nativeDir.mkdirs()
                        File(nativeDir, WindowsDxcPreloader.DXIL_DLL).writeText("dxil")
                        File(nativeDir, WindowsDxcPreloader.DXCOMPILER_DLL).writeText("dxcompiler")
                        Result.success(nativeDir)
                    }
                },
            )

            controller.startDownload()
            waitUntilState(controller) { it is GpuAcceleratorSetupState.Error }
            val errorState = controller.state.value as GpuAcceleratorSetupState.Error
            assertEquals("Network connection reset", errorState.message)

            // Retry from Error state
            controller.startDownload()
            waitUntilState(controller) { it is GpuAcceleratorSetupState.Ready }
            assertEquals(GpuAcceleratorSetupState.Ready(nativeDir.absolutePath), controller.state.value)
            assertEquals(2, attempts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelDownload resets state cleanly to Missing and deletes temp files`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val started = CompletableDeferred<Unit>()
            val cleanedUp = CompletableDeferred<Unit>()
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = { onProgress ->
                    nativeDir.mkdirs()
                    val tmpFile = File(
                        nativeDir,
                        "${WindowsDxcDownloader.TEMP_ARCHIVE_FILE_PREFIX}test${WindowsDxcDownloader.TEMP_ARCHIVE_FILE_SUFFIX}",
                    )
                    tmpFile.writeText("partial")
                    try {
                        onProgress(DxcDownloadProgress.Downloading(7L, 1024L))
                        started.complete(Unit)
                        delay(30_000L)
                        Result.success(nativeDir)
                    } finally {
                        tmpFile.delete()
                        cleanedUp.complete(Unit)
                    }
                },
            )

            controller.startDownload()
            withTimeout(3_000L) { started.await() }
            assertTrue(controller.state.value is GpuAcceleratorSetupState.Downloading)

            controller.cancelDownload()
            withTimeout(3_000L) { cleanedUp.await() }

            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)
            assertFalse(tmpFileExists(nativeDir))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `external CancellationException resets state via refreshStatus inside NonCancellable`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val started = CompletableDeferred<Unit>()
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = { onProgress ->
                    onProgress(DxcDownloadProgress.Downloading(64L, 1024L))
                    started.complete(Unit)
                    throw CancellationException("simulated external cancel")
                },
            )

            controller.startDownload()
            withTimeout(3_000L) { started.await() }
            waitUntilState(controller) { it is GpuAcceleratorSetupState.Missing }
            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelDownload followed immediately by startDownload awaits prior unwind and preserves Error state`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val attempt1Started = CompletableDeferred<Unit>()
            val allowAttempt1Cleanup = CompletableDeferred<Unit>()
            val attempt1CleanedUp = AtomicBoolean(false)
            val attempt2Started = CompletableDeferred<Unit>()
            val attempts = AtomicInteger(0)

            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = { onProgress ->
                    val attempt = attempts.incrementAndGet()
                    if (attempt == 1) {
                        onProgress(DxcDownloadProgress.Downloading(32L, 1024L))
                        attempt1Started.complete(Unit)
                        try {
                            delay(30_000L)
                            Result.failure(IllegalStateException("unexpected completion"))
                        } finally {
                            withContext(NonCancellable) {
                                allowAttempt1Cleanup.await()
                                attempt1CleanedUp.set(true)
                            }
                        }
                    } else {
                        assertTrue("Attempt 2 started before attempt 1 finished unwinding", attempt1CleanedUp.get())
                        attempt2Started.complete(Unit)
                        Result.failure(IOException("Restarted download failed"))
                    }
                },
            )

            controller.startDownload()
            withTimeout(3_000L) { attempt1Started.await() }

            controller.cancelDownload()
            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)

            // Immediately restart before attempt 1 finishes unwinding
            controller.startDownload()
            assertEquals(GpuAcceleratorSetupState.Downloading(0L, null), controller.state.value)
            delay(50L)
            assertFalse(attempt2Started.isCompleted)
            assertEquals(1, attempts.get())

            // Allow attempt 1 to finish unwinding; attempt 2 must run afterwards and its Error must stick
            allowAttempt1Cleanup.complete(Unit)
            withTimeout(3_000L) { attempt2Started.await() }
            waitUntilState(controller) { it is GpuAcceleratorSetupState.Error }
            assertEquals(GpuAcceleratorSetupState.Error("Restarted download failed"), controller.state.value)
            assertTrue(attempt1CleanedUp.get())

            delay(50L)
            assertEquals(GpuAcceleratorSetupState.Error("Restarted download failed"), controller.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `rapid repeated cancelDownload and startDownload cycles wait for prior unwind before final download`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            val attempt1Started = CompletableDeferred<Unit>()
            val allowAttempt1Cleanup = CompletableDeferred<Unit>()
            val attempt1CleanedUp = AtomicBoolean(false)
            val attempts = AtomicInteger(0)

            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = { onProgress ->
                    val attempt = attempts.incrementAndGet()
                    if (attempt == 1) {
                        onProgress(DxcDownloadProgress.Downloading(16L, 1024L))
                        attempt1Started.complete(Unit)
                        try {
                            delay(30_000L)
                            Result.failure(IllegalStateException("unexpected completion"))
                        } finally {
                            withContext(NonCancellable) {
                                allowAttempt1Cleanup.await()
                                attempt1CleanedUp.set(true)
                            }
                        }
                    } else {
                        assertTrue("Final download started before attempt 1 finished unwinding", attempt1CleanedUp.get())
                        onProgress(DxcDownloadProgress.Verifying)
                        onProgress(DxcDownloadProgress.Extracting)
                        nativeDir.mkdirs()
                        File(nativeDir, WindowsDxcPreloader.DXIL_DLL).writeText("dxil")
                        File(nativeDir, WindowsDxcPreloader.DXCOMPILER_DLL).writeText("dxcompiler")
                        Result.success(nativeDir)
                    }
                },
            )

            controller.startDownload()
            withTimeout(3_000L) { attempt1Started.await() }

            // Cancel -> start job2 (awaits job1) -> cancel job2 -> start job3 (must still await job1 & job2)
            controller.cancelDownload()
            controller.startDownload()
            delay(30L)
            controller.cancelDownload()
            controller.startDownload()
            delay(50L)
            assertEquals(1, attempts.get())
            assertEquals(GpuAcceleratorSetupState.Downloading(0L, null), controller.state.value)

            allowAttempt1Cleanup.complete(Unit)
            waitUntilState(controller) { it is GpuAcceleratorSetupState.Ready }
            assertEquals(GpuAcceleratorSetupState.Ready(nativeDir.absolutePath), controller.state.value)
            assertTrue(attempt1CleanedUp.get())
            assertEquals(2, attempts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `concurrent refreshStatus during startDownload startup never clobbers Downloading state`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-race-refresh")
        val workingDir = tempFolder.newFolder("work-race-refresh")
        val nativeDir = File(appConfigDir, "native/windows-x64")

        repeat(300) { iteration ->
            val armHook = AtomicBoolean(false)
            val enteredLock = CountDownLatch(1)
            val downloadStarted = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            lateinit var racerThread: Thread

            val preloader = WindowsDxcPreloader(
                appConfigDir = appConfigDir,
                workingDir = workingDir,
                osNameProvider = { "Windows 11" },
                osArchProvider = { "amd64" },
                envProvider = {
                    if (armHook.compareAndSet(true, false)) {
                        enteredLock.countDown()
                        val deadline = System.nanoTime() + 5_000_000L
                        while (racerThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                            Thread.onSpinWait()
                        }
                    }
                    null
                },
                sysPropProvider = { null },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = DesktopGpuAcceleratorSetupController(
                    preloader = preloader,
                    scope = scope,
                    ioDispatcher = Dispatchers.IO,
                    downloadRunner = {
                        downloadStarted.complete(Unit)
                        allowFinish.await()
                        Result.success(nativeDir)
                    },
                )

                racerThread = Thread {
                    enteredLock.await()
                    controller.refreshStatus()
                }.apply { start() }

                armHook.set(true)
                controller.startDownload()
                racerThread.join(5_000L)
                assertFalse("Racer thread timed out on iteration $iteration", racerThread.isAlive)

                withTimeout(3_000L) { downloadStarted.await() }
                assertTrue(
                    "Iteration $iteration: refreshStatus clobbered Downloading state to ${controller.state.value}",
                    controller.state.value is GpuAcceleratorSetupState.Downloading,
                )

                allowFinish.complete(Unit)
                withTimeout(3_000L) {
                    controller.state.first { it is GpuAcceleratorSetupState.Ready }
                }
            } finally {
                allowFinish.complete(Unit)
                scope.cancel()
            }
        }
    }

    @Test
    fun `concurrent startDownload during startDownload startup never launches duplicate download`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-race-duplicate")
        val workingDir = tempFolder.newFolder("work-race-duplicate")
        val nativeDir = File(appConfigDir, "native/windows-x64")

        repeat(200) { iteration ->
            val armHook = AtomicBoolean(false)
            val enteredLock = CountDownLatch(1)
            val firstDownloadStarted = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            val invocationCount = AtomicInteger(0)
            lateinit var racerThread: Thread

            val preloader = WindowsDxcPreloader(
                appConfigDir = appConfigDir,
                workingDir = workingDir,
                osNameProvider = { "Windows 11" },
                osArchProvider = { "amd64" },
                envProvider = {
                    if (armHook.compareAndSet(true, false)) {
                        enteredLock.countDown()
                        val deadline = System.nanoTime() + 5_000_000L
                        while (racerThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                            Thread.onSpinWait()
                        }
                    }
                    null
                },
                sysPropProvider = { null },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = DesktopGpuAcceleratorSetupController(
                    preloader = preloader,
                    scope = scope,
                    ioDispatcher = Dispatchers.IO,
                    downloadRunner = {
                        invocationCount.incrementAndGet()
                        firstDownloadStarted.complete(Unit)
                        allowFinish.await()
                        Result.success(nativeDir)
                    },
                )

                racerThread = Thread {
                    enteredLock.await()
                    controller.startDownload()
                }.apply { start() }

                armHook.set(true)
                controller.startDownload()
                racerThread.join(5_000L)
                assertFalse("Racer thread timed out on iteration $iteration", racerThread.isAlive)

                withTimeout(3_000L) { firstDownloadStarted.await() }
                yield()
                assertEquals(
                    "Iteration $iteration: duplicate download started concurrently",
                    1,
                    invocationCount.get(),
                )

                allowFinish.complete(Unit)
                withTimeout(3_000L) {
                    controller.state.first { it is GpuAcceleratorSetupState.Ready }
                }
                assertEquals(1, invocationCount.get())
            } finally {
                allowFinish.complete(Unit)
                scope.cancel()
            }
        }
    }

    @Test
    fun `scope cancelled before download dispatch resets Downloading state cleanly`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-scope-cancel")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runnerInvoked = AtomicBoolean(false)
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = {
                    runnerInvoked.set(true)
                    Result.success(File(appConfigDir, "native/windows-x64"))
                },
            )

            scope.cancel()
            controller.startDownload()
            assertFalse(runnerInvoked.get())
            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scope cancelled mid-startDownload before job start cleans up activeJob and resets state`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-mid-start-cancel")
        val workingDir = tempFolder.newFolder("work-mid-start-cancel")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cancelOnEnvLookup = AtomicBoolean(false)
        val preloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            workingDir = workingDir,
            osNameProvider = { "Windows 11" },
            osArchProvider = { "amd64" },
            envProvider = {
                if (cancelOnEnvLookup.compareAndSet(true, false)) {
                    scope.cancel()
                }
                null
            },
            sysPropProvider = { null },
        )
        try {
            val runnerInvoked = AtomicBoolean(false)
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                downloadRunner = {
                    runnerInvoked.set(true)
                    Result.success(File(appConfigDir, "native/windows-x64"))
                },
            )

            cancelOnEnvLookup.set(true)
            controller.startDownload()
            assertFalse(runnerInvoked.get())
            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scope cancelled after dispatch and before coroutine execution clears activeJob and resets state`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-predispatch-cancel")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val queuedTasks = mutableListOf<Runnable>()
        val manualDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                synchronized(queuedTasks) {
                    queuedTasks.add(block)
                }
            }
        }
        try {
            val runnerInvoked = AtomicBoolean(false)
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = manualDispatcher,
                downloadRunner = {
                    runnerInvoked.set(true)
                    Result.success(File(appConfigDir, "native/windows-x64"))
                },
            )

            controller.startDownload()
            assertEquals(GpuAcceleratorSetupState.Downloading(0L, null), controller.state.value)
            assertEquals(1, synchronized(queuedTasks) { queuedTasks.size })

            // Cancel scope before the dispatched continuation executes
            scope.cancel()

            // Draining the cancelled continuation skips try/catch/finally, so invokeOnCompletion
            // must clear activeJob and reset state without requiring refreshStatus().
            synchronized(queuedTasks) { queuedTasks.toList() }.forEach { it.run() }
            assertFalse(runnerInvoked.get())
            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)
            controller.refreshStatus()
            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `unconfined dispatcher synchronous success failure and cancellation do not deadlock`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-unconfined")
        val nativeDir = File(appConfigDir, "native/windows-x64")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val attempt = AtomicInteger(0)
            val controller = DesktopGpuAcceleratorSetupController(
                preloader = preloader,
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined,
                downloadRunner = {
                    when (attempt.incrementAndGet()) {
                        1 -> throw CancellationException("sync cancel")
                        2 -> Result.failure(IOException("sync failure"))
                        else -> Result.success(nativeDir)
                    }
                },
            )

            controller.startDownload()
            assertEquals(GpuAcceleratorSetupState.Missing(), controller.state.value)

            controller.startDownload()
            assertEquals(GpuAcceleratorSetupState.Error("sync failure"), controller.state.value)

            controller.startDownload()
            assertEquals(GpuAcceleratorSetupState.Ready(nativeDir.absolutePath), controller.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `racing cancelDownload and startDownload never clobbers subsequent Downloading or Error state`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-cancel-start-race")
        val workingDir = tempFolder.newFolder("work-cancel-start-race")
        val nativeDir = File(appConfigDir, "native/windows-x64")

        repeat(200) { iteration ->
            val armPreloaderHook = AtomicBoolean(false)
            val startEntered = CountDownLatch(1)
            val attempt1Started = CompletableDeferred<Unit>()
            val allowAttempt2Finish = CompletableDeferred<Unit>()
            val attempts = AtomicInteger(0)
            lateinit var cancelThread: Thread

            val preloader = WindowsDxcPreloader(
                appConfigDir = appConfigDir,
                workingDir = workingDir,
                osNameProvider = { "Windows 11" },
                osArchProvider = { "amd64" },
                envProvider = {
                    if (armPreloaderHook.compareAndSet(true, false)) {
                        startEntered.countDown()
                        val deadline = System.nanoTime() + 5_000_000L
                        while (cancelThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                            Thread.onSpinWait()
                        }
                    }
                    null
                },
                sysPropProvider = { null },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = DesktopGpuAcceleratorSetupController(
                    preloader = preloader,
                    scope = scope,
                    ioDispatcher = Dispatchers.IO,
                    downloadRunner = {
                        if (attempts.incrementAndGet() == 1) {
                            attempt1Started.complete(Unit)
                            delay(30_000L)
                            Result.success(nativeDir)
                        } else {
                            allowAttempt2Finish.await()
                            Result.failure(IOException("attempt 2 error"))
                        }
                    },
                )

                controller.startDownload()
                withTimeout(3_000L) { attempt1Started.await() }

                controller.cancelDownload()
                // Race a fresh startDownload against another cancelDownload/refreshStatus cycle, or
                // observe that a subsequent startDownload transitions cleanly to Error after completion.
                cancelThread = Thread {
                    startEntered.await()
                    controller.refreshStatus()
                }.apply { start() }

                armPreloaderHook.set(true)
                controller.startDownload()
                cancelThread.join(5_000L)
                assertFalse("Racer thread timed out on iteration $iteration", cancelThread.isAlive)

                assertTrue(
                    "Iteration $iteration: expected Downloading state, got ${controller.state.value}",
                    controller.state.value is GpuAcceleratorSetupState.Downloading,
                )

                allowAttempt2Finish.complete(Unit)
                withTimeout(3_000L) {
                    controller.state.first { it is GpuAcceleratorSetupState.Error }
                }
                assertEquals(GpuAcceleratorSetupState.Error("attempt 2 error"), controller.state.value)
            } finally {
                allowAttempt2Finish.complete(Unit)
                scope.cancel()
            }
        }
    }

    @Test
    fun `concurrent cancelDownload and startDownload never clobbers restarted download outcome`() = runBlocking {
        val appConfigDir = tempFolder.newFolder("config-concurrent-cancel-start")
        val preloader = createWindowsPreloader(appConfigDir, mutableListOf())
        val nativeDir = File(appConfigDir, "native/windows-x64")

        repeat(150) { iteration ->
            val attempt1Started = CompletableDeferred<Unit>()
            val attempt2Started = CompletableDeferred<Unit>()
            val attempts = AtomicInteger(0)
            val barrier = CyclicBarrier(2)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = DesktopGpuAcceleratorSetupController(
                    preloader = preloader,
                    scope = scope,
                    ioDispatcher = Dispatchers.IO,
                    downloadRunner = {
                        if (attempts.incrementAndGet() == 1) {
                            attempt1Started.complete(Unit)
                            delay(30_000L)
                            Result.success(nativeDir)
                        } else {
                            attempt2Started.complete(Unit)
                            Result.failure(IOException("attempt 2 error"))
                        }
                    },
                )

                controller.startDownload()
                withTimeout(3_000L) { attempt1Started.await() }

                val cancelThread = Thread {
                    barrier.await()
                    controller.cancelDownload()
                }.apply { start() }

                barrier.await()
                // Attempt restart concurrently while cancelDownload runs; once cancelThread clears activeJob,
                // startDownload launches attempt 2 whose Error state must not be clobbered by cancelThread.
                var launchedRestart = false
                while (cancelThread.isAlive || !launchedRestart) {
                    controller.startDownload()
                    if (attempts.get() >= 2 || controller.state.value is GpuAcceleratorSetupState.Error) {
                        launchedRestart = true
                        break
                    }
                    if (!cancelThread.isAlive) {
                        controller.startDownload()
                        launchedRestart = true
                        break
                    }
                    Thread.yield()
                }
                cancelThread.join(5_000L)
                assertFalse("Cancel thread timed out on iteration $iteration", cancelThread.isAlive)

                withTimeout(3_000L) { attempt2Started.await() }
                withTimeout(3_000L) {
                    controller.state.first { it is GpuAcceleratorSetupState.Error }
                }
                // Let any final state emissions settle and ensure Error sticks
                yield()
                assertEquals(
                    "Iteration $iteration: concurrent cancelDownload clobbered restarted Error state",
                    GpuAcceleratorSetupState.Error("attempt 2 error"),
                    controller.state.value,
                )
            } finally {
                scope.cancel()
            }
        }
    }

    private fun tmpFileExists(dir: File): Boolean =
        dir.listFiles()?.any {
            it.name.startsWith(WindowsDxcDownloader.TEMP_ARCHIVE_FILE_PREFIX) &&
                it.name.endsWith(WindowsDxcDownloader.TEMP_ARCHIVE_FILE_SUFFIX)
        } == true

    private suspend fun waitUntilState(
        controller: DesktopGpuAcceleratorSetupController,
        predicate: (GpuAcceleratorSetupState) -> Boolean,
    ) {
        withTimeout(3_000L) {
            while (!predicate(controller.state.value)) {
                delay(10L)
            }
        }
    }

    private fun createWindowsPreloader(
        appConfigDir: File,
        loadedPaths: MutableList<String>,
    ): WindowsDxcPreloader = WindowsDxcPreloader(
        appConfigDir = appConfigDir,
        workingDir = tempFolder.newFolder(),
        osNameProvider = { "Windows 11" },
        osArchProvider = { "amd64" },
        envProvider = { null },
        sysPropProvider = { null },
        dllLoader = loadedPaths::add,
    )
}
