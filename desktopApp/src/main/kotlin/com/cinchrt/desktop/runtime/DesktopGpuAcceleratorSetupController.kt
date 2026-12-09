package com.cinchrt.desktop.runtime

import com.cinchrt.app.runtime.GpuAcceleratorSetupController
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Desktop implementation of [GpuAcceleratorSetupController] backed by [WindowsDxcDownloader] and
 * [WindowsDxcPreloader].
 */
class DesktopGpuAcceleratorSetupController internal constructor(
    private val preloader: WindowsDxcPreloader,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val downloadRunner: suspend ((DxcDownloadProgress) -> Unit) -> Result<File>,
) : GpuAcceleratorSetupController {

    constructor(
        downloader: WindowsDxcDownloader,
        preloader: WindowsDxcPreloader,
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        preloader = preloader,
        scope = scope,
        ioDispatcher = ioDispatcher,
        downloadRunner = { onProgress -> downloader.downloadAndInstall(onProgress) },
    )

    private val lock = Any()
    private var activeJob: Job? = null
    private var activeGeneration: Long = 0L

    private val _state = MutableStateFlow(computeIdleState())
    override val state: StateFlow<GpuAcceleratorSetupState> = _state.asStateFlow()

    override fun refreshStatus() {
        synchronized(lock) {
            if (activeJob?.isActive == true) {
                return
            }
            _state.value = computeIdleState()
        }
    }

    override fun startDownload() {
        val job: Job
        synchronized(lock) {
            if (!preloader.isSupportedPlatform()) {
                _state.value = GpuAcceleratorSetupState.NotApplicable
                return
            }
            if (activeJob?.isActive == true) {
                return
            }
            if (!scope.isActive) {
                _state.value = computeIdleState()
                return
            }

            val existingDir = preloader.findInstalledDirectory()
            if (existingDir != null) {
                when (val preloadResult = preloader.preloadIfNeeded()) {
                    is DxcPreloadResult.Loaded -> {
                        _state.value = GpuAcceleratorSetupState.Ready(preloadResult.directory.absolutePath)
                        return
                    }
                    DxcPreloadResult.SkippedNonWindows -> {
                        _state.value = GpuAcceleratorSetupState.NotApplicable
                        return
                    }
                    is DxcPreloadResult.Failed,
                    DxcPreloadResult.NotFound,
                    -> Unit
                }
            }

            val generation = ++activeGeneration
            _state.value = GpuAcceleratorSetupState.Downloading(bytesDownloaded = 0L, totalBytes = null)

            var launchedJob: Job? = null
            launchedJob = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                try {
                    val result = downloadRunner { progress ->
                        synchronized(lock) {
                            if (activeGeneration == generation && activeJob === launchedJob) {
                                _state.value = mapProgressToState(progress)
                            }
                        }
                    }
                    result.fold(
                        onSuccess = { dir ->
                            synchronized(lock) {
                                if (activeGeneration == generation && activeJob === launchedJob) {
                                    activeJob = null
                                    _state.value = GpuAcceleratorSetupState.Ready(dir.absolutePath)
                                }
                            }
                        },
                        onFailure = { error ->
                            if (error is CancellationException) {
                                throw error
                            }
                            synchronized(lock) {
                                if (activeGeneration == generation && activeJob === launchedJob) {
                                    activeJob = null
                                    _state.value = GpuAcceleratorSetupState.Error(safeErrorMessage(error))
                                }
                            }
                        },
                    )
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        synchronized(lock) {
                            if (activeJob === launchedJob) {
                                activeJob = null
                            }
                        }
                        refreshStatus()
                    }
                    throw cancelled
                } catch (error: Throwable) {
                    synchronized(lock) {
                        if (activeGeneration == generation && activeJob === launchedJob) {
                            activeJob = null
                            _state.value = GpuAcceleratorSetupState.Error(safeErrorMessage(error))
                        }
                    }
                } finally {
                    synchronized(lock) {
                        if (activeJob === launchedJob) {
                            activeJob = null
                        }
                    }
                }
            }
            activeJob = launchedJob
            job = launchedJob
        }

        job.start()
        if (job.isCancelled) {
            synchronized(lock) {
                if (activeJob === job) {
                    activeJob = null
                }
            }
            refreshStatus()
        }
    }

    override fun cancelDownload() {
        val jobToCancel: Job?
        synchronized(lock) {
            activeGeneration += 1
            jobToCancel = activeJob
            activeJob = null
        }
        jobToCancel?.cancel()
        refreshStatus()
    }

    private fun computeIdleState(): GpuAcceleratorSetupState {
        if (!preloader.isSupportedPlatform()) {
            return GpuAcceleratorSetupState.NotApplicable
        }
        val installedDir = preloader.findInstalledDirectory()
        return if (installedDir != null) {
            GpuAcceleratorSetupState.Ready(installedDir.absolutePath)
        } else {
            GpuAcceleratorSetupState.Missing()
        }
    }

    private fun mapProgressToState(progress: DxcDownloadProgress): GpuAcceleratorSetupState =
        when (progress) {
            is DxcDownloadProgress.Downloading -> GpuAcceleratorSetupState.Downloading(
                bytesDownloaded = progress.bytesDownloaded,
                totalBytes = progress.totalBytes,
            )
            DxcDownloadProgress.Verifying -> GpuAcceleratorSetupState.Verifying
            DxcDownloadProgress.Extracting -> GpuAcceleratorSetupState.Extracting
        }

    private fun safeErrorMessage(error: Throwable?): String {
        val raw = error?.message?.trim()
        if (raw.isNullOrEmpty()) {
            return DEFAULT_ERROR_MESSAGE
        }
        return raw.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_ERROR_CHARS)
            ?: DEFAULT_ERROR_MESSAGE
    }

    private companion object {
        const val DEFAULT_ERROR_MESSAGE = "Failed to download Windows DXC GPU runtime."
        const val MAX_ERROR_CHARS = 300
    }
}
