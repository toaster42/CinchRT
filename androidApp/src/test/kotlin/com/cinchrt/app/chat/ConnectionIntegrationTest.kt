package com.cinchrt.app.chat

import com.cinchrt.app.chat.HttpChatClient
import com.cinchrt.shared.chat.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class ConnectionIntegrationTest {
    private val context get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    private val keys = object : com.cinchrt.app.models.AesGcmKeyProvider {
        var key: javax.crypto.SecretKey? = null
        override fun getOrCreateKey(alias: String) = key ?: javax.crypto.KeyGenerator.getInstance("AES")
            .generateKey().also { key = it }
        override fun getKeyOrNull(alias: String) = key
        override fun deleteKey(alias: String) { key = null }
    }
    private fun client() = HttpChatClient(AndroidConnectionStore(context, keys), AndroidLanTransport)

    @Test fun restartChangeCorruptionAndForget() {
        val first = client().save("https://example.org/a", "m", "sentinel")
        assertEquals(first, client().connection())
        assertFalse(client().save("https://example.org/b", "m", null).hasKey)
        assertTrue(client().save("https://example.org/b", "m", "replace").hasKey)
        assertFalse(client().save("https://example.org/b", "m", "").hasKey)
        keys.key = null
        assertTrue(runCatching { client().connection() }.isFailure)
        client().forget()
        assertNull(client().connection())
    }

    @Test fun privateInterfaceFixture() {
        val address = System.getenv("CINCHRT_TEST_LAN_IPV4")
        org.junit.Assume.assumeTrue(!address.isNullOrEmpty())
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName(address), 0)
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"))
            val client = client()
            val saved = client.save("http://$address:${server.port}/v1", "fixture", "")
            try {
                val events = runBlocking { client.stream(saved, listOf(ApiMessage(ChatRole.USER, "test"))).toList() }
                assertEquals(listOf(ApiEvent.Text("ok"), ApiEvent.Complete), events)
                assertEquals(1, server.requestCount)
            } finally {
                client.forget()
            }
        }
    }
}
