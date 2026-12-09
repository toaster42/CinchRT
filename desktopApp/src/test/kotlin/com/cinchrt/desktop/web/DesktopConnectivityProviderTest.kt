package com.cinchrt.desktop.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopConnectivityProviderTest {

    @Test
    fun `delegates probe and fails closed to false if probe throws`() {
        assertTrue(DesktopConnectivityProvider(probeOnline = { true }).isOnline())
        assertFalse(DesktopConnectivityProvider(probeOnline = { false }).isOnline())
        assertFalse(
            DesktopConnectivityProvider(
                probeOnline = { throw IllegalStateException("NIC enumeration failed") },
            ).isOnline(),
        )
    }
}
