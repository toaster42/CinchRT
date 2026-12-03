package com.cinchrt.app

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkSecurityConfigTest {

    @Test
    fun `network security config permits cleartext only for exact loopback hosts including ipv6 loopback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val xmlConfigSourceClass = Class.forName("android.security.net.config.XmlConfigSource")
        val configSourceInterface = Class.forName("android.security.net.config.ConfigSource")
        val applicationConfigClass = Class.forName("android.security.net.config.ApplicationConfig")

        val xmlConfigSource = xmlConfigSourceClass
            .getConstructor(Context::class.java, Int::class.javaPrimitiveType, ApplicationInfo::class.java)
            .newInstance(context, R.xml.network_security_config, context.applicationInfo)
        val appConfig = applicationConfigClass
            .getConstructor(configSourceInterface)
            .newInstance(xmlConfigSource)

        val isCleartextDefault = applicationConfigClass.getMethod("isCleartextTrafficPermitted")
        val isCleartextForHost = applicationConfigClass.getMethod("isCleartextTrafficPermitted", String::class.java)

        assertFalse(
            "Base config must disallow cleartext traffic by default",
            isCleartextDefault.invoke(appConfig) as Boolean,
        )

        val allowedHosts = listOf(
            "http://localhost:8080/mcp".toHttpUrl().host,
            "http://127.0.0.1:8080/mcp".toHttpUrl().host,
            "http://[::1]:8080/mcp".toHttpUrl().host,
        )
        for (host in allowedHosts) {
            assertTrue(
                "Expected cleartext traffic to be permitted for loopback host '$host'",
                isCleartextForHost.invoke(appConfig, host) as Boolean,
            )
        }

        val disallowedHosts = listOf(
            "example.com",
            "sub.localhost",
            "10.0.0.1",
            "169.254.169.254",
            "fe80::1",
        )
        for (host in disallowedHosts) {
            assertFalse(
                "Expected cleartext traffic to be denied for non-loopback host '$host'",
                isCleartextForHost.invoke(appConfig, host) as Boolean,
            )
        }
    }
}
