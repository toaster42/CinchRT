package com.cinchrt.app.web

import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OkHttpWebPageFetcherTest {

    private lateinit var server: MockWebServer
    private lateinit var tls: TestTlsSupport.TlsMaterial
    private lateinit var tlsClient: OkHttpClient

    @Before
    fun setUp() {
        tls = TestTlsSupport.createLocalhostTls()
        server = MockWebServer().apply {
            useHttps(tls.sslContext.socketFactory, false)
            start()
        }
        tlsClient = OkHttpClient.Builder()
            .sslSocketFactory(tls.sslContext.socketFactory, tls.trustManager)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun localhostUrl(path: String): String = "https://localhost:${server.port}$path"

    @Test
    fun `fetch retrieves HTTPS HTML strips scripts and enforces maxChars truncation`() = runTest {
        val longBody = "Kotlin documentation content. ".repeat(30)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(
                    """
                    <html>
                      <head>
                        <title>Kotlin Guide</title>
                        <style>.hidden { display: none; }</style>
                        <script>window.secret = "should_not_appear";</script>
                      </head>
                      <body>
                        <h1>Kotlin Guide</h1>
                        <p>$longBody</p>
                      </body>
                    </html>
                    """.trimIndent(),
                ),
        )

        val fetcher = OkHttpWebPageFetcher(
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )

        val url = localhostUrl("/guide")
        val result = fetcher.fetch(url, maxChars = 120).getOrThrow()

        assertEquals(url, result.url)
        assertEquals(url, result.finalUrl)
        assertEquals("Kotlin Guide", result.title)
        assertTrue(result.truncated)
        assertTrue(result.textContent.length <= 120)
        assertTrue(result.originalLength > 120)
        assertTrue(!result.textContent.contains("should_not_appear"))
        assertTrue(!result.textContent.contains("display: none"))
    }

    @Test
    fun `fetch rejects http credentialed loopback RFC1918 and link-local URLs before connecting`() = runTest {
        val fetcher = OkHttpWebPageFetcher(
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )

        val blockedUrls = listOf(
            "http://example.com/page",
            "ftp://example.com/file",
            "https://user:pass@example.com/secret",
            "https://127.0.0.1/admin",
            "https://127.0.0.1:${server.port}/admin",
            "https://10.0.0.1/internal",
            "https://172.16.0.5/internal",
            "https://192.168.1.1/router",
            "https://169.254.169.254/latest/meta-data/",
            "https://[::1]/",
            "https://[fc00::1]/",
            "https://localhost:${server.port + 1}/wrong-port",
        )

        for (blocked in blockedUrls) {
            val result = fetcher.fetch(blocked, maxChars = 1000)
            assertTrue("Expected failure for $blocked", result.isFailure)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fetch blocks DNS rebinding to private CGNAT link-local IPv6 ULA and IPv4-mapped addresses`() = runTest {
        val rebindingAddresses = listOf(
            byteArrayOf(10, 0, 0, 1),
            byteArrayOf(100, 64, 0, 1),
            byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
            byteArrayOf(
                0xFC.toByte(), 0x00, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 1,
            ),
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0xFF.toByte(), 0xFF.toByte(),
                10, 0, 0, 1,
            ),
        )

        for (rawIp in rebindingAddresses) {
            val evilDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, rawIp))
            }
            val fetcher = OkHttpWebPageFetcher(
                baseClient = tlsClient,
                dns = evilDns,
                testLoopbackServerPort = null,
            )

            val result = fetcher.fetch("https://example.com/docs", maxChars = 1000)
            assertTrue("Expected DNS rebinding block for ${rawIp.contentToString()}", result.isFailure)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fetch blocks 302 redirects to loopback and metadata SSRF targets`() = runTest {
        val fetcher = OkHttpWebPageFetcher(
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "http://127.0.0.1/"),
        )
        val loopbackRedirect = fetcher.fetch(localhostUrl("/hop1"), maxChars = 1000)
        assertTrue(loopbackRedirect.isFailure)

        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "https://169.254.169.254/latest/meta-data/"),
        )
        val metadataRedirect = fetcher.fetch(localhostUrl("/hop2"), maxChars = 1000)
        assertTrue(metadataRedirect.isFailure)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `fetch follows valid HTTPS redirect up to maxRedirects and rejects excessive redirect chains`() = runTest {
        val fetcher = OkHttpWebPageFetcher(
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
            maxRedirects = 3,
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "/final"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/html")
                .setBody("<html><title>Final</title><body><p>Arrived safely</p></body></html>"),
        )

        val startUrl = localhostUrl("/start")
        val expectedFinalUrl = localhostUrl("/final")
        val ok = fetcher.fetch(startUrl, maxChars = 1000).getOrThrow()
        assertEquals(startUrl, ok.url)
        assertEquals(expectedFinalUrl, ok.finalUrl)
        assertEquals("Final", ok.title)
        assertEquals("Arrived safely", ok.textContent)

        // 4 redirects exceeds maxRedirects = 3.
        repeat(4) { idx ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/loop-${idx + 1}"),
            )
        }
        val tooMany = fetcher.fetch(localhostUrl("/loop-0"), maxChars = 1000)
        assertTrue(tooMany.isFailure)
    }

    @Test
    fun `fetch rejects binary content types and caps raw downloaded bytes`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/pdf")
                .setBody("%PDF-1.7 binary"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/plain; charset=utf-8")
                .setBody("A".repeat(2048)),
        )

        val fetcher = OkHttpWebPageFetcher(
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
            maxRawBytes = 256,
        )

        val binary = fetcher.fetch(localhostUrl("/doc.pdf"), maxChars = 1000)
        assertTrue(binary.isFailure)

        val capped = fetcher.fetch(localhostUrl("/huge.txt"), maxChars = 1000).getOrThrow()
        assertEquals(256, capped.originalLength)
        assertEquals(256, capped.textContent.length)
    }
}
