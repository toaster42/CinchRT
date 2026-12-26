package com.cinchrt.app.chat

import com.cinchrt.shared.chat.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

class HttpChatClientTest {
    private val store = object : ProtectedConnectionStore {
        var value: String? = null
        override fun read() = value
        override fun write(encoded: String?) { value = encoded }
    }
    private val client = HttpChatClient(store)
    private val messages = listOf(ApiMessage(ChatRole.USER, "hello"))
    private val text = """data: {"choices":[{"index":0,"delta":{"content":"hé"}}]}""" + "\r\n\r\n"
    private val done = "data: [DONE]\n\n"
    private fun response(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)

    @Test fun canonicalRootsAndKeyBinding() {
        for (host in listOf("10.0.0.0", "10.255.255.255", "172.16.0.0", "172.31.255.255",
            "192.168.0.0", "192.168.255.255", "localhost", "127.0.0.1", "[::1]")) {
            assertEquals("http://$host:8080/p/v1/", canonicalRoot("http://$host:8080/p/v1"))
        }
        for (host in listOf("9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0",
            "192.167.255.255", "192.169.0.0", "127.1", "10.01.0.1", "0x7f000001", "2130706433",
            "169.254.1.1", "lan", "localhost:0", "localhost:65536", "[::2]")) {
            assertThrows(IllegalArgumentException::class.java) { canonicalRoot("http://$host/") }
        }
        for (raw in listOf("@host", "user@host", "host?", "host#", "host\\path", "host\n", "host/chat/completions/")) {
            assertThrows(IllegalArgumentException::class.java) { canonicalRoot("https://$raw") }
        }
        for (key in listOf(" ", "a b", "x\n", "é")) {
            assertThrows(IllegalArgumentException::class.java) { client.save("https://host", "m", key) }
        }
        assertThrows(IllegalArgumentException::class.java) { client.save("https://host", "  ", "") }
        val first = client.save("https://host/a", "m", "secret")
        assertEquals(first, HttpChatClient(store).connection())
        assertTrue(client.save("https://host/a/", "m", null).hasKey)
        assertFalse(client.save("https://host/b", "m", null).hasKey)
        client.forget()
        assertNull(client.connection())
    }

    @Test fun postCaptureRedirectErrorsLimitsAndTimeout() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val root = "http://localhost:${server.port}/prefix/v1"
            val saved = client.save(root, "model", "sentinel")
            server.enqueue(response(": ping\r\r$text$done").throttleBody(1, 1, TimeUnit.MILLISECONDS))
            assertEquals(listOf(ApiEvent.Text("hé"), ApiEvent.Complete), client.stream(saved, messages).toList())
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/prefix/v1/chat/completions", recorded.path)
            assertEquals("Bearer sentinel", recorded.getHeader("Authorization"))
            assertEquals(Json.parseToJsonElement("""{"model":"model","stream":true,"messages":[{"role":"user","content":"hello"}]}"""),
                Json.parseToJsonElement(recorded.body.readUtf8()))
            val keyless = client.save(root, "model", "")
            assertEquals(ApiEvent.Failed(ApiFailure.SETTINGS), client.stream(saved, messages).single())
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "$root/trap"))
            assertEquals(ApiEvent.Failed(ApiFailure.PROTOCOL), client.stream(keyless, messages).single())
            assertNull(server.takeRequest().getHeader("Authorization"))
            assertEquals(2, server.requestCount)
            for ((code, failure) in mapOf(401 to ApiFailure.AUTH, 403 to ApiFailure.AUTH, 404 to ApiFailure.MISSING,
                429 to ApiFailure.RATE, 503 to ApiFailure.SERVER)) {
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "0").setBody("sentinel"))
                assertEquals(ApiEvent.Failed(failure), client.stream(keyless, messages).single())
            }
            assertEquals(7, server.requestCount)
            assertEquals(ApiEvent.Failed(ApiFailure.SIZE), client.stream(keyless,
                listOf(ApiMessage(ChatRole.USER, "x".repeat(1048576)))).single())
            server.enqueue(response(done).setHeadersDelay(400, TimeUnit.MILLISECONDS))
            assertEquals(ApiEvent.Failed(ApiFailure.TIMEOUT), HttpChatClient(store, idleMillis = 100).stream(keyless, messages).single())
        }
    }

    @Test fun strictStreamFraming() = runBlocking {
        val stop = """data: {"choices":[{"finish_reason":"stop"}]}""" + "\n\n"
        suspend fun parse(body: String) = readCompletion(ByteArrayInputStream(body.encodeToByteArray())) {}
        parse(text + stop)
        for (body in listOf(done, text, "data: bad\n\n", "data: {\"error\":\"sentinel\"}\n\n",
            text + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[]}}]}\n\n" + done)) {
            assertTrue(runCatching { parse(body) }.isFailure)
        }
        for (body in listOf("x".repeat(262145), (":" + "x".repeat(65535) + "\n\n").repeat(65),
            text + stop.replace("stop", "length"))) {
            assertEquals(ApiFailure.LIMIT, (runCatching { parse(body) }.exceptionOrNull() as Failed).reason)
        }
    }

    @Test fun untrustedTlsAndProxyIsolation() = runBlocking {
        val tls = com.cinchrt.app.web.TestTlsSupport.createLocalhostTls()
        val previous = java.net.ProxySelector.getDefault()
        val selections = mutableListOf<java.net.URI>()
        try {
            java.net.ProxySelector.setDefault(object : java.net.ProxySelector() {
                override fun select(uri: java.net.URI): List<java.net.Proxy> {
                    selections += uri
                    return listOf(java.net.Proxy.NO_PROXY)
                }
                override fun connectFailed(uri: java.net.URI, sa: java.net.SocketAddress, ioe: java.io.IOException) = Unit
            })
            MockWebServer().use { server ->
                server.useHttps(tls.sslContext.socketFactory, false)
                server.start()
                val fresh = HttpChatClient(store)
                val saved = fresh.save("https://localhost:${server.port}/v1", "fixture", "")
                assertEquals(ApiEvent.Failed(ApiFailure.TLS), fresh.stream(saved, messages).single())
                assertEquals(0, server.requestCount)
                assertTrue(selections.none { it.port == server.port })
            }
        } finally {
            java.net.ProxySelector.setDefault(previous)
        }
    }

    @Test fun stopDuringHeadersAndBody() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val saved = client.save("http://localhost:${server.port}", "m", "")
            for (slow in listOf(response(text).setHeadersDelay(2, TimeUnit.SECONDS),
                response(text + done).throttleBody(text.encodeToByteArray().size.toLong(), 300, TimeUnit.MILLISECONDS))) {
                server.enqueue(slow)
                val partial = CompletableDeferred<Unit>()
                val job = launch(Dispatchers.Default) { client.stream(saved, messages).collect { partial.complete(Unit) } }
                assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                if (server.requestCount == 2) withTimeout(2000) { partial.await() }
                withTimeout(1000) { job.cancelAndJoin() }
            }
        }
    }
}
