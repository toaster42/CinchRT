package com.cinchrt.app.models

import okhttp3.Call
import okhttp3.Connection
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class HostAllowlistInterceptorTest {

    private lateinit var hfServer: MockWebServer
    private lateinit var cdnServer: MockWebServer

    @Before
    fun setUp() {
        hfServer = MockWebServer().apply { start() }
        cdnServer = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        hfServer.shutdown()
        cdnServer.shutdown()
    }

    @Test
    fun `isAllowlistedHost allows only HTTPS huggingface domains`() {
        assertTrue(HostAllowlist.isAllowlistedHost("https://huggingface.co/litert-community/model.litertlm".toHttpUrl()))
        assertTrue(HostAllowlist.isAllowlistedHost("https://hf.co/litert-community/model.litertlm".toHttpUrl()))
        assertTrue(HostAllowlist.isAllowlistedHost("https://cdn-lfs.huggingface.co/repos/blob".toHttpUrl()))
        assertTrue(HostAllowlist.isAllowlistedHost("https://xet.us-east-1.huggingface.co/v1/file".toHttpUrl()))

        assertFalse(HostAllowlist.isAllowlistedHost("http://huggingface.co/model.litertlm".toHttpUrl()))
        assertFalse(HostAllowlist.isAllowlistedHost("http://hf.co/model.litertlm".toHttpUrl()))
        assertFalse(HostAllowlist.isAllowlistedHost("https://evilhuggingface.co/model.litertlm".toHttpUrl()))
        assertFalse(HostAllowlist.isAllowlistedHost("https://huggingface.co.evil.com/model.litertlm".toHttpUrl()))
        assertFalse(HostAllowlist.isAllowlistedHost("https://s3.amazonaws.com/bucket/model.litertlm".toHttpUrl()))
        assertFalse(HostAllowlist.isAllowlistedHost("https://d111111abcdef8.cloudfront.net/model.litertlm".toHttpUrl()))
    }

    @Test
    fun `default HostAllowlist omits Authorization header on non-allowlisted server`() {
        val secretPat = "hf_secret_pat_never_leak_12345"
        val tokenStore = StaticTokenStore(secretPat)
        val client = HfAuthClient(tokenStore = tokenStore)

        cdnServer.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

        val request = Request.Builder()
            .url(cdnServer.url("/model.litertlm"))
            // Even if a caller accidentally supplies an Authorization header, it must be stripped.
            .header("Authorization", "Bearer $secretPat")
            .build()

        client.execute(request).use { response ->
            assertEquals(200, response.code)
        }

        val recorded = cdnServer.takeRequest()
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun `attaches Authorization to allowlisted host and strips it on cross-domain redirect`() {
        val secretPat = "hf_secret_pat_redirect_test_999"
        val tokenStore = StaticTokenStore(secretPat)
        // Simulate hfServer as an allowlisted HF host and cdnServer as an external S3/CloudFront host.
        val client = HfAuthClient(
            tokenStore = tokenStore,
            allowlistPredicate = { url -> url.port == hfServer.port },
        )

        cdnServer.enqueue(MockResponse().setResponseCode(200).setBody("cdn-payload"))
        hfServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", cdnServer.url("/presigned/model.litertlm?X-Amz-Signature=abc").toString()),
        )

        val request = Request.Builder()
            .url(hfServer.url("/litert-community/model.litertlm"))
            .header("Range", "bytes=128-")
            .build()

        val bodyText = client.execute(request).use { response ->
            assertEquals(200, response.code)
            response.body?.string()
        }
        assertEquals("cdn-payload", bodyText)

        val hfRecorded = hfServer.takeRequest()
        assertEquals("Bearer $secretPat", hfRecorded.getHeader("Authorization"))
        assertEquals("bytes=128-", hfRecorded.getHeader("Range"))

        val cdnRecorded = cdnServer.takeRequest()
        assertNull(cdnRecorded.getHeader("Authorization"))
        assertEquals("bytes=128-", cdnRecorded.getHeader("Range"))
    }

    @Test
    fun `redirect loop exceeding maxRedirects throws without emitting token`() {
        val secretPat = "hf_secret_pat_loop_test_777"
        val tokenStore = StaticTokenStore(secretPat)
        val client = HfAuthClient(
            tokenStore = tokenStore,
            maxRedirects = 2,
            allowlistPredicate = { url -> url.port == hfServer.port },
        )

        repeat(3) {
            hfServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", hfServer.url("/loop").toString()),
            )
        }

        val error = try {
            client.execute(Request.Builder().url(hfServer.url("/loop")).build()).close()
            null
        } catch (e: IOException) {
            e
        }

        assertTrue(error != null)
        assertFalse(error!!.message.orEmpty().contains(secretPat))
        assertFalse(client.redactSecrets("Bearer $secretPat").contains(secretPat))
    }

    @Test
    fun `HfAuthClient execute redacts IllegalArgumentException on invalid Authorization header`() {
        val secretPat = "hf_secret_crlf\r\nInjected: bad"
        val tokenStore = StaticTokenStore(secretPat)
        val client = HfAuthClient(
            tokenStore = tokenStore,
            allowlistPredicate = { url -> url.port == hfServer.port },
        )

        val thrown = try {
            client.execute(Request.Builder().url(hfServer.url("/model.litertlm")).build()).close()
            null
        } catch (e: IllegalArgumentException) {
            e
        }

        assertNotNull(thrown)
        val message = thrown!!.message.orEmpty()
        assertFalse(message.contains("hf_secret_crlf"))
        assertFalse(message.contains("Injected"))
    }

    @Test
    fun `HfAuthInterceptor intercept redacts IllegalArgumentException on invalid header and chain error`() {
        val invalidToken = "hf_secret_ctrl\ninjected"
        val invalidInterceptor = HfAuthInterceptor(
            tokenStore = StaticTokenStore(invalidToken),
            allowlistPredicate = { true },
        )
        val request = Request.Builder().url("https://huggingface.co/model.litertlm").build()
        val headerError = try {
            invalidInterceptor.intercept(FakeChain(request) { throw AssertionError("Should fail at header") })
            null
        } catch (e: IllegalArgumentException) {
            e
        }
        assertNotNull(headerError)
        assertFalse(headerError!!.message.orEmpty().contains("hf_secret_ctrl"))
        assertFalse(headerError.message.orEmpty().contains("injected"))

        val secretPat = "hf_secret_valid_for_chain_999"
        val interceptor = HfAuthInterceptor(
            tokenStore = StaticTokenStore(secretPat),
            allowlistPredicate = { true },
        )
        val failingChain = FakeChain(request) {
            throw IllegalArgumentException(
                "Unexpected char 0x0a in Authorization value: Bearer $secretPat",
            )
        }

        val thrown = try {
            interceptor.intercept(failingChain)
            null
        } catch (e: IllegalArgumentException) {
            e
        }

        assertNotNull(thrown)
        val message = thrown!!.message.orEmpty()
        assertFalse("Expected secret to be redacted from IllegalArgumentException", message.contains(secretPat))
        assertTrue(message.contains("[REDACTED]"))
    }

    private class FakeChain(
        private val initialRequest: Request,
        private val onProceed: (Request) -> Response,
    ) : Interceptor.Chain {
        override fun request(): Request = initialRequest
        override fun proceed(request: Request): Response = onProceed(request)
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 10_000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 10_000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 10_000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private class StaticTokenStore(private var value: String?) : HfTokenStore {
        override fun saveToken(token: String) {
            value = token
        }

        override fun getToken(): String? = value
        override fun clearToken() {
            value = null
        }

        override fun hasToken(): Boolean = value != null
        override fun redactSecrets(text: String): String {
            var out = text
            value?.let { out = out.replace(it, "[REDACTED]") }
            return out.replace(Regex("(?i)(Bearer\\s+)\\S+"), "$1[REDACTED]")
        }
    }
}
