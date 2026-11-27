package com.cinchrt.shared.web

import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Connectivity-gated web search tool backed by [WebSearchProvider].
 */
class WebSearchTool(
    private val connectivityProvider: NetworkConnectivityProvider,
    private val searchProvider: WebSearchProvider
) : AgentTool {

    override val name: String = TOOL_NAME
    override val description: String =
        "Search the web for documentation and technical information when online."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        if (!connectivityProvider.isOnline()) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Device is offline; web_search requires an internet connection.",
                errorCode = WebToolErrorCodes.OFFLINE
            )
        }

        val query: String
        val maxResults: Int
        try {
            query = WebToolArguments.requiredNonBlankString(arguments, "query")
            maxResults = WebToolArguments.optionalInt(
                arguments = arguments,
                key = "maxResults",
                default = DEFAULT_MAX_RESULTS,
                min = MIN_MAX_RESULTS,
                max = MAX_MAX_RESULTS
            )
        } catch (e: InvalidWebToolArgumentsException) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = e.message ?: "Invalid web_search arguments",
                errorCode = WebToolErrorCodes.INVALID_ARGUMENTS
            )
        }

        val results = try {
            searchProvider.search(query, maxResults).getOrElse { error ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = error.message?.takeIf { it.isNotBlank() } ?: "Web search failed",
                    errorCode = WebToolErrorCodes.WEB_SEARCH_FAILED,
                    metadata = mapOf("query" to query)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = e.message?.takeIf { it.isNotBlank() } ?: "Web search failed",
                errorCode = WebToolErrorCodes.WEB_SEARCH_FAILED,
                metadata = mapOf("query" to query)
            )
        }

        val formatted = if (results.isEmpty()) {
            "No web search results found for \"$query\"."
        } else {
            buildString {
                results.forEachIndexed { index, item ->
                    if (index > 0) append('\n')
                    append(index + 1).append(". ").append(item.title.ifBlank { "(untitled)" })
                    append("\n   URL: ").append(item.url)
                    if (item.snippet.isNotBlank()) {
                        append("\n   ").append(item.snippet.trim())
                    }
                }
            }
        }

        return ToolExecutionResult(
            toolName = name,
            success = true,
            output = formatted,
            metadata = mapOf(
                "query" to query,
                "count" to results.size.toString(),
                "maxResults" to maxResults.toString()
            )
        )
    }

    companion object {
        const val TOOL_NAME = "web_search"
        const val DEFAULT_MAX_RESULTS = 5
        const val MIN_MAX_RESULTS = 1
        const val MAX_MAX_RESULTS = 10
    }
}

/**
 * Connectivity-gated, SSRF-validated HTTPS page retrieval tool backed by [WebPageFetcher].
 */
class FetchUrlTool(
    private val connectivityProvider: NetworkConnectivityProvider,
    private val pageFetcher: WebPageFetcher
) : AgentTool {

    override val name: String = TOOL_NAME
    override val description: String =
        "Fetch and extract readable plain text from an external HTTPS web page when online."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        if (!connectivityProvider.isOnline()) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Device is offline; fetch_url requires an internet connection.",
                errorCode = WebToolErrorCodes.OFFLINE
            )
        }

        val rawUrl: String
        val maxChars: Int
        try {
            rawUrl = WebToolArguments.requiredNonBlankString(arguments, "url")
            maxChars = WebToolArguments.optionalInt(
                arguments = arguments,
                key = "maxChars",
                default = DEFAULT_MAX_CHARS,
                min = MIN_MAX_CHARS,
                max = MAX_MAX_CHARS
            )
        } catch (e: InvalidWebToolArgumentsException) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = e.message ?: "Invalid fetch_url arguments",
                errorCode = WebToolErrorCodes.INVALID_ARGUMENTS
            )
        }

        val validated = UrlSafetyValidator.validateHttpsUrl(rawUrl).getOrElse { error ->
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message?.takeIf { it.isNotBlank() } ?: "URL rejected by safety policy",
                errorCode = WebToolErrorCodes.UNSAFE_URL,
                metadata = mapOf("url" to rawUrl)
            )
        }

        val page = try {
            pageFetcher.fetch(validated.normalizedUrl, maxChars).getOrElse { error ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = error.message?.takeIf { it.isNotBlank() } ?: "Failed to fetch URL",
                    errorCode = WebToolErrorCodes.FETCH_FAILED,
                    metadata = mapOf("url" to validated.normalizedUrl)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = e.message?.takeIf { it.isNotBlank() } ?: "Failed to fetch URL",
                errorCode = WebToolErrorCodes.FETCH_FAILED,
                metadata = mapOf("url" to validated.normalizedUrl)
            )
        }

        val output = buildString {
            append("URL: ").append(page.url)
            if (page.finalUrl.isNotBlank() && page.finalUrl != page.url) {
                append("\nFinal URL: ").append(page.finalUrl)
            }
            if (!page.title.isNullOrBlank()) {
                append("\nTitle: ").append(page.title)
            }
            if (page.truncated) {
                append("\nContent (truncated to ${page.textContent.length} of ${page.originalLength} chars):")
            } else {
                append("\nContent (${page.textContent.length} chars):")
            }
            if (page.textContent.isNotEmpty()) {
                append("\n\n").append(page.textContent)
            }
        }

        val metadata = buildMap {
            put("url", page.url)
            put("finalUrl", page.finalUrl)
            if (!page.title.isNullOrBlank()) {
                put("title", page.title)
            }
            put("truncated", page.truncated.toString())
            put("originalLength", page.originalLength.toString())
            put("returnedLength", page.textContent.length.toString())
        }

        return ToolExecutionResult(
            toolName = name,
            success = true,
            output = output,
            metadata = metadata
        )
    }

    companion object {
        const val TOOL_NAME = "fetch_url"
        const val DEFAULT_MAX_CHARS = 4000
        const val MIN_MAX_CHARS = 200
        const val MAX_MAX_CHARS = 12000
    }
}

/**
 * Factory for creating the Phase 3A web retrieval tools.
 */
object WebTools {
    fun createTools(
        connectivityProvider: NetworkConnectivityProvider,
        searchProvider: WebSearchProvider,
        pageFetcher: WebPageFetcher
    ): List<AgentTool> = listOf(
        WebSearchTool(
            connectivityProvider = connectivityProvider,
            searchProvider = searchProvider
        ),
        FetchUrlTool(
            connectivityProvider = connectivityProvider,
            pageFetcher = pageFetcher
        )
    )
}

private class InvalidWebToolArgumentsException(message: String) : IllegalArgumentException(message)

private object WebToolArguments {
    fun requiredNonBlankString(arguments: JsonObject, key: String): String {
        val element = arguments[key]
            ?: throw InvalidWebToolArgumentsException("Missing required string argument '$key'")
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || !primitive.isString) {
            throw InvalidWebToolArgumentsException("Argument '$key' must be a JSON string")
        }
        if (primitive.content.isBlank()) {
            throw InvalidWebToolArgumentsException("Argument '$key' must not be blank")
        }
        return primitive.content
    }

    fun optionalInt(
        arguments: JsonObject,
        key: String,
        default: Int,
        min: Int,
        max: Int
    ): Int {
        val element = arguments[key] ?: return default
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || primitive.isString) {
            throw InvalidWebToolArgumentsException("Argument '$key' must be a JSON integer")
        }
        val intValue = primitive.intOrNull
            ?: throw InvalidWebToolArgumentsException("Argument '$key' must be a valid 32-bit JSON integer")
        if (intValue < min || intValue > max) {
            throw InvalidWebToolArgumentsException("Argument '$key' must be in range $min..$max (got $intValue)")
        }
        return intValue
    }
}
