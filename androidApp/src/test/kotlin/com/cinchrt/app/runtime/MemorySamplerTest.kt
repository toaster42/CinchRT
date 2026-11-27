package com.cinchrt.app.runtime

import android.app.ActivityManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemorySamplerTest {

    @Test
    fun deviceTotalAndAvailableRamReadFromActivityManager() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo().apply {
            totalMem = 12L * 1024L * 1024L * 1024L // 12 GiB
            availMem = 5L * 1024L * 1024L * 1024L  // 5 GiB
        }
        shadowOf(activityManager).setMemoryInfo(memoryInfo)

        val monitor = AndroidDeviceMemoryMonitor(context)

        assertEquals(12_288L, monitor.deviceTotalRamMb())
        assertEquals(5_120L, monitor.deviceAvailableRamMb())
    }

    @Test
    fun currentProcessMemoryCombinesNativeAndJvmHeapOrUsesLargerPssEstimate() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val heapDominated = AndroidDeviceMemoryMonitor(
            context = context,
            nativeHeapAllocatedBytes = { 512L * 1024L * 1024L },
            processPssKb = { 0L }
        )
        assertTrue(heapDominated.currentProcessMemoryMb() >= 512L)

        val pssDominated = AndroidDeviceMemoryMonitor(
            context = context,
            nativeHeapAllocatedBytes = { 64L * 1024L * 1024L },
            processPssKb = { 3_072L * 1024L } // 3072 MiB
        )
        assertEquals(3_072L, pssDominated.currentProcessMemoryMb())
    }
}
