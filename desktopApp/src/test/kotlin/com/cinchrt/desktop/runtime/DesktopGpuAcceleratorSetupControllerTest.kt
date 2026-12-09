package com.cinchrt.desktop.runtime

import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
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
                    val tmpFile = File(nativeDir, WindowsDxcDownloader.TEMP_ARCHIVE_FILE_NAME)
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
            assertFalse(File(nativeDir, WindowsDxcDownloader.TEMP_ARCHIVE_FILE_NAME).exists())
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
