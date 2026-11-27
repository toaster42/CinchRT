package com.cinchrt.shared.web

import com.cinchrt.shared.tools.ToolRegistry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebToolsTest {

    private class FakeWebSearchProvider(
        var responder: suspend (String, Int) -> Result<List<WebSearchResult>> = { _, _ ->
            Result.success(emptyList())
        }
    ) : WebSearchProvider {
        var callCount = 0
        var lastQuery: String? = null
        var lastMaxResults: Int? = null

        override suspend fun search(query: String, maxResults: Int): Result<List<WebSearchResult>> {
            callCount++
            lastQuery = query
            lastMaxResults = maxResults
            return responder(query, maxResults)
        }
    }

    private class FakeWebPageFetcher(
        var responder: suspend (String, Int) -> Result<WebPageResult> = { url, _ ->
            Result.success(
                WebPageResult(
                    url = url,
                    finalUrl = url,
                    title = "Example",
                    textContent = "Body",
                    truncated = false,
                    originalLength = 4
                )
            )
        }
    ) : WebPageFetcher {
        var callCount = 0
        var lastUrl: String? = null
        var lastMaxChars: Int? = null

        override suspend fun fetch(url: String, maxChars: Int): Result<WebPageResult> {
            callCount++
            lastUrl = url
            lastMaxChars = maxChars
            return responder(url, maxChars)
        }
    }

    @Test
    fun offlineGatingReturnsOfflineErrorWithZeroProviderCalls() = runTest {
        val searchProvider = FakeWebSearchProvider()
        val pageFetcher = FakeWebPageFetcher()
        val tools = WebTools.createTools(
            connectivityProvider = { false },
            searchProvider = searchProvider,
            pageFetcher = pageFetcher
        )
        val registry = ToolRegistry(tools)

        val searchResult = registry.invoke(
            "web_search",
            buildJsonObject { put("query", "kotlin coroutines") }
        )
        assertFalse(searchResult.success)
        assertEquals(WebToolErrorCodes.OFFLINE, searchResult.errorCode)
        assertEquals(0, searchProvider.callCount)

        val fetchResult = registry.invoke(
            "fetch_url",
            buildJsonObject { put("url", "https://kotlinlang.org") }
        )
        assertFalse(fetchResult.success)
        assertEquals(WebToolErrorCodes.OFFLINE, fetchResult.errorCode)
        assertEquals(0, pageFetcher.callCount)
    }

    @Test
    fun webSearchValidatesArgumentsStrictlyWithoutStringCoercion() = runTest {
        val searchProvider = FakeWebSearchProvider()
        val tool = WebSearchTool(
            connectivityProvider = { true },
            searchProvider = searchProvider
        )

        val invalidInputs = listOf(
            buildJsonObject {},
            buildJsonObject { put("query", "   ") },
            buildJsonObject { put("query", 123) },
            buildJsonObject { put("query", JsonNull) },
            buildJsonObject {
                put("query", "kotlin")
                put("maxResults", "5")
            },
            buildJsonObject {
                put("query", "kotlin")
                put("maxResults", true)
            },
            buildJsonObject {
                put("query", "kotlin")
                put("maxResults", 2.5)
            },
            buildJsonObject {
                put("query", "kotlin")
                put("maxResults", 0)
            },
            buildJsonObject {
                put("query", "kotlin")
                put("maxResults", 11)
            }
        )

        for (args in invalidInputs) {
            val res = tool.execute(args)
            assertFalse(res.success, "Expected INVALID_ARGUMENTS for $args")
            assertEquals(WebToolErrorCodes.INVALID_ARGUMENTS, res.errorCode)
        }
        assertEquals(0, searchProvider.callCount)
    }

    @Test
    fun webSearchFormatsNumberedResultsAndHandlesEmptyAndFailures() = runTest {
        val searchProvider = FakeWebSearchProvider { _, _ ->
            Result.success(
                listOf(
                    WebSearchResult(
                        title = "Kotlin Docs",
                        url = "https://kotlinlang.org/docs/home.html",
                        snippet = "Official Kotlin documentation."
                    ),
                    WebSearchResult(
                        title = "Coroutines Guide",
                        url = "https://kotlinlang.org/docs/coroutines-guide.html",
                        snippet = "Structured concurrency."
                    )
                )
            )
        }
        val tool = WebSearchTool(
            connectivityProvider = { true },
            searchProvider = searchProvider
        )

        val ok = tool.execute(
            buildJsonObject {
                put("query", "kotlin docs")
                put("maxResults", 3)
            }
        )
        assertTrue(ok.success)
        assertNull(ok.errorCode)
        assertEquals("kotlin docs", searchProvider.lastQuery)
        assertEquals(3, searchProvider.lastMaxResults)
        assertTrue(ok.output.contains("1. Kotlin Docs"))
        assertTrue(ok.output.contains("URL: https://kotlinlang.org/docs/home.html"))
        assertTrue(ok.output.contains("Official Kotlin documentation."))
        assertTrue(ok.output.contains("2. Coroutines Guide"))
        assertEquals("2", ok.metadata["count"])

        searchProvider.responder = { _, _ -> Result.success(emptyList()) }
        val empty = tool.execute(buildJsonObject { put("query", "no matches") })
        assertTrue(empty.success)
        assertEquals("0", empty.metadata["count"])

        searchProvider.responder = { _, _ -> Result.failure(IllegalStateException("HTTP 503")) }
        val failed = tool.execute(buildJsonObject { put("query", "kotlin") })
        assertFalse(failed.success)
        assertEquals(WebToolErrorCodes.WEB_SEARCH_FAILED, failed.errorCode)
        assertTrue(failed.output.contains("HTTP 503"))
    }

    @Test
    fun fetchUrlValidatesArgumentsEnforcesSsrfAndFormatsPageResult() = runTest {
        val pageFetcher = FakeWebPageFetcher()
        val tool = FetchUrlTool(
            connectivityProvider = { true },
            pageFetcher = pageFetcher
        )

        val invalidArgs = listOf(
            buildJsonObject {},
            buildJsonObject { put("url", "   ") },
            buildJsonObject { put("url", 42) },
            buildJsonObject {
                put("url", "https://example.com")
                put("maxChars", "4000")
            },
            buildJsonObject {
                put("url", "https://example.com")
                put("maxChars", 199)
            },
            buildJsonObject {
                put("url", "https://example.com")
                put("maxChars", 12001)
            }
        )
        for (args in invalidArgs) {
            val res = tool.execute(args)
            assertFalse(res.success)
            assertEquals(WebToolErrorCodes.INVALID_ARGUMENTS, res.errorCode)
        }

        val unsafeUrls = listOf(
            "http://example.com",
            "https://127.0.0.1/admin",
            "https://localhost:8443/secret",
            "https://169.254.169.254/latest/meta-data/",
            "https://user:pass@example.com/"
        )
        for (unsafe in unsafeUrls) {
            val res = tool.execute(buildJsonObject { put("url", unsafe) })
            assertFalse(res.success, "Expected UNSAFE_URL for $unsafe")
            assertEquals(WebToolErrorCodes.UNSAFE_URL, res.errorCode)
        }
        assertEquals(0, pageFetcher.callCount)

        pageFetcher.responder = { url, maxChars ->
            Result.success(
                WebPageResult(
                    url = url,
                    finalUrl = "https://kotlinlang.org/docs/home.html",
                    title = "Kotlin Home",
                    textContent = "Hello Kotlin",
                    truncated = true,
                    originalLength = maxChars + 500
                )
            )
        }
        val ok = tool.execute(
            buildJsonObject {
                put("url", "HTTPS://KotlinLang.ORG/docs")
                put("maxChars", 500)
            }
        )
        assertTrue(ok.success)
        assertNull(ok.errorCode)
        assertEquals("https://kotlinlang.org/docs", pageFetcher.lastUrl)
        assertEquals(500, pageFetcher.lastMaxChars)
        assertTrue(ok.output.contains("URL: https://kotlinlang.org/docs"))
        assertTrue(ok.output.contains("Final URL: https://kotlinlang.org/docs/home.html"))
        assertTrue(ok.output.contains("Title: Kotlin Home"))
        assertTrue(ok.output.contains("truncated to 12 of 1000 chars"))
        assertTrue(ok.output.contains("Hello Kotlin"))
        assertEquals("true", ok.metadata["truncated"])

        pageFetcher.responder = { _, _ -> Result.failure(RuntimeException("Connection timed out")) }
        val failed = tool.execute(buildJsonObject { put("url", "https://kotlinlang.org") })
        assertFalse(failed.success)
        assertEquals(WebToolErrorCodes.FETCH_FAILED, failed.errorCode)
        assertTrue(failed.output.contains("Connection timed out"))
    }
}
