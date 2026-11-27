package com.cinchrt.shared.web

import kotlinx.serialization.Serializable

/**
 * Provides current device network connectivity status for gating web tools.
 */
fun interface NetworkConnectivityProvider {
    fun isOnline(): Boolean
}

/**
 * Single web search result entry returned by [WebSearchProvider].
 */
@Serializable
data class WebSearchResult(
    val title: String,
    val url: String,
    val snippet: String
)

/**
 * Backend contract for executing online web searches.
 */
interface WebSearchProvider {
    suspend fun search(query: String, maxResults: Int): Result<List<WebSearchResult>>
}

/**
 * Extracted web page content returned by [WebPageFetcher].
 */
@Serializable
data class WebPageResult(
    val url: String,
    val finalUrl: String,
    val title: String?,
    val textContent: String,
    val truncated: Boolean,
    val originalLength: Int
)

/**
 * Backend contract for fetching and extracting text from an HTTPS web page.
 */
interface WebPageFetcher {
    suspend fun fetch(url: String, maxChars: Int): Result<WebPageResult>
}

/**
 * Standardized error codes returned by web retrieval tools.
 */
object WebToolErrorCodes {
    const val OFFLINE = "OFFLINE"
    const val INVALID_ARGUMENTS = "INVALID_ARGUMENTS"
    const val UNSAFE_URL = "UNSAFE_URL"
    const val WEB_SEARCH_FAILED = "WEB_SEARCH_FAILED"
    const val FETCH_FAILED = "FETCH_FAILED"
}
