package com.cinchrt.app.web

import com.cinchrt.shared.web.HtmlTextExtractor
import com.cinchrt.shared.web.UrlSafetyValidator
import com.cinchrt.shared.web.WebPageFetcher
import com.cinchrt.shared.web.WebPageResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * SSRF-hardened [WebPageFetcher] built on [OkHttpClient].
 *
 * Enforces HTTPS-only URLs, disables automatic redirects (`followRedirects = false`),
 * validates every resolved [InetAddress] against private/loopback/link-local/CGNAT/ULA
 * ranges on every hop, re-validates every `Location` target up to [maxRedirects] hops,
 * rejects binary MIME types, caps raw downloaded bytes, and extracts clean plain text via
 * [HtmlTextExtractor].
 */
class OkHttpWebPageFetcher internal constructor(
    baseClient: OkHttpClient = defaultBaseClient(),
    private val dns: Dns = Dns.SYSTEM,
    private val testLoopbackServerPort: Int?,
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    private val maxRawBytes: Int = DEFAULT_WEB_MAX_RAW_BYTES,
) : WebPageFetcher {

    constructor() : this(
        baseClient = defaultBaseClient(),
        dns = Dns.SYSTEM,
        testLoopbackServerPort = null,
        maxRedirects = DEFAULT_MAX_REDIRECTS,
        maxRawBytes = DEFAULT_WEB_MAX_RAW_BYTES,
    )

    constructor(httpClient: OkHttpClient) : this(
        baseClient = httpClient,
        dns = Dns.SYSTEM,
        testLoopbackServerPort = null,
        maxRedirects = DEFAULT_MAX_REDIRECTS,
        maxRawBytes = DEFAULT_WEB_MAX_RAW_BYTES,
    )

    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .dns(SsrfSafeDns(delegate = dns, allowTestLoopbackHost = testLoopbackServerPort != null))
        .build()

    override suspend fun fetch(url: String, maxChars: Int): Result<WebPageResult> = withContext(Dispatchers.IO) {
        if (maxChars <= 0) {
            return@withContext Result.failure(
                IllegalArgumentException("maxChars must be positive (got $maxChars)"),
            )
        }

        val initialUrl = validateHopUrl(url).getOrElse { error ->
            return@withContext Result.failure(error)
        }

        var currentUrl = initialUrl
        var redirectsFollowed = 0

        try {
            while (true) {
                val request = Request.Builder()
                    .url(currentUrl)
                    .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.1")
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (response.code in REDIRECT_STATUS_CODES) {
                        val location = response.header("Location")?.trim()
                        if (location.isNullOrEmpty()) {
                            return@withContext Result.failure(
                                IOException("Redirect response (${response.code}) missing Location header"),
                            )
                        }
                        if (hasControlChars(location)) {
                            return@withContext Result.failure(
                                IllegalArgumentException("Redirect Location header contains control characters"),
                            )
                        }
                        redirectsFollowed += 1
                        if (redirectsFollowed > maxRedirects) {
                            return@withContext Result.failure(
                                IOException("Exceeded maximum redirects ($maxRedirects)"),
                            )
                        }
                        val currentHttpUrl = currentUrl.toHttpUrlOrNull()
                            ?: return@withContext Result.failure(
                                IllegalArgumentException("Invalid current request URL"),
                            )
                        val resolvedNext = currentHttpUrl.resolve(location)
                            ?: return@withContext Result.failure(
                                IllegalArgumentException("Unresolvable redirect Location header"),
                            )
                        currentUrl = validateHopUrl(resolvedNext.toString()).getOrElse { error ->
                            return@withContext Result.failure(error)
                        }
                        return@use
                    }

                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IOException("HTTP ${response.code} fetching page"),
                        )
                    }

                    val body = response.body
                        ?: return@withContext Result.failure(IOException("Empty response body"))

                    val rawContentTypeHeader = response.header("Content-Type")
                    val mediaType = body.contentType()
                    if (!isSupportedTextContentType(rawContentTypeHeader, mediaType)) {
                        val label = mediaType?.toString() ?: rawContentTypeHeader ?: "unknown"
                        return@withContext Result.failure(
                            IOException("Unsupported non-text content type: $label"),
                        )
                    }

                    val charset = mediaType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                    val rawBody = readBoundedBodyText(body, maxRawBytes, charset)
                    val extracted = HtmlTextExtractor.extract(rawBody, maxChars)

                    return@withContext Result.success(
                        WebPageResult(
                            url = initialUrl,
                            finalUrl = currentUrl,
                            title = extracted.title,
                            textContent = extracted.text,
                            truncated = extracted.truncated,
                            originalLength = extracted.originalLength,
                        ),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext Result.failure(
                IOException(e.message?.takeIf { it.isNotBlank() } ?: "Failed to fetch URL", e),
            )
        }
        return@withContext Result.failure(IOException("Exceeded maximum redirects ($maxRedirects)"))
    }

    private fun validateHopUrl(rawUrl: String): Result<String> {
        val port = testLoopbackServerPort
        if (port != null) {
            val testLoopbackUrl = parsePermittedTestLoopbackUrl(rawUrl, port)
            if (testLoopbackUrl != null) {
                return Result.success(testLoopbackUrl)
            }
        }
        return UrlSafetyValidator.validateHttpsUrl(rawUrl).map { it.normalizedUrl }
    }

    private fun parsePermittedTestLoopbackUrl(rawUrl: String, testPort: Int): String? {
        if (hasControlChars(rawUrl)) return null
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() } || trimmed.contains('\\')) {
            return null
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (!parsed.host.equals("localhost", ignoreCase = true)) return null
        if (parsed.port != testPort) return null
        return parsed.toString()
    }

    private class SsrfSafeDns(
        private val delegate: Dns,
        private val allowTestLoopbackHost: Boolean,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = delegate.lookup(hostname)
            if (resolved.isEmpty()) {
                throw UnknownHostException("No addresses resolved for $hostname")
            }
            val allowLoopbackForTest = allowTestLoopbackHost && hostname.equals("localhost", ignoreCase = true)
            for (address in resolved) {
                if (allowLoopbackForTest && address.isLoopbackAddress) {
                    continue
                }
                if (!isPublicUnicastAddress(address)) {
                    throw UnknownHostException(
                        "Blocked non-public IP address resolved for host '$hostname'",
                    )
                }
            }
            return resolved
        }
    }

    companion object {
        const val DEFAULT_MAX_REDIRECTS = 3
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val READ_TIMEOUT_SECONDS = 15L
        private const val USER_AGENT = "CinchRT/1.0 (Android)"
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        fun defaultBaseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        internal fun isPublicUnicastAddress(address: InetAddress): Boolean {
            if (address.isLoopbackAddress ||
                address.isSiteLocalAddress ||
                address.isLinkLocalAddress ||
                address.isAnyLocalAddress ||
                address.isMulticastAddress
            ) {
                return false
            }
            val bytes = address.address
            return when (bytes.size) {
                4 -> UrlSafetyValidator.isPublicIpv4(bytes)
                16 -> UrlSafetyValidator.isPublicIpv6(bytes)
                else -> false
            }
        }

        private fun hasControlChars(value: String): Boolean =
            value.any { it == '\u0000' || it.code < 0x20 || it.code == 0x7F }

        private fun isSupportedTextContentType(
            rawHeader: String?,
            mediaType: MediaType?,
        ): Boolean {
            if (mediaType != null) {
                val type = mediaType.type.lowercase(Locale.ROOT)
                val subtype = mediaType.subtype.lowercase(Locale.ROOT)
                return isAllowedMimePair(type, subtype)
            }
            val trimmed = rawHeader?.trim().orEmpty()
            if (trimmed.isEmpty()) return true
            val mimePart = trimmed.substringBefore(';').trim().lowercase(Locale.ROOT)
            val slashIdx = mimePart.indexOf('/')
            if (slashIdx <= 0 || slashIdx == mimePart.lastIndex) return false
            val type = mimePart.substring(0, slashIdx)
            val subtype = mimePart.substring(slashIdx + 1)
            return isAllowedMimePair(type, subtype)
        }

        private fun isAllowedMimePair(type: String, subtype: String): Boolean {
            if (type == "text") return true
            if (type == "application") {
                return subtype == "xhtml+xml" ||
                    subtype == "xml" ||
                    subtype == "json" ||
                    subtype.endsWith("+xml") ||
                    subtype.endsWith("+json")
            }
            return false
        }
    }
}
