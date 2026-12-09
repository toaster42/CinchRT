package com.cinchrt.desktop.runtime

import java.io.File
import java.util.Locale

/**
 * Outcome of attempting to preload Windows DirectX Shader Compiler (`dxil.dll` and `dxcompiler.dll`)
 * before initializing LiteRT-LM's Dawn D3D12 GPU backend.
 */
sealed interface DxcPreloadResult {
    data object SkippedNonWindows : DxcPreloadResult
    data class Loaded(val directory: File) : DxcPreloadResult
    data object NotFound : DxcPreloadResult
    data class Failed(val error: String, val cause: Throwable? = null) : DxcPreloadResult
}

/**
 * Preloads `dxil.dll` and `dxcompiler.dll` on Windows x64 (`amd64` / `x86_64`) via [System.load]
 * before LiteRT-LM `Engine` construction with `Backend.GPU()`.
 *
 * Dawn's D3D12 `EnsureDXCLibraries` fails with Win32 Error 87 when relying solely on `PATH`;
 * explicit `System.load(dxil)` followed by `System.load(dxcompiler)` preloads both modules
 * into the JVM process. Failures or missing DLLs are non-fatal so `BackendResolver` can fall back
 * cleanly to `Backend.CPU`.
 */
class WindowsDxcPreloader(
    private val appConfigDir: File,
    private val workingDir: File = File(System.getProperty("user.dir", ".")),
    private val osNameProvider: () -> String = { System.getProperty("os.name", "") },
    private val osArchProvider: () -> String = { System.getProperty("os.arch", "") },
    private val envProvider: (String) -> String? = System::getenv,
    private val sysPropProvider: (String) -> String? = System::getProperty,
    private val dllLoader: (String) -> Unit = System::load,
) {
    private val lock = Any()
    private var cachedLoaded: DxcPreloadResult.Loaded? = null

    fun isSupportedPlatform(): Boolean = isWindowsX64()

    fun findInstalledDirectory(): File? = synchronized(lock) {
        if (!isWindowsX64()) {
            return@synchronized null
        }
        cachedLoaded?.let { return@synchronized it.directory }
        for (candidateDir in candidateDirectories()) {
            val dxilFile = File(candidateDir, DXIL_DLL)
            val dxcompilerFile = File(candidateDir, DXCOMPILER_DLL)
            if (dxilFile.isFile && dxcompilerFile.isFile) {
                return@synchronized candidateDir
            }
        }
        null
    }

    fun preloadIfNeeded(): DxcPreloadResult = synchronized(lock) {
        if (!isWindowsX64()) {
            return@synchronized DxcPreloadResult.SkippedNonWindows
        }

        cachedLoaded?.let { return@synchronized it }

        for (candidateDir in candidateDirectories()) {
            val dxilFile = File(candidateDir, DXIL_DLL)
            val dxcompilerFile = File(candidateDir, DXCOMPILER_DLL)
            if (!dxilFile.isFile || !dxcompilerFile.isFile) {
                continue
            }

            return@synchronized try {
                // dxcompiler.dll imports dxil.dll, so load dxil.dll first.
                dllLoader(dxilFile.absolutePath)
                dllLoader(dxcompilerFile.absolutePath)
                DxcPreloadResult.Loaded(candidateDir).also { cachedLoaded = it }
            } catch (error: LinkageError) {
                DxcPreloadResult.Failed(
                    error = error.message?.takeIf { it.isNotBlank() }
                        ?: "Failed to load DXC libraries from ${candidateDir.absolutePath}",
                    cause = error,
                )
            } catch (error: SecurityException) {
                DxcPreloadResult.Failed(
                    error = error.message?.takeIf { it.isNotBlank() }
                        ?: "Security error loading DXC libraries from ${candidateDir.absolutePath}",
                    cause = error,
                )
            } catch (error: Exception) {
                DxcPreloadResult.Failed(
                    error = error.message?.takeIf { it.isNotBlank() }
                        ?: "Unexpected error loading DXC libraries from ${candidateDir.absolutePath}",
                    cause = error,
                )
            }
        }

        DxcPreloadResult.NotFound
    }

    internal fun candidateDirectories(): List<File> {
        val dirs = ArrayList<File>(4)
        val seenPaths = HashSet<String>()

        fun addCandidate(dir: File?) {
            if (dir == null) return
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            if (seenPaths.add(key)) {
                dirs.add(dir)
            }
        }

        envProvider(ENV_DXC_DIR)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { addCandidate(File(it)) }

        sysPropProvider(SYS_PROP_DXC_DIR)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { addCandidate(File(it)) }

        addCandidate(File(appConfigDir, NATIVE_SUBDIR))
        addCandidate(File(workingDir, NATIVE_SUBDIR))

        return dirs
    }

    private fun isWindowsX64(): Boolean {
        val osName = osNameProvider().trim()
        if (!osName.startsWith("Windows", ignoreCase = true)) {
            return false
        }
        val arch = osArchProvider().trim().lowercase(Locale.ROOT)
        return arch == "amd64" || arch == "x86_64"
    }

    companion object {
        const val ENV_DXC_DIR = "CINCHRT_DXC_DIR"
        const val SYS_PROP_DXC_DIR = "cinchrt.dxc.dir"
        const val DXIL_DLL = "dxil.dll"
        const val DXCOMPILER_DLL = "dxcompiler.dll"
        private const val NATIVE_SUBDIR = "native/windows-x64"
    }
}
