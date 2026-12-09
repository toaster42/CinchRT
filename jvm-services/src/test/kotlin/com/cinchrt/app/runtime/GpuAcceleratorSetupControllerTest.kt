package com.cinchrt.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class GpuAcceleratorSetupControllerTest {

    @Test
    fun `NoOpGpuAcceleratorSetupController stays NotApplicable on all lifecycle calls`() {
        assertSame(
            GpuAcceleratorSetupState.NotApplicable,
            NoOpGpuAcceleratorSetupController.state.value,
        )

        NoOpGpuAcceleratorSetupController.refreshStatus()
        NoOpGpuAcceleratorSetupController.startDownload()
        NoOpGpuAcceleratorSetupController.cancelDownload()

        assertSame(
            GpuAcceleratorSetupState.NotApplicable,
            NoOpGpuAcceleratorSetupController.state.value,
        )
    }

    @Test
    fun `GpuAcceleratorSetupState variants preserve properties and defaults`() {
        val notApplicable: GpuAcceleratorSetupState = GpuAcceleratorSetupState.NotApplicable
        assertEquals(GpuAcceleratorSetupState.NotApplicable, notApplicable)

        val missingDefault = GpuAcceleratorSetupState.Missing()
        assertEquals(31, missingDefault.estimatedDownloadMb)
        val missingCustom = GpuAcceleratorSetupState.Missing(estimatedDownloadMb = 42)
        assertEquals(42, missingCustom.estimatedDownloadMb)

        val downloadingKnown = GpuAcceleratorSetupState.Downloading(
            bytesDownloaded = 1_024L,
            totalBytes = 32_522_444L,
        )
        assertEquals(1_024L, downloadingKnown.bytesDownloaded)
        assertEquals(32_522_444L, downloadingKnown.totalBytes)

        val downloadingUnknown = GpuAcceleratorSetupState.Downloading(
            bytesDownloaded = 512L,
            totalBytes = null,
        )
        assertEquals(512L, downloadingUnknown.bytesDownloaded)
        assertNull(downloadingUnknown.totalBytes)

        val verifying: GpuAcceleratorSetupState = GpuAcceleratorSetupState.Verifying
        assertEquals(GpuAcceleratorSetupState.Verifying, verifying)

        val extracting: GpuAcceleratorSetupState = GpuAcceleratorSetupState.Extracting
        assertEquals(GpuAcceleratorSetupState.Extracting, extracting)

        val ready = GpuAcceleratorSetupState.Ready(directoryPath = "C:/Users/test/.cinchrt/native/windows-x64")
        assertEquals("C:/Users/test/.cinchrt/native/windows-x64", ready.directoryPath)

        val error = GpuAcceleratorSetupState.Error(message = "Checksum verification failed")
        assertEquals("Checksum verification failed", error.message)
    }
}
