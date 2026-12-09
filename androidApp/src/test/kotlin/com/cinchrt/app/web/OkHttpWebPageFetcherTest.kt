package com.cinchrt.app.web

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Address
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Route
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.UnknownHostException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OkHttpWebPageFetcherTest {

    private lateinit var server: MockWebServer
    private lateinit var tls: LocalhostTls.TlsMaterial
    private lateinit var tlsClient: OkHttpClient

    private val hopDnsPinStateClass: Class<*> by lazy {
        Class.forName("com.cinchrt.app.web.OkHttpWebPageFetcher\$HopDnsPinState")
    }

    private val pinningEventListenerFactoryClass: Class<*> by lazy {
        Class.forName("com.cinchrt.app.web.OkHttpWebPageFetcher\$PinningEventListenerFactory")
    }

    @Before
    fun setUp() {
        tls = LocalhostTls.createLocalhostTls()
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

    /**
     * Bridges `:shared-jvm`'s package-internal test constructor from `:androidApp` unit tests
     * so full SSRF, DNS-pinning, and redirect regression tests remain active on Android too.
     */
    private fun createFetcher(
        baseClient: OkHttpClient = tlsClient,
        dns: Dns = Dns.SYSTEM,
        testLoopbackServerPort: Int? = null,
        maxRedirects: Int = OkHttpWebPageFetcher.DEFAULT_MAX_REDIRECTS,
        maxRawBytes: Int = DEFAULT_WEB_MAX_RAW_BYTES,
    ): OkHttpWebPageFetcher {
        val ctor = OkHttpWebPageFetcher::class.java.getDeclaredConstructor(
            OkHttpClient::class.java,
            Dns::class.java,
            Integer::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        ctor.isAccessible = true
        return ctor.newInstance(
            baseClient,
            dns,
            testLoopbackServerPort?.let { Integer.valueOf(it) },
            maxRedirects,
            maxRawBytes,
        )
    }

    private fun hopDnsPinStateForHost(
        host: String,
        allowTestLoopbackHost: Boolean,
    ): Result<Any> {
        val companion = hopDnsPinStateClass.getField("Companion").get(null)
        val method = companion.javaClass.methods.first {
            it.name == "forHost" || it.name.startsWith("forHost-")
        }
        val raw = method.invoke(companion, host, allowTestLoopbackHost)
        return if (raw != null && hopDnsPinStateClass.isInstance(raw)) {
            Result.success(raw)
        } else {
            val ex = if (raw != null && raw.javaClass.name == "kotlin.Result\$Failure") {
                raw.javaClass.getField("exception").get(raw) as? Throwable
            } else {
                null
            } ?: IllegalStateException("HopDnsPinState.forHost failed")
            Result.failure(ex)
        }
    }

    private fun createPinningEventListenerFactory(
        delegateFactory: EventListener.Factory,
        allowTestLoopbackHost: Boolean,
    ): EventListener.Factory {
        val ctor = pinningEventListenerFactoryClass.getDeclaredConstructor(
            EventListener.Factory::class.java,
            Boolean::class.javaPrimitiveType,
        )
        ctor.isAccessible = true
        return ctor.newInstance(delegateFactory, allowTestLoopbackHost) as EventListener.Factory
    }

    @Suppress("UNCHECKED_CAST")
    private fun Request.Builder.tagPinState(pinState: Any): Request.Builder =
        tag(hopDnsPinStateClass as Class<Any>, pinState)

    @Test
    fun `public constructors enforce SSRF blocking for localhost and private targets`() = runTest {
        val defaultFetcher = OkHttpWebPageFetcher()
        val clientFetcher = OkHttpWebPageFetcher(tlsClient)
        val blockedTargets = listOf(
            localhostUrl("/public-ctor"),
            "https://127.0.0.1:${server.port}/public-ctor",
            "http://example.com/public-ctor",
            "https://169.254.169.254/latest/meta-data/",
        )
        for (fetcher in listOf(defaultFetcher, clientFetcher)) {
            for (url in blockedTargets) {
                assertTrue("Expected failure for $url", fetcher.fetch(url, maxChars = 1000).isFailure)
            }
        }
        assertEquals(0, server.requestCount)
    }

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

        val fetcher = createFetcher(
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
        val fetcher = createFetcher(
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )

        val blockedUrls = listOf(
            "http://example.com/page",
            "ftp://example.com/file",
            "https://user:pass@example.com/secret",
            "https://@example.com/secret",
            "https://:@example.com/secret",
            "https://user:pass@localhost:${server.port}/admin",
            "https://@localhost:${server.port}/admin",
            "https://:@localhost:${server.port}/admin",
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
            val fetcher = createFetcher(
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
        val fetcher = createFetcher(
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
        val fetcher = createFetcher(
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

        val fetcher = createFetcher(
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

    @Test
    fun `fetch rejects special-purpose and transition IPv4 and IPv6 literal URLs before connecting`() = runTest {
        val connectAttempts = AtomicInteger(0)
        val instrumentedClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectAttempts.incrementAndGet()
                    }
                },
            )
            .build()

        val fetcher = createFetcher(
            baseClient = instrumentedClient,
            testLoopbackServerPort = server.port,
        )

        val blockedLiteralUrls = listOf(
            "https://192.88.99.1/relay",
            "https://[2001:db8::1]/docs",
            "https://[2001::1]/teredo",
            "https://[2001:2::1]/bench",
            "https://[2001:3::1]/amt",
            "https://[2001:4:112::1]/as112",
            "https://[2001:10::1]/orchid",
            "https://[2001:20::1]/orchid2",
            "https://[2002::1]/6to4",
            "https://[3fff::1]/docs",
            "https://[5f00::1]/srv6",
            "https://[64:ff9b::8.8.8.8]/nat64",
            "https://[64:ff9b:1::1]/nat64-local",
            "https://[100::1]/discard",
            "https://[fec0::1]/sitelocal",
            "https://[::ffff:8.8.8.8]/v4mapped",
        )

        for (blocked in blockedLiteralUrls) {
            val result = fetcher.fetch(blocked, maxChars = 1000)
            assertTrue("Expected literal URL rejection for $blocked", result.isFailure)
        }
        assertTrue(
            hopDnsPinStateForHost("::ffff:8.8.8.8", allowTestLoopbackHost = false).isFailure,
        )
        assertEquals(0, connectAttempts.get())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fetch blocks DNS-resolved special-purpose and transition IPv4 and IPv6 addresses before socket connect`() = runTest {
        val connectAttempts = AtomicInteger(0)
        val instrumentedClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectAttempts.incrementAndGet()
                    }
                },
            )
            .build()

        val specialPurposeRawIps: List<Pair<String, ByteArray>> = listOf(
            "192.88.99.1" to byteArrayOf(192.toByte(), 88, 99, 1),
            "2001:db8::1" to ipv6(0x2001, 0x0DB8, 0, 0, 0, 0, 0, 1),
            "2001::1" to ipv6(0x2001, 0x0000, 0, 0, 0, 0, 0, 1),
            "2001:2::1" to ipv6(0x2001, 0x0002, 0x0000, 0, 0, 0, 0, 1),
            "2001:3::1" to ipv6(0x2001, 0x0003, 0, 0, 0, 0, 0, 1),
            "2001:4:112::1" to ipv6(0x2001, 0x0004, 0x0112, 0, 0, 0, 0, 1),
            "2001:10::1" to ipv6(0x2001, 0x0010, 0, 0, 0, 0, 0, 1),
            "2001:20::1" to ipv6(0x2001, 0x0020, 0, 0, 0, 0, 0, 1),
            "2002::1" to ipv6(0x2002, 0, 0, 0, 0, 0, 0, 1),
            "3fff::1" to ipv6(0x3FFF, 0x0000, 0, 0, 0, 0, 0, 1),
            "5f00::1" to ipv6(0x5F00, 0, 0, 0, 0, 0, 0, 1),
            "64:ff9b::8.8.8.8" to ipv6(0x0064, 0xFF9B, 0, 0, 0, 0, 0x0808, 0x0808),
            "64:ff9b:1::1" to ipv6(0x0064, 0xFF9B, 0x0001, 0, 0, 0, 0, 1),
            "100::1" to ipv6(0x0100, 0, 0, 0, 0, 0, 0, 1),
            "fec0::1" to ipv6(0xFEC0, 0, 0, 0, 0, 0, 0, 1),
            "::ffff:192.88.99.1" to byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0xFF.toByte(), 0xFF.toByte(),
                192.toByte(), 88, 99, 1,
            ),
        )

        for ((label, rawIp) in specialPurposeRawIps) {
            val evilDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, rawIp))
            }
            val fetcher = createFetcher(
                baseClient = instrumentedClient,
                dns = evilDns,
                testLoopbackServerPort = null,
            )

            val result = fetcher.fetch("https://example.com/page", maxChars = 1000)
            assertTrue("Expected DNS block for $label", result.isFailure)
        }
        assertEquals(0, connectAttempts.get())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fetch rejects mixed DNS answers containing any non-public or non-loopback address`() = runTest {
        val connectAttempts = AtomicInteger(0)
        val instrumentedClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectAttempts.incrementAndGet()
                    }
                },
            )
            .build()

        // 1. Public IPv4 + loopback IPv4 on non-test fetcher
        val mixedPublicAndLoopback = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8)),
                InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)),
            )
        }
        val prodFetcher1 = createFetcher(
            baseClient = instrumentedClient,
            dns = mixedPublicAndLoopback,
            testLoopbackServerPort = null,
        )
        assertTrue(prodFetcher1.fetch("https://example.com/mixed1", maxChars = 1000).isFailure)

        // 2. Public IPv6 + documentation IPv6 (2001:db8::1)
        val mixedPublicAndDocIpv6 = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByAddress(hostname, ipv6(0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111)),
                InetAddress.getByAddress(hostname, ipv6(0x2001, 0x0DB8, 0, 0, 0, 0, 0, 1)),
            )
        }
        val prodFetcher2 = createFetcher(
            baseClient = instrumentedClient,
            dns = mixedPublicAndDocIpv6,
            testLoopbackServerPort = null,
        )
        assertTrue(prodFetcher2.fetch("https://example.com/mixed2", maxChars = 1000).isFailure)

        // 3. Test loopback host (localhost) returning [127.0.0.1, 10.0.0.1]
        val mixedLoopbackAndPrivate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)),
                InetAddress.getByAddress(hostname, byteArrayOf(10, 0, 0, 1)),
            )
        }
        val testFetcher = createFetcher(
            baseClient = instrumentedClient,
            dns = mixedLoopbackAndPrivate,
            testLoopbackServerPort = server.port,
        )
        assertTrue(testFetcher.fetch(localhostUrl("/mixed3"), maxChars = 1000).isFailure)

        // 4. Empty DNS answer
        val emptyDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = emptyList()
        }
        val emptyFetcher = createFetcher(
            baseClient = instrumentedClient,
            dns = emptyDns,
            testLoopbackServerPort = server.port,
        )
        assertTrue(emptyFetcher.fetch(localhostUrl("/empty"), maxChars = 1000).isFailure)

        assertEquals(0, connectAttempts.get())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `sequential fetch does not reuse pooled socket when DNS rebinds to private or documentation IP`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/plain")
                .setBody("first response"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/plain")
                .setBody("should never be reached"),
        )

        val connectedIps = CopyOnWriteArrayList<ByteArray>()
        val dnsEndIps = CopyOnWriteArrayList<ByteArray>()
        val callEnds = AtomicInteger(0)

        val instrumentedClient = tlsClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .eventListener(
                object : EventListener() {
                    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                        inetAddressList.forEach { dnsEndIps.add(it.address) }
                    }

                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectedIps.add(inetSocketAddress.address.address)
                    }

                    override fun callEnd(call: Call) {
                        callEnds.incrementAndGet()
                    }
                },
            )
            .build()

        val loopbackBytes = byteArrayOf(127, 0, 0, 1)
        val rebindTarget = AtomicReference(loopbackBytes)
        val dynamicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, rebindTarget.get()))
        }

        val fetcher = createFetcher(
            baseClient = instrumentedClient,
            dns = dynamicDns,
            testLoopbackServerPort = server.port,
        )

        // Fetch 1 succeeds against 127.0.0.1 and EventListener proves connected IP matches validated DNS answer.
        val first = fetcher.fetch(localhostUrl("/one"), maxChars = 1000).getOrThrow()
        assertEquals("first response", first.textContent)
        assertEquals(1, server.requestCount)
        val recordedFirstRequest = server.takeRequest()
        assertEquals("close", recordedFirstRequest.getHeader("Connection"))
        assertEquals(1, connectedIps.size)
        assertTrue(connectedIps[0].contentEquals(loopbackBytes))
        assertEquals(1, dnsEndIps.size)
        assertTrue(dnsEndIps[0].contentEquals(loopbackBytes))
        assertEquals(1, callEnds.get())

        // Flip DNS to 10.0.0.1 -> Fetch 2 must NOT reuse Fetch 1's connection.
        rebindTarget.set(byteArrayOf(10, 0, 0, 1))
        val second = fetcher.fetch(localhostUrl("/two"), maxChars = 1000)
        assertTrue(second.isFailure)
        assertEquals(1, server.requestCount)
        assertEquals(1, connectedIps.size)

        // Flip DNS to 2001:db8::1 -> Fetch 3 must also fail without touching server.
        rebindTarget.set(ipv6(0x2001, 0x0DB8, 0, 0, 0, 0, 0, 1))
        val third = fetcher.fetch(localhostUrl("/three"), maxChars = 1000)
        assertTrue(third.isFailure)
        assertEquals(1, server.requestCount)
        assertEquals(1, connectedIps.size)
    }

    @Test
    fun `redirect hops re-resolve DNS open fresh sockets and block mid-redirect DNS rebinding`() = runTest {
        // Case A: Benign 2-hop redirect opens two separate sockets, each matching validated 127.0.0.1.
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "/final"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/plain")
                .setBody("arrived"),
        )

        val benignConnectIps = CopyOnWriteArrayList<ByteArray>()
        val benignClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        benignConnectIps.add(inetSocketAddress.address.address)
                    }
                },
            )
            .build()

        val loopbackBytes = byteArrayOf(127, 0, 0, 1)
        val benignDnsLookups = AtomicInteger(0)
        val benignDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                benignDnsLookups.incrementAndGet()
                return listOf(InetAddress.getByAddress(hostname, loopbackBytes))
            }
        }

        val benignFetcher = createFetcher(
            baseClient = benignClient,
            dns = benignDns,
            testLoopbackServerPort = server.port,
        )
        val ok = benignFetcher.fetch(localhostUrl("/start"), maxChars = 1000).getOrThrow()
        assertEquals("arrived", ok.textContent)
        assertEquals(2, benignDnsLookups.get())
        assertEquals(2, benignConnectIps.size)
        assertTrue(benignConnectIps.all { it.contentEquals(loopbackBytes) })
        assertEquals(2, server.requestCount)

        // Case B: Hop 1 succeeds (302 Location: /next); DNS flips to 169.254.169.254 before Hop 2.
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "/next"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/plain")
                .setBody("must not reach hop 2"),
        )

        val rebindConnectIps = CopyOnWriteArrayList<ByteArray>()
        val rebindClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        rebindConnectIps.add(inetSocketAddress.address.address)
                    }
                },
            )
            .build()

        val rebindLookupCount = AtomicInteger(0)
        val rebindingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val count = rebindLookupCount.incrementAndGet()
                val ipBytes = if (count == 1) {
                    loopbackBytes
                } else {
                    byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())
                }
                return listOf(InetAddress.getByAddress(hostname, ipBytes))
            }
        }

        val rebindFetcher = createFetcher(
            baseClient = rebindClient,
            dns = rebindingDns,
            testLoopbackServerPort = server.port,
        )
        val rebound = rebindFetcher.fetch(localhostUrl("/hop1"), maxChars = 1000)
        assertTrue(rebound.isFailure)
        assertEquals(2, rebindLookupCount.get())
        assertEquals(1, rebindConnectIps.size)
        assertTrue(rebindConnectIps[0].contentEquals(loopbackBytes))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `fetch blocks 302 redirects to disallowed schemes transition IPv6 IPv4-mapped and credentialed URLs`() = runTest {
        val connectedIps = CopyOnWriteArrayList<ByteArray>()
        val instrumentedClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectedIps.add(inetSocketAddress.address.address)
                    }
                },
            )
            .build()

        val loopbackBytes = byteArrayOf(127, 0, 0, 1)
        val loopbackDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, loopbackBytes))
        }

        val fetcher = createFetcher(
            baseClient = instrumentedClient,
            dns = loopbackDns,
            testLoopbackServerPort = server.port,
        )

        val disallowedTargets = listOf(
            "http://example.com/downgrade",
            "file:///etc/passwd",
            "https://[::ffff:8.8.8.8]/",
            "https://[2001:db8::1]/",
            "https://192.88.99.1/",
            "https://user:pass@example.com/secret",
            "https://@localhost:${server.port}/secret",
        )

        disallowedTargets.forEachIndexed { idx, target ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", target),
            )
            val result = fetcher.fetch(localhostUrl("/redir-$idx"), maxChars = 1000)
            assertTrue("Expected redirect failure for $target", result.isFailure)
        }

        assertEquals(disallowedTargets.size, server.requestCount)
        assertEquals(disallowedTargets.size, connectedIps.size)
        assertTrue(connectedIps.all { it.contentEquals(loopbackBytes) })
    }

    @Test
    fun `fetch blocks raw authority and backslash confusion redirects before DNS lookup and preserves relative at paths`() = runTest {
        val connectedIps = CopyOnWriteArrayList<ByteArray>()
        val instrumentedClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectedIps.add(inetSocketAddress.address.address)
                    }
                },
            )
            .build()

        val loopbackBytes = byteArrayOf(127, 0, 0, 1)
        val dnsLookups = CopyOnWriteArrayList<String>()
        val trackingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                dnsLookups.add(hostname)
                if (!hostname.equals("localhost", ignoreCase = true)) {
                    throw UnknownHostException("Unexpected Hop-2 DNS lookup for $hostname")
                }
                return listOf(InetAddress.getByAddress(hostname, loopbackBytes))
            }
        }

        val fetcher = createFetcher(
            baseClient = instrumentedClient,
            dns = trackingDns,
            testLoopbackServerPort = server.port,
        )

        val blockedLocations = listOf(
            "https://@example.com/secret",
            "https://:@example.com/secret",
            "//@example.com/secret",
            "https://example.com\\@127.0.0.1/",
            "//example.com\\@127.0.0.1/",
            "https://@localhost:${server.port}/secret",
            "//@localhost:${server.port}/secret",
            "https://localhost:${server.port}\\@127.0.0.1/",
            "//localhost:${server.port}\\@127.0.0.1/",
            "/\\example.com/secret",
            "\\example.com/secret",
            "\\/example.com/secret",
            "\\\\example.com/secret",
            "https:\\\\example.com/secret",
            "https:/\\example.com/secret",
            "https:example.com/secret",
            "//example .com/secret",
        )

        blockedLocations.forEachIndexed { idx, location ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", location),
            )
            val result = fetcher.fetch(localhostUrl("/raw-redir-$idx"), maxChars = 1000)
            assertTrue("Expected redirect failure for $location", result.isFailure)
            assertTrue(
                "Expected IllegalArgumentException before DNS/connect for $location, got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is IllegalArgumentException,
            )
        }

        assertEquals(blockedLocations.size, server.requestCount)
        assertEquals(blockedLocations.size, connectedIps.size)
        assertEquals(List(blockedLocations.size) { "localhost" }, dnsLookups.toList())

        val validCases = listOf(
            Triple("/start-1", "/users/@alice", "/users/@alice"),
            Triple("/start-2", "/search?email=a@b.com#profile", "/search?email=a@b.com#profile"),
            Triple("/dir/start-3", "users/@bob", "/dir/users/@bob"),
            Triple("/start-4", "//localhost:${server.port}/scheme-rel/@carol", "/scheme-rel/@carol"),
            Triple("/start-5", "https://localhost:${server.port}/abs/@dave?email=d@e.com", "/abs/@dave?email=d@e.com"),
        )

        for ((startPath, location, expectedFinalPath) in validCases) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", location),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "text/plain")
                    .setBody("ok-$expectedFinalPath"),
            )
            val ok = fetcher.fetch(localhostUrl(startPath), maxChars = 1000).getOrThrow()
            assertEquals(localhostUrl(expectedFinalPath), ok.finalUrl)
            assertEquals("ok-$expectedFinalPath", ok.textContent)
        }
    }

    @Test
    fun `PinningEventListenerFactory blocks unpinned mismatched-IP and non-direct proxy socket connects`() {
        val delegateConnectCalls = AtomicInteger(0)
        val factory = createPinningEventListenerFactory(
            delegateFactory = object : EventListener.Factory {
                override fun create(call: Call): EventListener = object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        delegateConnectCalls.incrementAndGet()
                    }
                }
            },
            allowTestLoopbackHost = false,
        )

        val publicIp = InetAddress.getByAddress("example.com", byteArrayOf(8, 8, 8, 8))
        val otherPublicIp = InetAddress.getByAddress("example.com", byteArrayOf(1, 1, 1, 1))
        val privateIp = InetAddress.getByAddress("example.com", byteArrayOf(10, 0, 0, 1))

        val pinState = hopDnsPinStateForHost("example.com", allowTestLoopbackHost = false)
            .getOrThrow()
        val request = Request.Builder()
            .url("https://example.com/test")
            .tagPinState(pinState)
            .build()
        val call = tlsClient.newCall(request)
        val listener = factory.create(call)

        // 1. Before dnsEnd records validated addresses, connectStart must reject even a public IP.
        var rejectedUnpinned = false
        try {
            listener.connectStart(call, InetSocketAddress(publicIp, 443), Proxy.NO_PROXY)
        } catch (_: IOException) {
            rejectedUnpinned = true
        }
        assertTrue(rejectedUnpinned)

        // 2. Record 8.8.8.8 via dnsEnd; mismatched 1.1.1.1 or private 10.0.0.1 must still be rejected.
        listener.dnsEnd(call, "example.com", listOf(publicIp))

        var rejectedMismatched = false
        try {
            listener.connectStart(call, InetSocketAddress(otherPublicIp, 443), Proxy.NO_PROXY)
        } catch (_: IOException) {
            rejectedMismatched = true
        }
        assertTrue(rejectedMismatched)

        var rejectedPrivate = false
        try {
            listener.connectStart(call, InetSocketAddress(privateIp, 443), Proxy.NO_PROXY)
        } catch (_: IOException) {
            rejectedPrivate = true
        }
        assertTrue(rejectedPrivate)

        var rejectedProxy = false
        try {
            listener.connectStart(
                call,
                InetSocketAddress(publicIp, 443),
                Proxy(Proxy.Type.HTTP, InetSocketAddress(publicIp, 8080)),
            )
        } catch (_: IOException) {
            rejectedProxy = true
        }
        assertTrue(rejectedProxy)
        assertEquals(0, delegateConnectCalls.get())

        // 3. Matching pinned public IP over Proxy.NO_PROXY succeeds and delegates.
        listener.connectStart(call, InetSocketAddress(publicIp, 443), Proxy.NO_PROXY)
        assertEquals(1, delegateConnectCalls.get())
    }

    @Test
    fun `PinningEventListenerFactory rejects unpinned mismatched-IP and non-direct connectionAcquired and cancels call`() {
        val delegateAcquiredCalls = AtomicInteger(0)
        val factory = createPinningEventListenerFactory(
            delegateFactory = object : EventListener.Factory {
                override fun create(call: Call): EventListener = object : EventListener() {
                    override fun connectionAcquired(call: Call, connection: Connection) {
                        delegateAcquiredCalls.incrementAndGet()
                    }
                }
            },
            allowTestLoopbackHost = false,
        )

        val publicIp = InetAddress.getByAddress("example.com", byteArrayOf(8, 8, 8, 8))
        val otherPublicIp = InetAddress.getByAddress("example.com", byteArrayOf(1, 1, 1, 1))
        val privateIp = InetAddress.getByAddress("example.com", byteArrayOf(10, 0, 0, 1))

        fun fakeConnection(ip: InetAddress, proxy: Proxy): Connection {
            val address = Address(
                uriHost = "example.com",
                uriPort = 443,
                dns = Dns.SYSTEM,
                socketFactory = SocketFactory.getDefault(),
                sslSocketFactory = null,
                hostnameVerifier = null,
                certificatePinner = null,
                proxyAuthenticator = Authenticator.NONE,
                proxy = null,
                protocols = listOf(Protocol.HTTP_1_1),
                connectionSpecs = listOf(ConnectionSpec.MODERN_TLS),
                proxySelector = ProxySelector.getDefault(),
            )
            val route = Route(address, proxy, InetSocketAddress(ip, 443))
            return object : Connection {
                override fun route(): Route = route
                override fun socket(): Socket = Socket()
                override fun handshake() = null
                override fun protocol(): Protocol = Protocol.HTTP_1_1
            }
        }

        // 1. Unpinned connectionAcquired must cancel call and reject before delegating.
        val unpinnedPinState = hopDnsPinStateForHost("example.com", allowTestLoopbackHost = false)
            .getOrThrow()
        val unpinnedCall = tlsClient.newCall(
            Request.Builder()
                .url("https://example.com/unpinned")
                .tagPinState(unpinnedPinState)
                .build(),
        )
        val unpinnedListener = factory.create(unpinnedCall)
        var rejectedUnpinned = false
        try {
            unpinnedListener.connectionAcquired(unpinnedCall, fakeConnection(publicIp, Proxy.NO_PROXY))
        } catch (_: IOException) {
            rejectedUnpinned = true
        }
        assertTrue(rejectedUnpinned)
        assertTrue(unpinnedCall.isCanceled())

        // 2. Pinned to 8.8.8.8: mismatched 1.1.1.1, private 10.0.0.1, or non-DIRECT proxy must cancel and reject.
        val cases = listOf(
            otherPublicIp to Proxy.NO_PROXY,
            privateIp to Proxy.NO_PROXY,
            publicIp to Proxy(Proxy.Type.HTTP, InetSocketAddress(publicIp, 8080)),
        )
        for ((ip, proxy) in cases) {
            val pinState = hopDnsPinStateForHost("example.com", allowTestLoopbackHost = false)
                .getOrThrow()
            val call = tlsClient.newCall(
                Request.Builder()
                    .url("https://example.com/mismatch")
                    .tagPinState(pinState)
                    .build(),
            )
            val listener = factory.create(call)
            listener.dnsEnd(call, "example.com", listOf(publicIp))

            var rejected = false
            try {
                listener.connectionAcquired(call, fakeConnection(ip, proxy))
            } catch (_: IOException) {
                rejected = true
            }
            assertTrue(rejected)
            assertTrue(call.isCanceled())
        }
        assertEquals(0, delegateAcquiredCalls.get())

        // 3. Matching pinned 8.8.8.8 over Proxy.NO_PROXY succeeds without cancelling and delegates.
        val okPinState = hopDnsPinStateForHost("example.com", allowTestLoopbackHost = false)
            .getOrThrow()
        val okCall = tlsClient.newCall(
            Request.Builder()
                .url("https://example.com/ok")
                .tagPinState(okPinState)
                .build(),
        )
        val okListener = factory.create(okCall)
        okListener.dnsEnd(okCall, "example.com", listOf(publicIp))
        okListener.connectionAcquired(okCall, fakeConnection(publicIp, Proxy.NO_PROXY))
        assertFalse(okCall.isCanceled())
        assertEquals(1, delegateAcquiredCalls.get())
    }

    @Test
    fun `concurrent fetch enforces HTTP_1_1 and does not share active sockets across DNS rebinding`() = runTest {
        val call1InFlight = CountDownLatch(1)
        val releaseCall1 = CountDownLatch(1)
        val dispatchedPaths = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                dispatchedPaths.add(path)
                return when (path) {
                    "/slow" -> {
                        call1InFlight.countDown()
                        releaseCall1.await(5, TimeUnit.SECONDS)
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/plain")
                            .setBody("slow ok")
                    }
                    "/fast" -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/plain")
                        .setBody("fast ok")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val connectedIps = CopyOnWriteArrayList<ByteArray>()
        val acquiredProtocols = CopyOnWriteArrayList<Protocol>()
        // Intentionally enable HTTP/2 on baseClient to verify OkHttpWebPageFetcher forces HTTP/1.1.
        val h2CapableClient = tlsClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectedIps.add(inetSocketAddress.address.address)
                    }

                    override fun connectionAcquired(call: Call, connection: Connection) {
                        acquiredProtocols.add(connection.protocol())
                    }
                },
            )
            .build()

        val loopbackBytes = byteArrayOf(127, 0, 0, 1)
        val rebindTarget = AtomicReference(loopbackBytes)
        val dynamicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, rebindTarget.get()))
        }

        val fetcher = createFetcher(
            baseClient = h2CapableClient,
            dns = dynamicDns,
            testLoopbackServerPort = server.port,
        )

        val slowDeferred = async(Dispatchers.IO) {
            fetcher.fetch(localhostUrl("/slow"), maxChars = 1000)
        }
        try {
            withContext(Dispatchers.IO) {
                assertTrue(
                    "Timed out waiting for /slow to hold active connection",
                    call1InFlight.await(5, TimeUnit.SECONDS),
                )
            }

            // While /slow holds an active connection, DNS flips to 10.0.0.1 -> /rebind must fail without touching server.
            rebindTarget.set(byteArrayOf(10, 0, 0, 1))
            val reboundResult = fetcher.fetch(localhostUrl("/rebind"), maxChars = 1000)
            assertTrue(reboundResult.isFailure)
            assertEquals(listOf("/slow"), dispatchedPaths.toList())
            assertEquals(1, connectedIps.size)

            // Flip DNS back to 127.0.0.1 -> overlapping /fast must open a second independent HTTP/1.1 socket.
            rebindTarget.set(loopbackBytes)
            val fastResult = fetcher.fetch(localhostUrl("/fast"), maxChars = 1000).getOrThrow()
            assertEquals("fast ok", fastResult.textContent)
            assertEquals(2, connectedIps.size)
        } finally {
            releaseCall1.countDown()
        }

        val slowResult = slowDeferred.await().getOrThrow()
        assertEquals("slow ok", slowResult.textContent)
        assertEquals(2, server.requestCount)
        assertEquals(2, acquiredProtocols.size)
        assertTrue(acquiredProtocols.all { it == Protocol.HTTP_1_1 })
    }

    private fun ipv6(
        g0: Int,
        g1: Int,
        g2: Int,
        g3: Int,
        g4: Int,
        g5: Int,
        g6: Int,
        g7: Int,
    ): ByteArray {
        val groups = intArrayOf(g0, g1, g2, g3, g4, g5, g6, g7)
        val bytes = ByteArray(16)
        for (i in groups.indices) {
            bytes[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return bytes
    }

    private object LocalhostTls {
        data class TlsMaterial(
            val sslContext: SSLContext,
            val trustManager: X509TrustManager,
        )

        fun createLocalhostTls(): TlsMaterial {
            val keyPairGen = KeyPairGenerator.getInstance("RSA")
            keyPairGen.initialize(2048, SecureRandom())
            val keyPair = keyPairGen.generateKeyPair()

            val sigAlgId = derSequence(
                byteArrayOf(
                    0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B,
                    0x05, 0x00,
                ),
            )
            val commonNameAttr = derSequence(
                byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03) +
                    derTag(0x0C, "localhost".toByteArray(Charsets.US_ASCII)),
            )
            val name = derSequence(derTag(0x31, commonNameAttr))
            val validity = derSequence(
                derTag(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)) +
                    derTag(0x17, "490101000000Z".toByteArray(Charsets.US_ASCII)),
            )
            val sanGeneralNames = derSequence(
                derTag(0x82, "localhost".toByteArray(Charsets.US_ASCII)) +
                    derTag(0x87, byteArrayOf(127, 0, 0, 1)),
            )
            val sanExtension = derSequence(
                byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x11) +
                    derTag(0x04, sanGeneralNames),
            )
            val extensions = derTag(0xA3, derSequence(sanExtension))
            val tbsCertificate = derSequence(
                byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02) +
                    byteArrayOf(0x02, 0x01, 0x01) +
                    sigAlgId +
                    name +
                    validity +
                    name +
                    keyPair.public.encoded +
                    extensions,
            )
            val signature = Signature.getInstance("SHA256withRSA").apply {
                initSign(keyPair.private)
                update(tbsCertificate)
            }.sign()
            val certDer = derSequence(tbsCertificate + sigAlgId + derTag(0x03, byteArrayOf(0x00) + signature))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

            val password = charArrayOf()
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("server", keyPair.private, password, arrayOf(cert))
                setCertificateEntry("ca", cert)
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
            val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, arrayOf(trustManager), SecureRandom())
            }
            return TlsMaterial(sslContext = sslContext, trustManager = trustManager)
        }

        private fun derSequence(content: ByteArray): ByteArray = derTag(0x30, content)

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(content.size + 6)
            out.write(tag)
            val len = content.size
            when {
                len < 128 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }
                len <= 0xFFFF -> {
                    out.write(0x82)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x83)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}
