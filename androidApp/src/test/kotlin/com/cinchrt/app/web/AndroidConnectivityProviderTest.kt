package com.cinchrt.app.web

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidConnectivityProviderTest {

    private lateinit var context: Context
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var provider: AndroidConnectivityProvider

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        provider = AndroidConnectivityProvider(context)
    }

    @Test
    fun `isOnline returns false when there is no active network`() {
        val shadowCm = shadowOf(connectivityManager)
        shadowCm.clearAllNetworks()
        assertNull(connectivityManager.activeNetwork)

        assertFalse(provider.isOnline())
    }

    @Test
    fun `isOnline returns false when active network lacks capabilities`() {
        val network = ensureActiveNetwork()
        shadowOf(connectivityManager).setNetworkCapabilities(network, null)

        assertFalse(provider.isOnline())
    }

    @Test
    fun `isOnline returns false when NET_CAPABILITY_VALIDATED is missing`() {
        val network = ensureActiveNetwork()
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivityManager).setNetworkCapabilities(network, capabilities)

        assertFalse(provider.isOnline())
    }

    @Test
    fun `isOnline returns false when NET_CAPABILITY_INTERNET is missing`() {
        val network = ensureActiveNetwork()
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(connectivityManager).setNetworkCapabilities(network, capabilities)

        assertFalse(provider.isOnline())
    }

    @Test
    fun `isOnline returns true when both INTERNET and VALIDATED capabilities are present`() {
        val network = ensureActiveNetwork()
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(connectivityManager).setNetworkCapabilities(network, capabilities)

        assertTrue(provider.isOnline())
    }

    @Test
    fun `isOnline safely returns false when connectivity service throws or is missing`() {
        val throwingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? {
                if (name == Context.CONNECTIVITY_SERVICE) {
                    throw SecurityException("Permission denied")
                }
                return super.getSystemService(name)
            }
        }
        val missingServiceContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? {
                if (name == Context.CONNECTIVITY_SERVICE) return null
                return super.getSystemService(name)
            }
        }

        assertFalse(AndroidConnectivityProvider(throwingContext).isOnline())
        assertFalse(AndroidConnectivityProvider(missingServiceContext).isOnline())
    }

    @Suppress("DEPRECATION")
    private fun ensureActiveNetwork(): Network {
        connectivityManager.activeNetwork?.let { return it }
        val network = ShadowNetwork.newInstance(101)
        val networkInfo = ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI,
            0,
            true,
            NetworkInfo.State.CONNECTED,
        )
        shadowOf(connectivityManager).addNetwork(network, networkInfo)
        return connectivityManager.activeNetwork ?: network
    }
}
