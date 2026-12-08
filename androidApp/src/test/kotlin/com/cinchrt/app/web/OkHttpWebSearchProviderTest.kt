package com.cinchrt.app.web

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OkHttpWebSearchProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var redirectTargetServer: MockWebServer
    private lateinit var tokenStore: FakeWebSearchTokenStore

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        redirectTargetServer = MockWebServer().apply { start() }
        tokenStore = FakeWebSearchTokenStore()
    }

    @After
    fun tearDown() {
        server.shutdown()
        redirectTargetServer.shutdown()
    }

    @Test
    fun `search rejects blank query with zero network requests`() = runTest {
        val provider = OkHttpWebSearchProvider(
            tokenStore = tokenStore,
            braveBaseUrl = server.url("/res/v1/web/search").toString(),
            ddgBaseUrl = server.url("/html/").toString(),
        )

        val result = provider.search("   \n\t  ", maxResults = 5)
        assertTrue(result.isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `brave search parses JSON results sends subscription header and clamps maxResults`() = runTest {
        val apiKey = "BSA_brave_secret_key_12345"
        tokenStore.saveToken(apiKey)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "web": {
                        "results": [
                          {
                            "title": "Kotlin &amp; <b>Coroutines</b>",
                            "url": "https://kotlinlang.org/docs/coroutines-overview.html",
                            "description": "Asynchronous <em>programming</em> guide."
                          },
                          {
                            "title": "Ignored Non-HTTP",
                            "url": "javascript:alert(1)",
                            "description": "Should be skipped"
                          },
                          {
                            "title": "Android Developers",
                            "url": "https://developer.android.com/kotlin",
                            "description": "Official Android Kotlin resources."
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val provider = OkHttpWebSearchProvider(
            tokenStore = tokenStore,
            braveBaseUrl = server.url("/res/v1/web/search").toString(),
            ddgBaseUrl = server.url("/html/").toString(),
        )

        val results = provider.search("kotlin coroutines", maxResults = 99).getOrThrow()
        assertEquals(2, results.size)
        assertEquals("Kotlin & Coroutines", results[0].title)
        assertEquals("https://kotlinlang.org/docs/coroutines-overview.html", results[0].url)
        assertEquals("Asynchronous programming guide.", results[0].snippet)
        assertEquals("Android Developers", results[1].title)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("kotlin coroutines", recorded.requestUrl?.queryParameter("q"))
        assertEquals("10", recorded.requestUrl?.queryParameter("count"))
        assertEquals("application/json", recorded.getHeader("Accept"))
        assertEquals(apiKey, recorded.getHeader(OkHttpWebSearchProvider.SUBSCRIPTION_TOKEN_HEADER))
    }

    @Test
    fun `brave search redacts api key and X-Subscription-Token on 401 and 500 failures`() = runTest {
        val apiKey = "BSA_secret_never_leak_999"
        tokenStore.saveToken(apiKey)

        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("Unauthorized for key=$apiKey X-Subscription-Token: $apiKey"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("Internal error token=$apiKey"),
        )

        val provider = OkHttpWebSearchProvider(
            tokenStore = tokenStore,
            braveBaseUrl = server.url("/res/v1/web/search").toString(),
            ddgBaseUrl = server.url("/html/").toString(),
        )

        val unauthorized = provider.search("android", maxResults = 0)
        assertTrue(unauthorized.isFailure)
        val msg401 = unauthorized.exceptionOrNull()?.message.orEmpty()
        assertTrue(msg401.contains("401"))
        assertFalse(msg401.contains(apiKey))
        assertTrue(msg401.contains("[REDACTED]"))

        val recorded401 = server.takeRequest()
        assertEquals("1", recorded401.requestUrl?.queryParameter("count"))

        val serverError = provider.search("android", maxResults = 3)
        assertTrue(serverError.isFailure)
        val msg500 = serverError.exceptionOrNull()?.message.orEmpty()
        assertTrue(msg500.contains("500"))
        assertFalse(msg500.contains(apiKey))
        assertTrue(msg500.contains("[REDACTED]"))
    }

    @Test
    fun `brave search disables redirects and never forwards X-Subscription-Token to another host`() = runTest {
        val apiKey = "BSA_redirect_secret_777"
        tokenStore.saveToken(apiKey)

        redirectTargetServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", redirectTargetServer.url("/steal").toString()),
        )

        val provider = OkHttpWebSearchProvider(
            tokenStore = tokenStore,
            braveBaseUrl = server.url("/res/v1/web/search").toString(),
            ddgBaseUrl = server.url("/html/").toString(),
        )

        val result = provider.search("kotlin", maxResults = 5)
        assertTrue(result.isFailure)
        assertEquals(0, redirectTargetServer.requestCount)
        assertFalse(result.exceptionOrNull()?.message.orEmpty().contains(apiKey))
    }

    @Test
    fun `duckduckgo keyless fallback parses html lite results unwraps uddg redirects and omits token`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(
                    """
                    <html>
                    <body>
                      <div class="result results_links web-result">
                        <div class="result__body">
                          <h2 class="result__title">
                            <a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fkotlinlang.org%2Fdocs%2Fflow.html%3Fa%3D1%26b%3D2&amp;rut=xyz">Kotlin &amp; <b>Flow</b></a>
                          </h2>
                          <a class="result__snippet" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fkotlinlang.org%2Fdocs%2Fflow.html">Cold asynchronous <b>data</b> stream &mdash; official docs.</a>
                        </div>
                      </div>
                      <div class="result results_links web-result">
                        <div class="result__body">
                          <a class="result__a" href="/l/?uddg=https%3A%2F%2Fduckduckgo.com%2Fy.js%3Fad%3D1">Ad Link</a>
                          <div class="result__snippet">Sponsored result</div>
                        </div>
                      </div>
                      <div class="result results_links web-result">
                        <div class="result__body">
                          <h2 class="result__title">
                            <a href='/l/?uddg=https%3A%2F%2Fdeveloper.android.com%2Fjetpack%2Fcompose' class='extra result__a'>Jetpack Compose</a>
                          </h2>
                          <div class="result__snippet">Modern Android UI toolkit.</div>
                        </div>
                      </div>
                      <div class="result results_links web-result">
                        <div class="result__body">
                          <a class="result__a" href="https://example.org/third">Third Result</a>
                          <span class="result__snippet">Should be excluded when maxResults is 2.</span>
                        </div>
                      </div>
                    </body>
                    </html>
                    """.trimIndent(),
                ),
        )

        val provider = OkHttpWebSearchProvider(
            tokenStore = tokenStore,
            braveBaseUrl = server.url("/res/v1/web/search").toString(),
            ddgBaseUrl = server.url("/html/").toString(),
        )

        val results = provider.search("kotlin flow", maxResults = 2).getOrThrow()
        assertEquals(2, results.size)
        assertEquals("Kotlin & Flow", results[0].title)
        assertEquals("https://kotlinlang.org/docs/flow.html?a=1&b=2", results[0].url)
        assertEquals("Cold asynchronous data stream \u2014 official docs.", results[0].snippet)

        assertEquals("Jetpack Compose", results[1].title)
        assertEquals("https://developer.android.com/jetpack/compose", results[1].url)
        assertEquals("Modern Android UI toolkit.", results[1].snippet)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("kotlin flow", recorded.requestUrl?.queryParameter("q"))
        assertNull(recorded.getHeader(OkHttpWebSearchProvider.SUBSCRIPTION_TOKEN_HEADER))
        assertTrue(recorded.getHeader("User-Agent").orEmpty().isNotBlank())
    }

    private class FakeWebSearchTokenStore : WebSearchTokenStore {
        private var token: String? = null

        override fun saveToken(token: String) {
            this.token = token.trim().ifEmpty { null }
        }

        override fun getToken(): String? = token

        override fun clearToken() {
            token = null
        }

        override fun hasToken(): Boolean = token != null

        override fun redactSecrets(text: String): String {
            var sanitized = text
            token?.let { active ->
                sanitized = sanitized.replace(active, "[REDACTED]")
            }
            return Regex("(?i)(X-Subscription-Token\\s*:\\s*)\\S+")
                .replace(sanitized, "$1[REDACTED]")
        }
    }
}
