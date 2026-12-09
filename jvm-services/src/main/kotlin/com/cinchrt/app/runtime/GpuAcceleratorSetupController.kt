package com.cinchrt.app.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Represents the lifecycle state of optional platform-specific GPU accelerator runtime setup
 * (for example, on-demand Windows DirectX Shader Compiler binaries).
 */
sealed interface GpuAcceleratorSetupState {
    /** GPU accelerator setup is not applicable on the current platform. */
    data object NotApplicable : GpuAcceleratorSetupState

    /**
     * Required GPU accelerator binaries are not yet installed locally.
     *
     * @property estimatedDownloadMb Approximate download size in megabytes shown to the user.
     */
    data class Missing(val estimatedDownloadMb: Int = 31) : GpuAcceleratorSetupState

    /**
     * Accelerator archive download is in progress.
     *
     * @property bytesDownloaded Number of bytes received so far.
     * @property totalBytes Total archive size in bytes if known, or `null` when unknown.
     */
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long?) : GpuAcceleratorSetupState

    /** Downloaded archive integrity (such as SHA-256 verification) is being checked. */
    data object Verifying : GpuAcceleratorSetupState

    /** Verified accelerator binaries are being extracted and staged atomically. */
    data object Extracting : GpuAcceleratorSetupState

    /**
     * Accelerator binaries are installed and preloaded from [directoryPath].
     *
     * @property directoryPath Local directory containing the installed runtime binaries.
     */
    data class Ready(val directoryPath: String) : GpuAcceleratorSetupState

    /**
     * Accelerator setup failed with a user-facing [message].
     *
     * @property message Safe diagnostic message describing the failure.
     */
    data class Error(val message: String) : GpuAcceleratorSetupState
}

/**
 * Coordinates inspection, download, and cancellation of optional GPU accelerator dependencies.
 */
interface GpuAcceleratorSetupController {
    /** Current setup state observed by UI components. */
    val state: StateFlow<GpuAcceleratorSetupState>

    /** Re-evaluates whether required accelerator binaries are present or applicable. */
    fun refreshStatus()

    /** Starts downloading and installing the accelerator binaries if not already active. */
    fun startDownload()

    /** Requests cooperative cancellation of an in-flight download, if any. */
    fun cancelDownload()
}

/**
 * Default [GpuAcceleratorSetupController] for platforms that do not require on-demand GPU setup.
 */
object NoOpGpuAcceleratorSetupController : GpuAcceleratorSetupController {
    override val state: StateFlow<GpuAcceleratorSetupState> =
        MutableStateFlow(GpuAcceleratorSetupState.NotApplicable)

    override fun refreshStatus() = Unit

    override fun startDownload() = Unit

    override fun cancelDownload() = Unit
}
