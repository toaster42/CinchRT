package com.cinchrt.app.web

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.cinchrt.shared.web.NetworkConnectivityProvider

/**
 * Android [NetworkConnectivityProvider] backed by [ConnectivityManager].
 *
 * Returns `true` only when an active network exists and carries both
 * [NetworkCapabilities.NET_CAPABILITY_INTERNET] and
 * [NetworkCapabilities.NET_CAPABILITY_VALIDATED].
 */
class AndroidConnectivityProvider(
    context: Context,
) : NetworkConnectivityProvider {

    private val appContext = context.applicationContext ?: context

    override fun isOnline(): Boolean {
        return try {
            val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return false
            val activeNetwork = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }
}
