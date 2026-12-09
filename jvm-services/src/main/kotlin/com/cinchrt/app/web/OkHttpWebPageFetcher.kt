package com.cinchrt.app.web

import com.cinchrt.shared.web.HtmlTextExtractor
import com.cinchrt.shared.web.UrlSafetyValidator
import com.cinchrt.shared.web.WebPageFetcher
import com.cinchrt.shared.web.WebPageResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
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

    private val allowTestLoopbackHost: Boolean = testLoopbackServerPort != null

    private val client: OkHttpClient = baseClient.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .dns(SsrfSafeDns(delegate = dns, allowTestLoopbackHost = allowTestLoopbackHost))
        .eventListenerFactory(
            PinningEventListenerFactory(
                delegateFactory = baseClient.eventListenerFactory,
                allowTestLoopbackHost = allowTestLoopbackHost,
            ),
        )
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
                val currentHttpUrl = currentUrl.toHttpUrlOrNull()
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("Invalid current request URL"),
                    )
                val hopPinState = HopDnsPinState.forHost(
                    host = currentHttpUrl.host,
                    allowTestLoopbackHost = allowTestLoopbackHost,
                ).getOrElse { error ->
                    return@withContext Result.failure(error)
                }
                val request = Request.Builder()
                    .url(currentHttpUrl)
                    .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.1")
                    .header("User-Agent", USER_AGENT)
                    .header("Connection", "close")
                    .tag(HopDnsPinState::class.java, hopPinState)
                    .get()
                    .build()

                try {
                    client.newCall(request).execute().use { response ->
                        if (response.code in REDIRECT_STATUS_CODES) {
                            val rawLocation = response.header("Location")
                            if (rawLocation != null && hasControlChars(rawLocation)) {
                                return@withContext Result.failure(
                                    IllegalArgumentException("Redirect Location header contains control characters"),
                                )
                            }
                            val location = rawLocation?.trim()
                            if (location.isNullOrEmpty()) {
                                return@withContext Result.failure(
                                    IOException("Redirect response (${response.code}) missing Location header"),
                                )
                            }
                            redirectsFollowed += 1
                            if (redirectsFollowed > maxRedirects) {
                                return@withContext Result.failure(
                                    IOException("Exceeded maximum redirects ($maxRedirects)"),
                                )
                            }
                            currentUrl = resolveAndValidateRedirectUrl(currentHttpUrl, location).getOrElse { error ->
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
                } finally {
                    client.connectionPool.evictAll()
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

    /**
     * Validates authority-bearing `Location` values and rejects backslash authority-confusion
     * prefixes before delegating to [HttpUrl.resolve], preventing OkHttp from stripping empty `@`
     * userinfo or normalizing `\` into `/` prior to SSRF validation.
     */
    private fun resolveAndValidateRedirectUrl(
        currentHttpUrl: HttpUrl,
        location: String,
    ): Result<String> {
        if (location.startsWith("/\\") || location.startsWith("\\")) {
            return Result.failure(
                IllegalArgumentException("Redirect Location header contains backslash authority confusion"),
            )
        }
        if (location.startsWith("//")) {
            validateHopUrl("${currentHttpUrl.scheme}:$location").getOrElse { error ->
                return Result.failure(error)
            }
        } else if (EXPLICIT_SCHEME_PREFIX_REGEX.containsMatchIn(location)) {
            validateHopUrl(location).getOrElse { error ->
                return Result.failure(error)
            }
        }
        val resolvedNext = currentHttpUrl.resolve(location)
            ?: return Result.failure(
                IllegalArgumentException("Unresolvable redirect Location header"),
            )
        return validateHopUrl(resolvedNext.toString())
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
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        val afterScheme = trimmed.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (authorityEnd == -1) afterScheme else afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty() || authority.contains('@')) return null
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
            val snapshot = resolved.toList()
            for (address in snapshot) {
                if (!isPermittedAddress(hostname, address, allowTestLoopbackHost)) {
                    throw UnknownHostException(
                        "Blocked non-public IP address resolved for host '$hostname'",
                    )
                }
            }
            return snapshot
        }
    }

    internal class HopDnsPinState private constructor(
        val hostname: String,
        initialPinnedAddresses: Set<InetAddress>?,
    ) {
        @Volatile
        private var pinnedAddresses: Set<InetAddress>? = initialPinnedAddresses

        @Volatile
        private var invalidated: Boolean = false

        fun recordDnsAddresses(addresses: List<InetAddress>) {
            if (invalidated) return
            pinnedAddresses = addresses.toSet()
        }

        fun invalidate() {
            invalidated = true
            pinnedAddresses = null
        }

        fun isPinnedAndPermitted(
            address: InetAddress,
            allowTestLoopbackHost: Boolean,
        ): Boolean {
            if (invalidated) return false
            val pinned = pinnedAddresses ?: return false
            val addressBytes = address.address
            val matchesPinned = pinned.any { it.address.contentEquals(addressBytes) }
            return matchesPinned && isPermittedAddress(hostname, address, allowTestLoopbackHost)
        }

        companion object {
            fun forHost(
                host: String,
                allowTestLoopbackHost: Boolean,
            ): Result<HopDnsPinState> {
                val literalBytes = parseNumericIpLiteralBytes(host)
                if (literalBytes != null) {
                    val literalPublic = when (literalBytes.size) {
                        4 -> UrlSafetyValidator.isPublicIpv4(literalBytes)
                        16 -> UrlSafetyValidator.isPublicIpv6(literalBytes)
                        else -> false
                    }
                    val literalAddress = InetAddress.getByAddress(host, literalBytes)
                    if (!literalPublic || !isPermittedAddress(host, literalAddress, allowTestLoopbackHost)) {
                        return Result.failure(
                            UnknownHostException("Blocked non-public IP literal host '$host'"),
                        )
                    }
                    return Result.success(
                        HopDnsPinState(
                            hostname = host,
                            initialPinnedAddresses = setOf(literalAddress),
                        ),
                    )
                }
                return Result.success(
                    HopDnsPinState(
                        hostname = host,
                        initialPinnedAddresses = null,
                    ),
                )
            }
        }
    }

    internal class PinningEventListenerFactory(
        private val delegateFactory: EventListener.Factory,
        private val allowTestLoopbackHost: Boolean,
    ) : EventListener.Factory {
        override fun create(call: Call): EventListener = PinningEventListener(
            delegate = delegateFactory.create(call),
            allowTestLoopbackHost = allowTestLoopbackHost,
        )
    }

    private class PinningEventListener(
        private val delegate: EventListener,
        private val allowTestLoopbackHost: Boolean,
    ) : EventListener() {
        override fun callStart(call: Call) {
            delegate.callStart(call)
        }

        override fun proxySelectStart(call: Call, url: HttpUrl) {
            delegate.proxySelectStart(call, url)
        }

        override fun proxySelectEnd(call: Call, url: HttpUrl, proxies: List<Proxy>) {
            delegate.proxySelectEnd(call, url, proxies)
        }

        override fun dnsStart(call: Call, domainName: String) {
            delegate.dnsStart(call, domainName)
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            val pinState = call.request().tag(HopDnsPinState::class.java)
            if (pinState != null) {
                val allValid = domainName.equals(pinState.hostname, ignoreCase = true) &&
                    inetAddressList.isNotEmpty() &&
                    inetAddressList.all { isPermittedAddress(domainName, it, allowTestLoopbackHost) }
                if (allValid) {
                    pinState.recordDnsAddresses(inetAddressList)
                } else {
                    pinState.invalidate()
                }
            }
            delegate.dnsEnd(call, domainName, inetAddressList)
        }

        private fun requirePinnedDirectAddress(
            call: Call,
            address: InetAddress?,
            proxy: Proxy,
            action: String,
            cancelOnReject: Boolean,
        ) {
            val pinState = call.request().tag(HopDnsPinState::class.java)
            if (pinState == null ||
                proxy.type() != Proxy.Type.DIRECT ||
                address == null ||
                !pinState.isPinnedAndPermitted(address, allowTestLoopbackHost)
            ) {
                if (cancelOnReject) {
                    call.cancel()
                }
                throw IOException(
                    "Blocked $action to unpinned or non-public IP address for host '${call.request().url.host}'",
                )
            }
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            requirePinnedDirectAddress(
                call = call,
                address = inetSocketAddress.address,
                proxy = proxy,
                action = "socket connection",
                cancelOnReject = false,
            )
            delegate.connectStart(call, inetSocketAddress, proxy)
        }

        override fun secureConnectStart(call: Call) {
            delegate.secureConnectStart(call)
        }

        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            delegate.secureConnectEnd(call, handshake)
        }

        override fun connectEnd(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?,
        ) {
            delegate.connectEnd(call, inetSocketAddress, proxy, protocol)
        }

        override fun connectFailed(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?,
            ioe: IOException,
        ) {
            delegate.connectFailed(call, inetSocketAddress, proxy, protocol, ioe)
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            val route = connection.route()
            requirePinnedDirectAddress(
                call = call,
                address = route.socketAddress.address,
                proxy = route.proxy,
                action = "connection acquisition",
                cancelOnReject = true,
            )
            delegate.connectionAcquired(call, connection)
        }

        override fun connectionReleased(call: Call, connection: Connection) {
            delegate.connectionReleased(call, connection)
        }

        override fun requestHeadersStart(call: Call) {
            delegate.requestHeadersStart(call)
        }

        override fun requestHeadersEnd(call: Call, request: Request) {
            delegate.requestHeadersEnd(call, request)
        }

        override fun requestBodyStart(call: Call) {
            delegate.requestBodyStart(call)
        }

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            delegate.requestBodyEnd(call, byteCount)
        }

        override fun requestFailed(call: Call, ioe: IOException) {
            delegate.requestFailed(call, ioe)
        }

        override fun responseHeadersStart(call: Call) {
            delegate.responseHeadersStart(call)
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            delegate.responseHeadersEnd(call, response)
        }

        override fun responseBodyStart(call: Call) {
            delegate.responseBodyStart(call)
        }

        override fun responseBodyEnd(call: Call, byteCount: Long) {
            delegate.responseBodyEnd(call, byteCount)
        }

        override fun responseFailed(call: Call, ioe: IOException) {
            delegate.responseFailed(call, ioe)
        }

        override fun callEnd(call: Call) {
            delegate.callEnd(call)
        }

        override fun callFailed(call: Call, ioe: IOException) {
            delegate.callFailed(call, ioe)
        }

        override fun canceled(call: Call) {
            delegate.canceled(call)
        }

        override fun satisfactionFailure(call: Call, response: Response) {
            delegate.satisfactionFailure(call, response)
        }

        override fun cacheHit(call: Call, response: Response) {
            delegate.cacheHit(call, response)
        }

        override fun cacheMiss(call: Call) {
            delegate.cacheMiss(call)
        }

        override fun cacheConditionalHit(call: Call, response: Response) {
            delegate.cacheConditionalHit(call, response)
        }
    }

    companion object {
        const val DEFAULT_MAX_REDIRECTS = 3
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val READ_TIMEOUT_SECONDS = 15L
        private const val USER_AGENT = "CinchRT/1.0 (Android)"
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val EXPLICIT_SCHEME_PREFIX_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

        fun defaultBaseClient(): OkHttpClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .cache(null)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        internal fun isPermittedAddress(
            hostname: String,
            address: InetAddress,
            allowTestLoopbackHost: Boolean,
        ): Boolean {
            if (allowTestLoopbackHost &&
                hostname.equals("localhost", ignoreCase = true) &&
                address.isLoopbackAddress
            ) {
                return true
            }
            return isPublicUnicastAddress(address)
        }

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

        private fun parseNumericIpLiteralBytes(host: String): ByteArray? {
            if (host.contains(':')) {
                return parseIpv6LiteralBytes(host)
            }
            val parts = host.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val octet = parseCanonicalDecimalOctet(parts[i]) ?: return null
                bytes[i] = octet.toByte()
            }
            return bytes
        }

        private fun parseCanonicalDecimalOctet(label: String): Int? {
            if (label.isEmpty() || !label.all { it in '0'..'9' }) return null
            if (label.length > 1 && label.startsWith('0')) return null
            val value = label.toIntOrNull() ?: return null
            return if (value in 0..255) value else null
        }

        private fun parseIpv6LiteralBytes(literal: String): ByteArray? {
            if (literal.isEmpty() || literal.contains(":::")) return null
            val doubleColonIdx = literal.indexOf("::")
            if (doubleColonIdx != -1 && literal.indexOf("::", doubleColonIdx + 2) != -1) {
                return null
            }

            val leftGroups: List<Int>
            val rightGroups: List<Int>
            if (doubleColonIdx == -1) {
                leftGroups = parseIpv6Segment(literal, allowIpv4Suffix = true) ?: return null
                if (leftGroups.size != 8) return null
                rightGroups = emptyList()
            } else {
                val leftPart = literal.substring(0, doubleColonIdx)
                val rightPart = literal.substring(doubleColonIdx + 2)
                leftGroups = if (leftPart.isEmpty()) {
                    emptyList()
                } else {
                    parseIpv6Segment(leftPart, allowIpv4Suffix = false) ?: return null
                }
                rightGroups = if (rightPart.isEmpty()) {
                    emptyList()
                } else {
                    parseIpv6Segment(rightPart, allowIpv4Suffix = true) ?: return null
                }
                if (leftGroups.size + rightGroups.size >= 8) return null
            }

            val result = ByteArray(16)
            var groupIndex = 0
            for (g in leftGroups) {
                result[groupIndex * 2] = ((g ushr 8) and 0xFF).toByte()
                result[groupIndex * 2 + 1] = (g and 0xFF).toByte()
                groupIndex++
            }
            val zeroGroups = 8 - leftGroups.size - rightGroups.size
            groupIndex += zeroGroups
            for (g in rightGroups) {
                result[groupIndex * 2] = ((g ushr 8) and 0xFF).toByte()
                result[groupIndex * 2 + 1] = (g and 0xFF).toByte()
                groupIndex++
            }
            return result
        }

        private fun parseIpv6Segment(segment: String, allowIpv4Suffix: Boolean): List<Int>? {
            if (segment.startsWith(':') || segment.endsWith(':')) return null
            val parts = segment.split(':')
            val groups = ArrayList<Int>(parts.size + 1)
            for (index in parts.indices) {
                val part = parts[index]
                if (part.isEmpty()) return null
                if (part.contains('.')) {
                    if (!allowIpv4Suffix || index != parts.lastIndex) return null
                    val ipv4Parts = part.split('.')
                    if (ipv4Parts.size != 4) return null
                    val octets = IntArray(4)
                    for (i in 0 until 4) {
                        octets[i] = parseCanonicalDecimalOctet(ipv4Parts[i]) ?: return null
                    }
                    groups.add((octets[0] shl 8) or octets[1])
                    groups.add((octets[2] shl 8) or octets[3])
                } else {
                    if (part.length > 4 || !part.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                        return null
                    }
                    val value = part.toIntOrNull(16) ?: return null
                    groups.add(value)
                }
            }
            return groups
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
