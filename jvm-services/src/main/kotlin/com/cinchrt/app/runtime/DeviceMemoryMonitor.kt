package com.cinchrt.app.runtime

/**
 * Provides device-level RAM capacity and current process memory consumption in megabytes (MiB).
 */
interface DeviceMemoryMonitor {
    fun deviceTotalRamMb(): Long
    fun deviceAvailableRamMb(): Long
    fun currentProcessMemoryMb(): Long
}
