package com.cinchrt.desktop.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WindowsDxcPreloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `skips preload on non-Windows OS and non-x64 Windows architectures`() {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64").apply { mkdirs() }
        createDummyDxcDlls(nativeDir)

        val loadedPaths = mutableListOf<String>()

        val linuxPreloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            osNameProvider = { "Linux" },
            osArchProvider = { "amd64" },
            envProvider = { null },
            sysPropProvider = { null },
            dllLoader = loadedPaths::add,
        )
        assertEquals(DxcPreloadResult.SkippedNonWindows, linuxPreloader.preloadIfNeeded())

        val macPreloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            osNameProvider = { "Mac OS X" },
            osArchProvider = { "aarch64" },
            envProvider = { null },
            sysPropProvider = { null },
            dllLoader = loadedPaths::add,
        )
        assertEquals(DxcPreloadResult.SkippedNonWindows, macPreloader.preloadIfNeeded())

        val winArmPreloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            osNameProvider = { "Windows 11" },
            osArchProvider = { "aarch64" },
            envProvider = { null },
            sysPropProvider = { null },
            dllLoader = loadedPaths::add,
        )
        assertEquals(DxcPreloadResult.SkippedNonWindows, winArmPreloader.preloadIfNeeded())
        assertTrue(loadedPaths.isEmpty())
    }

    @Test
    fun `returns NotFound when DLLs are absent or incomplete`() {
        val appConfigDir = tempFolder.newFolder("config")
        val workingDir = tempFolder.newFolder("work")
        val partialDir = File(appConfigDir, "native/windows-x64").apply { mkdirs() }
        File(partialDir, WindowsDxcPreloader.DXIL_DLL).writeText("stub")

        val loadedPaths = mutableListOf<String>()
        val preloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            workingDir = workingDir,
            osNameProvider = { "Windows 11" },
            osArchProvider = { "amd64" },
            envProvider = { null },
            sysPropProvider = { null },
            dllLoader = loadedPaths::add,
        )

        assertEquals(DxcPreloadResult.NotFound, preloader.preloadIfNeeded())
        assertTrue(loadedPaths.isEmpty())
    }

    @Test
    fun `loads dxil before dxcompiler idempotently and respects candidate precedence`() {
        val envDir = tempFolder.newFolder("env-dxc")
        val sysPropDir = tempFolder.newFolder("prop-dxc")
        val appConfigDir = tempFolder.newFolder("config")
        val appNativeDir = File(appConfigDir, "native/windows-x64").apply { mkdirs() }
        val workingDir = tempFolder.newFolder("work")
        val workNativeDir = File(workingDir, "native/windows-x64").apply { mkdirs() }

        createDummyDxcDlls(envDir)
        createDummyDxcDlls(sysPropDir)
        createDummyDxcDlls(appNativeDir)
        createDummyDxcDlls(workNativeDir)

        val loadedPaths = mutableListOf<String>()
        val preloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            workingDir = workingDir,
            osNameProvider = { "Windows 10" },
            osArchProvider = { "x86_64" },
            envProvider = { key -> if (key == WindowsDxcPreloader.ENV_DXC_DIR) envDir.absolutePath else null },
            sysPropProvider = { key -> if (key == WindowsDxcPreloader.SYS_PROP_DXC_DIR) sysPropDir.absolutePath else null },
            dllLoader = loadedPaths::add,
        )

        val first = preloader.preloadIfNeeded()
        val second = preloader.preloadIfNeeded()

        assertEquals(DxcPreloadResult.Loaded(envDir), first)
        assertEquals(first, second)
        assertEquals(
            listOf(
                File(envDir, WindowsDxcPreloader.DXIL_DLL).absolutePath,
                File(envDir, WindowsDxcPreloader.DXCOMPILER_DLL).absolutePath,
            ),
            loadedPaths,
        )
    }

    @Test
    fun `falls through to sysprop then appConfigDir then workingDir`() {
        val appConfigDir = tempFolder.newFolder("config")
        val workingDir = tempFolder.newFolder("work")
        val workNativeDir = File(workingDir, "native/windows-x64").apply { mkdirs() }
        createDummyDxcDlls(workNativeDir)

        val loadedPaths = mutableListOf<String>()
        val preloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            workingDir = workingDir,
            osNameProvider = { "Windows 11" },
            osArchProvider = { "amd64" },
            envProvider = { null },
            sysPropProvider = { null },
            dllLoader = loadedPaths::add,
        )

        val result = preloader.preloadIfNeeded()
        assertEquals(DxcPreloadResult.Loaded(workNativeDir), result)
        assertEquals(2, loadedPaths.size)
    }

    @Test
    fun `returns non-fatal Failed result when System load throws UnsatisfiedLinkError`() {
        val appConfigDir = tempFolder.newFolder("config")
        val nativeDir = File(appConfigDir, "native/windows-x64").apply { mkdirs() }
        createDummyDxcDlls(nativeDir)

        val preloader = WindowsDxcPreloader(
            appConfigDir = appConfigDir,
            osNameProvider = { "Windows 11" },
            osArchProvider = { "amd64" },
            envProvider = { null },
            sysPropProvider = { null },
            dllLoader = { path -> throw UnsatisfiedLinkError("Cannot load $path (error 87)") },
        )

        val result = preloader.preloadIfNeeded()
        assertTrue(result is DxcPreloadResult.Failed)
        val failed = result as DxcPreloadResult.Failed
        assertTrue(failed.error.contains("error 87"))
        assertTrue(failed.cause is UnsatisfiedLinkError)
    }

    private fun createDummyDxcDlls(dir: File) {
        File(dir, WindowsDxcPreloader.DXIL_DLL).writeText("dxil")
        File(dir, WindowsDxcPreloader.DXCOMPILER_DLL).writeText("dxcompiler")
    }
}
