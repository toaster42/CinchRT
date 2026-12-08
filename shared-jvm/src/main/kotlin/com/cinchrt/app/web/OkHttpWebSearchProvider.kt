package com.cinchrt.app.web

import com.cinchrt.app.models.SecretTokenValidator
import com.cinchrt.shared.web.HtmlTextExtractor
import com.cinchrt.shared.web.WebSearchProvider
import com.cinchrt.shared.web.WebSearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * [WebSearchProvider] using Brave Search JSON API when a stored API key
 * is configured, falling back to keyless DuckDuckGo HTML Lite otherwise.
 */
class OkHttpWebSearchProvider @JvmOverloads constructor(
    private val tokenStore: WebSearchTokenStore,
    httpClient: OkHttpClient = defaultClient(),
    private val braveBaseUrl: String = DEFAULT_BRAVE_BASE_URL,
    private val ddgBaseUrl: String = DEFAULT_DDG_BASE_URL,
) : WebSearchProvider {

    private val client: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    override suspend fun search(
        query: String,
        maxResults: Int,
    ): Result<List<WebSearchResult>> = withContext(Dispatchers.IO) {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            return@withContext Result.failure(
                IllegalArgumentException("Search query must not be blank"),
            )
        }
        val clampedMax = maxResults.coerceIn(MIN_RESULTS, MAX_RESULTS)
        val apiKey = runCatching { tokenStore.getToken() }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (apiKey != null) {
            searchBrave(trimmedQuery, clampedMax, apiKey)
        } else {
            searchDuckDuckGo(trimmedQuery, clampedMax)
        }
    }

    private fun searchBrave(
        query: String,
        maxResults: Int,
        apiKey: String,
    ): Result<List<WebSearchResult>> {
        val braveEndpoint = braveBaseUrl.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid Brave Search base URL"))

        val requestUrl = braveEndpoint.newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("count", maxResults.toString())
            .build()

        if (!isPermittedBraveEndpoint(requestUrl, braveEndpoint)) {
            return Result.failure(
                IllegalArgumentException("Refusing to send Brave API key to untrusted host"),
            )
        }

        val request = try {
            Request.Builder()
                .url(requestUrl)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .header(SUBSCRIPTION_TOKEN_HEADER, apiKey)
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            return Result.failure(
                IllegalArgumentException(redactFailure(e.message ?: "Invalid Brave Search request", apiKey)),
            )
        }

        return try {
            client.newCall(request).execute().use { response ->
                val charset = response.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                if (!response.isSuccessful) {
                    val errorBody = response.body?.let {
                        runCatching { readBoundedBodyText(it, MAX_ERROR_BODY_BYTES, charset) }.getOrNull()
                    }.orEmpty().trim()
                    val detail = if (errorBody.isNotEmpty()) {
                        "Brave Search API failed with HTTP ${response.code}: $errorBody"
                    } else {
                        "Brave Search API failed with HTTP ${response.code}"
                    }
                    return Result.failure(IOException(redactFailure(detail, apiKey)))
                }

                val body = response.body
                    ?: return Result.failure(IOException("Brave Search API returned empty response body"))
                val rawJson = readBoundedBodyText(body, DEFAULT_WEB_MAX_RAW_BYTES, charset)
                val parsed = json.decodeFromString<BraveSearchResponse>(rawJson)
                val results = parsed.web?.results.orEmpty()
                    .mapNotNull { item ->
                        val url = item.url?.trim().orEmpty()
                        val parsedUrl = url.toHttpUrlOrNull() ?: return@mapNotNull null
                        if (parsedUrl.scheme != "https" && parsedUrl.scheme != "http") {
                            return@mapNotNull null
                        }
                        val title = HtmlTextExtractor.extract(item.title.orEmpty(), MAX_TITLE_CHARS).text
                            .ifBlank { url }
                        val snippet = HtmlTextExtractor.extract(item.description.orEmpty(), MAX_SNIPPET_CHARS).text
                        WebSearchResult(
                            title = title,
                            url = url,
                            snippet = snippet,
                        )
                    }
                    .take(maxResults)
                Result.success(results)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: "Brave Search request failed"
            Result.failure(IOException(redactFailure(detail, apiKey)))
        }
    }

    private fun isPermittedBraveEndpoint(requestUrl: HttpUrl, configuredEndpoint: HttpUrl): Boolean {
        if (braveBaseUrl == DEFAULT_BRAVE_BASE_URL) {
            return requestUrl.isHttps &&
                requestUrl.host.equals(BRAVE_PRODUCTION_HOST, ignoreCase = true)
        }
        return requestUrl.scheme == configuredEndpoint.scheme &&
            requestUrl.host.equals(configuredEndpoint.host, ignoreCase = true) &&
            requestUrl.port == configuredEndpoint.port
    }

    private fun searchDuckDuckGo(
        query: String,
        maxResults: Int,
    ): Result<List<WebSearchResult>> {
        val ddgEndpoint = ddgBaseUrl.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid DuckDuckGo base URL"))

        val requestUrl = ddgEndpoint.newBuilder()
            .addQueryParameter("q", query)
            .build()

        val request = Request.Builder()
            .url(requestUrl)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val charset = response.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                if (!response.isSuccessful) {
                    val detail = "DuckDuckGo search failed with HTTP ${response.code}"
                    return Result.failure(IOException(tokenStore.redactSecrets(detail)))
                }
                val body = response.body
                    ?: return Result.failure(IOException("DuckDuckGo search returned empty response body"))
                val html = readBoundedBodyText(body, DEFAULT_WEB_MAX_RAW_BYTES, charset)
                val parsed = parseDuckDuckGoHtml(html, ddgEndpoint, maxResults)
                Result.success(parsed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: "DuckDuckGo search failed"
            Result.failure(IOException(tokenStore.redactSecrets(detail)))
        }
    }

    private fun redactFailure(message: String, transientApiKey: String): String {
        val withoutTransient = if (transientApiKey.isNotEmpty()) {
            message.replace(transientApiKey, SecretTokenValidator.REDACTED_MARKER)
        } else {
            message
        }
        return tokenStore.redactSecrets(withoutTransient)
    }

    @Serializable
    private data class BraveSearchResponse(
        val web: BraveWebSection? = null,
    )

    @Serializable
    private data class BraveWebSection(
        val results: List<BraveWebResult> = emptyList(),
    )

    @Serializable
    private data class BraveWebResult(
        val title: String? = null,
        val url: String? = null,
        val description: String? = null,
    )

    companion object {
        const val DEFAULT_BRAVE_BASE_URL = "https://api.search.brave.com/res/v1/web/search"
        const val DEFAULT_DDG_BASE_URL = "https://html.duckduckgo.com/html/"
        const val SUBSCRIPTION_TOKEN_HEADER = "X-Subscription-Token"

        private const val BRAVE_PRODUCTION_HOST = "api.search.brave.com"
        private const val USER_AGENT = "CinchRT/1.0 (Android)"
        private const val MIN_RESULTS = 1
        private const val MAX_RESULTS = 10
        private const val MAX_ERROR_BODY_BYTES = 2048
        private const val MAX_TITLE_CHARS = 300
        private const val MAX_SNIPPET_CHARS = 600

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        internal fun parseDuckDuckGoHtml(
            html: String,
            baseUrl: HttpUrl,
            maxResults: Int,
        ): List<WebSearchResult> {
            if (html.isEmpty() || maxResults <= 0) return emptyList()

            val results = ArrayList<WebSearchResult>(minOf(maxResults, 10))
            val seenUrls = HashSet<String>()
            val anchorMatches = ArrayList<AnchorMatch>()

            val n = html.length
            var i = 0
            while (i < n) {
                val openIdx = html.indexOf('<', i)
                if (openIdx == -1 || openIdx + 2 >= n) break
                if ((html[openIdx + 1] == 'a' || html[openIdx + 1] == 'A') && html[openIdx + 2].isWhitespace()) {
                    val tagEnd = findTagEnd(html, openIdx + 2)
                    if (tagEnd == -1) break
                    val attrs = parseTagAttributes(html, openIdx + 2, tagEnd)
                    if (hasCssClass(attrs["class"], "result__a")) {
                        val closeStart = findClosingTagStart(html, tagEnd + 1, "a")
                        val innerEnd = if (closeStart == -1) n else closeStart
                        val afterClose = if (closeStart == -1) n else {
                            val gt = html.indexOf('>', closeStart + 2)
                            if (gt == -1) n else gt + 1
                        }
                        anchorMatches.add(
                            AnchorMatch(
                                href = attrs["href"].orEmpty(),
                                titleHtml = html.substring(tagEnd + 1, innerEnd),
                                afterTagIndex = afterClose,
                                tagStartIndex = openIdx,
                            ),
                        )
                        i = afterClose
                        continue
                    }
                    i = tagEnd + 1
                } else {
                    i = openIdx + 1
                }
            }

            for (idx in anchorMatches.indices) {
                if (results.size >= maxResults) break
                val match = anchorMatches[idx]
                val resolvedTargetUrl = unwrapDuckDuckGoHref(match.href, baseUrl) ?: continue
                if (!seenUrls.add(resolvedTargetUrl)) continue

                val cleanTitle = HtmlTextExtractor.extract(match.titleHtml, MAX_TITLE_CHARS).text
                    .ifBlank { resolvedTargetUrl }

                val searchBoundEnd = if (idx + 1 < anchorMatches.size) {
                    anchorMatches[idx + 1].tagStartIndex
                } else {
                    n
                }
                val snippetHtml = findFirstSnippetHtml(html, match.afterTagIndex, searchBoundEnd)
                val cleanSnippet = if (snippetHtml.isNotEmpty()) {
                    HtmlTextExtractor.extract(snippetHtml, MAX_SNIPPET_CHARS).text
                } else {
                    ""
                }

                results.add(
                    WebSearchResult(
                        title = cleanTitle,
                        url = resolvedTargetUrl,
                        snippet = cleanSnippet,
                    ),
                )
            }

            return results
        }

        private data class AnchorMatch(
            val href: String,
            val titleHtml: String,
            val afterTagIndex: Int,
            val tagStartIndex: Int,
        )

        private fun findFirstSnippetHtml(html: String, start: Int, endExclusive: Int): String {
            var pos = start
            while (pos < endExclusive) {
                val openIdx = html.indexOf('<', pos)
                if (openIdx == -1 || openIdx >= endExclusive) return ""
                val tagNameStart = openIdx + 1
                if (tagNameStart >= endExclusive || html[tagNameStart] == '/') {
                    pos = openIdx + 1
                    continue
                }
                var nameEnd = tagNameStart
                while (nameEnd < endExclusive && html[nameEnd].isLetterOrDigit()) {
                    nameEnd++
                }
                if (nameEnd == tagNameStart || nameEnd >= endExclusive || !html[nameEnd].isWhitespace()) {
                    pos = openIdx + 1
                    continue
                }
                val tagName = html.substring(tagNameStart, nameEnd).lowercase(Locale.ROOT)
                val tagEnd = findTagEnd(html, nameEnd, endExclusive)
                if (tagEnd == -1) return ""
                if (tagName in SNIPPET_CONTAINER_TAGS) {
                    val attrs = parseTagAttributes(html, nameEnd, tagEnd)
                    if (hasCssClass(attrs["class"], "result__snippet")) {
                        val closeStart = findClosingTagStart(html, tagEnd + 1, tagName, endExclusive)
                        val innerEnd = if (closeStart == -1) endExclusive else closeStart
                        return html.substring(tagEnd + 1, innerEnd)
                    }
                }
                pos = tagEnd + 1
            }
            return ""
        }

        private val SNIPPET_CONTAINER_TAGS = setOf("a", "div", "span", "p", "td")

        private fun unwrapDuckDuckGoHref(rawHref: String, baseUrl: HttpUrl): String? {
            val decodedHref = decodeHtmlEntities(rawHref).trim()
            if (decodedHref.isEmpty()) return null

            val resolved = baseUrl.resolve(decodedHref) ?: return null
            val path = resolved.encodedPath
            val unwrapped = if (path == "/l/" || path == "/l" || resolved.queryParameter("uddg") != null) {
                val uddg = resolved.queryParameter("uddg")?.trim() ?: return null
                uddg.toHttpUrlOrNull() ?: return null
            } else {
                resolved
            }

            if (unwrapped.scheme != "https" && unwrapped.scheme != "http") return null
            val host = unwrapped.host.lowercase(Locale.ROOT)
            if ((host == "duckduckgo.com" || host.endsWith(".duckduckgo.com")) &&
                (unwrapped.encodedPath.startsWith("/y.js") || unwrapped.encodedPath == "/l/" || unwrapped.encodedPath == "/l")
            ) {
                return null
            }
            return unwrapped.toString()
        }

        private fun findTagEnd(html: String, start: Int, limit: Int = html.length): Int {
            var i = start
            var quote: Char? = null
            while (i < limit) {
                val ch = html[i]
                if (quote != null) {
                    if (ch == quote) quote = null
                } else {
                    when (ch) {
                        '\'', '"' -> quote = ch
                        '>' -> return i
                    }
                }
                i++
            }
            return -1
        }

        private fun findClosingTagStart(
            html: String,
            fromIndex: Int,
            tagName: String,
            limit: Int = html.length,
        ): Int {
            var pos = fromIndex
            while (pos < limit) {
                val closeIdx = html.indexOf("</", pos)
                if (closeIdx == -1 || closeIdx >= limit) return -1
                val nameStart = closeIdx + 2
                val nameEnd = nameStart + tagName.length
                if (nameEnd <= limit &&
                    html.regionMatches(nameStart, tagName, 0, tagName.length, ignoreCase = true)
                ) {
                    if (nameEnd == limit || html[nameEnd] == '>' || html[nameEnd].isWhitespace()) {
                        return closeIdx
                    }
                }
                pos = nameStart
            }
            return -1
        }

        private fun parseTagAttributes(html: String, start: Int, endExclusive: Int): Map<String, String> {
            val attrs = HashMap<String, String>(4)
            var i = start
            while (i < endExclusive) {
                while (i < endExclusive && (html[i].isWhitespace() || html[i] == '/')) i++
                if (i >= endExclusive) break
                val nameStart = i
                while (i < endExclusive && !html[i].isWhitespace() && html[i] != '=' && html[i] != '/') i++
                val name = html.substring(nameStart, i).lowercase(Locale.ROOT)
                while (i < endExclusive && html[i].isWhitespace()) i++
                if (i >= endExclusive || html[i] != '=') {
                    if (name.isNotEmpty()) attrs[name] = ""
                    continue
                }
                i++ // skip '='
                while (i < endExclusive && html[i].isWhitespace()) i++
                if (i >= endExclusive) break
                val value = when (html[i]) {
                    '"', '\'' -> {
                        val quote = html[i]
                        i++
                        val valStart = i
                        while (i < endExclusive && html[i] != quote) i++
                        val extracted = html.substring(valStart, i)
                        if (i < endExclusive && html[i] == quote) i++
                        extracted
                    }
                    else -> {
                        val valStart = i
                        while (i < endExclusive && !html[i].isWhitespace()) i++
                        html.substring(valStart, i)
                    }
                }
                if (name.isNotEmpty()) {
                    attrs[name] = value
                }
            }
            return attrs
        }

        private fun hasCssClass(classAttr: String?, targetClass: String): Boolean {
            if (classAttr.isNullOrBlank()) return false
            return classAttr.split(' ', '\t', '\n', '\r').any { it == targetClass }
        }

        private fun decodeHtmlEntities(input: String): String {
            if (!input.contains('&')) return input
            val sb = StringBuilder(input.length)
            var i = 0
            val n = input.length
            while (i < n) {
                val ch = input[i]
                if (ch == '&') {
                    val semi = input.indexOf(';', i + 1)
                    if (semi != -1 && semi - i <= 12) {
                        val entity = input.substring(i + 1, semi)
                        val decoded = decodeSingleEntity(entity)
                        if (decoded != null) {
                            sb.append(decoded)
                            i = semi + 1
                            continue
                        }
                    }
                }
                sb.append(ch)
                i++
            }
            return sb.toString()
        }

        private fun decodeSingleEntity(entity: String): String? {
            if (entity.startsWith('#')) {
                val codePoint = if (entity.length > 1 && (entity[1] == 'x' || entity[1] == 'X')) {
                    entity.substring(2).toIntOrNull(16)
                } else {
                    entity.substring(1).toIntOrNull(10)
                } ?: return null
                return if (codePoint in 1..0x10FFFF) {
                    String(Character.toChars(codePoint))
                } else {
                    null
                }
            }
            return when (entity.lowercase(Locale.ROOT)) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                else -> null
            }
        }
    }
}
