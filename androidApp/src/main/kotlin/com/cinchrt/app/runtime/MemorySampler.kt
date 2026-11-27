package com.cinchrt.app.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Debug

/**
 * Provides device-level RAM capacity and current process memory consumption in megabytes (MiB).
 */
interface DeviceMemoryMonitor {
    fun deviceTotalRamMb(): Long
    fun deviceAvailableRamMb(): Long
    fun currentProcessMemoryMb(): Long
}

/**
 * Android [DeviceMemoryMonitor] backed by [ActivityManager.MemoryInfo], [Debug] native/PSS
 * counters, and JVM [Runtime] heap metrics.
 */
class AndroidDeviceMemoryMonitor(
    context: Context,
    private val runtime: Runtime = Runtime.getRuntime(),
    private val nativeHeapAllocatedBytes: () -> Long = { Debug.getNativeHeapAllocatedSize() },
    private val processPssKb: () -> Long = { runCatching { Debug.getPss() }.getOrDefault(0L) }
) : DeviceMemoryMonitor {

    private val appContext: Context = context.applicationContext ?: context
    private val activityManager: ActivityManager? =
        appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    override fun deviceTotalRamMb(): Long =
        readMemoryInfo().totalMem.coerceAtLeast(0L) / BYTES_PER_MB

    override fun deviceAvailableRamMb(): Long =
        readMemoryInfo().availMem.coerceAtLeast(0L) / BYTES_PER_MB

    override fun currentProcessMemoryMb(): Long {
        val nativeBytes = nativeHeapAllocatedBytes().coerceAtLeast(0L)
        val jvmBytes = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val combinedHeapMb = (nativeBytes + jvmBytes) / BYTES_PER_MB
        val pssMb = processPssKb().coerceAtLeast(0L) / KB_PER_MB
        return maxOf(combinedHeapMb, pssMb)
    }

    private fun readMemoryInfo(): ActivityManager.MemoryInfo {
        val info = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(info)
        return info
    }

    private companion object {
        const val KB_PER_MB = 1024L
        const val BYTES_PER_MB = 1024L * 1024L
    }
}
