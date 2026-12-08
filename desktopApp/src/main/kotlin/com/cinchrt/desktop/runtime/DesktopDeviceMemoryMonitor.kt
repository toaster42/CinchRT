package com.cinchrt.desktop.runtime

import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.sun.management.OperatingSystemMXBean as SunOperatingSystemMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryMXBean
import java.lang.management.OperatingSystemMXBean

/**
 * Desktop JVM [DeviceMemoryMonitor] backed by [ManagementFactory.getOperatingSystemMXBean],
 * [Runtime], and [MemoryMXBean] non-heap memory metrics.
 */
class DesktopDeviceMemoryMonitor(
    private val runtime: Runtime = Runtime.getRuntime(),
    private val osBean: OperatingSystemMXBean = ManagementFactory.getOperatingSystemMXBean(),
    private val memoryMXBean: MemoryMXBean = ManagementFactory.getMemoryMXBean(),
) : DeviceMemoryMonitor {

    override fun deviceTotalRamMb(): Long {
        val totalBytes = readTotalMemoryBytes().coerceAtLeast(0L)
        if (totalBytes > 0L) {
            return totalBytes / BYTES_PER_MB
        }
        return (runtime.maxMemory().takeIf { it != Long.MAX_VALUE } ?: 0L).coerceAtLeast(0L) / BYTES_PER_MB
    }

    override fun deviceAvailableRamMb(): Long {
        val freeBytes = readFreeMemoryBytes().coerceAtLeast(0L)
        if (freeBytes > 0L) {
            return freeBytes / BYTES_PER_MB
        }
        return runtime.freeMemory().coerceAtLeast(0L) / BYTES_PER_MB
    }

    override fun currentProcessMemoryMb(): Long {
        val heapUsedBytes = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val nonHeapUsedBytes = runCatching { memoryMXBean.nonHeapMemoryUsage.used.coerceAtLeast(0L) }
            .getOrDefault(0L)
        return (heapUsedBytes + nonHeapUsedBytes) / BYTES_PER_MB
    }

    private fun readTotalMemoryBytes(): Long {
        (osBean as? SunOperatingSystemMXBean)?.let { sunBean ->
            val value = runCatching { sunBean.totalMemorySize }.getOrDefault(-1L)
            if (value > 0L) return value
        }
        return invokeLongGetter(osBean, "getTotalMemorySize")
            ?: invokeLongGetter(osBean, "getTotalPhysicalMemorySize")
            ?: 0L
    }

    private fun readFreeMemoryBytes(): Long {
        (osBean as? SunOperatingSystemMXBean)?.let { sunBean ->
            val value = runCatching { sunBean.freeMemorySize }.getOrDefault(-1L)
            if (value >= 0L) return value
        }
        return invokeLongGetter(osBean, "getFreeMemorySize")
            ?: invokeLongGetter(osBean, "getFreePhysicalMemorySize")
            ?: 0L
    }

    private fun invokeLongGetter(target: Any, methodName: String): Long? =
        runCatching {
            val method = target.javaClass.getMethod(methodName)
            (method.invoke(target) as? Number)?.toLong()
        }.getOrNull()

    private companion object {
        const val BYTES_PER_MB = 1024L * 1024L
    }
}
