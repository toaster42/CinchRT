package com.cinchrt.desktop.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.MemoryMXBean
import java.lang.management.MemoryUsage
import java.lang.management.OperatingSystemMXBean
import java.lang.reflect.Proxy
import javax.management.ObjectName

class DesktopDeviceMemoryMonitorTest {

    @Test
    fun `reports positive host RAM and process memory from live JVM MXBeans`() {
        val monitor = DesktopDeviceMemoryMonitor()

        val totalMb = monitor.deviceTotalRamMb()
        val availMb = monitor.deviceAvailableRamMb()
        val processMb = monitor.currentProcessMemoryMb()

        assertTrue("Expected positive total RAM MB, got $totalMb", totalMb > 0L)
        assertTrue("Expected non-negative available RAM MB, got $availMb", availMb >= 0L)
        assertTrue("Expected non-negative process memory MB, got $processMb", processMb >= 0L)
    }

    @Test
    fun `reads reflection getters when OperatingSystemMXBean is not com sun management`() {
        val mib = 1024L * 1024L
        val osBeanProxy = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(FakePhysicalOsBean::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTotalMemorySize" -> 32_768L * mib
                "getFreeMemorySize" -> 12_288L * mib
                "getName" -> "TestOS"
                "getArch" -> "amd64"
                "getVersion" -> "1.0"
                "getAvailableProcessors" -> 8
                "getSystemLoadAverage" -> 0.5
                "getObjectName" -> ObjectName("java.lang:type=OperatingSystem")
                else -> null
            }
        } as OperatingSystemMXBean

        val fakeMemoryBean = object : MemoryMXBean {
            override fun getObjectName(): ObjectName = ObjectName("java.lang:type=Memory")
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getObjectPendingFinalizationCount(): Int = 0
            override fun getHeapMemoryUsage(): MemoryUsage = MemoryUsage(0, 64 * mib, 128 * mib, 512 * mib)
            override fun getNonHeapMemoryUsage(): MemoryUsage = MemoryUsage(0, 100 * mib, 128 * mib, 256 * mib)
            override fun isVerbose(): Boolean = false
            override fun setVerbose(value: Boolean) {}
            override fun gc() {}
        }

        val monitor = DesktopDeviceMemoryMonitor(
            runtime = Runtime.getRuntime(),
            osBean = osBeanProxy,
            memoryMXBean = fakeMemoryBean,
        )

        assertEquals(32_768L, monitor.deviceTotalRamMb())
        assertEquals(12_288L, monitor.deviceAvailableRamMb())
        assertTrue(monitor.currentProcessMemoryMb() >= 100L)
    }

    interface FakePhysicalOsBean : OperatingSystemMXBean {
        fun getTotalMemorySize(): Long
        fun getFreeMemorySize(): Long
    }
}
