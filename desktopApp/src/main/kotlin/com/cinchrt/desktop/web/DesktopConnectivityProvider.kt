package com.cinchrt.desktop.web

import com.cinchrt.shared.web.NetworkConnectivityProvider
import java.net.NetworkInterface

/**
 * Desktop [NetworkConnectivityProvider] inspecting active non-loopback network interfaces
 * via [NetworkInterface.getNetworkInterfaces].
 */
class DesktopConnectivityProvider(
    private val probeOnline: () -> Boolean = ::hasActiveNonLoopbackInterface,
) : NetworkConnectivityProvider {

    override fun isOnline(): Boolean =
        runCatching { probeOnline() }.getOrDefault(false)

    companion object {
        fun hasActiveNonLoopbackInterface(): Boolean {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val isActive = runCatching {
                    iface.isUp && !iface.isLoopback && iface.inetAddresses.hasMoreElements()
                }.getOrDefault(false)
                if (isActive) {
                    return true
                }
            }
            return false
        }
    }
}
