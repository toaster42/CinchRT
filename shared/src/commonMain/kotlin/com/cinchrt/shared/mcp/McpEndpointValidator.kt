package com.cinchrt.shared.mcp

import com.cinchrt.shared.web.UrlSafetyValidator

/**
 * Validated MCP HTTP(S) endpoint metadata produced by [McpEndpointValidator].
 */
data class ValidatedMcpEndpoint(
    val normalizedUrl: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val isLocalhost: Boolean
)

/**
 * SSRF-hardened endpoint validator for MCP HTTP and Legacy SSE servers.
 *
 * By default (`allowLocalhostHttp = false`), only public `https://` URLs validated by
 * [UrlSafetyValidator.validateHttpsUrl] are permitted. When `allowLocalhostHttp = true`,
 * `http://` is additionally permitted strictly for exact loopback hosts (`127.0.0.1`,
 * `localhost`, `[::1]`) with an explicit port in `1..65535`.
 */
object McpEndpointValidator {

    private const val HTTP_SCHEME = "http"
    private const val HTTPS_SCHEME = "https"
    private const val DEFAULT_HTTPS_PORT = 443

    fun validate(rawUrl: String, allowLocalhostHttp: Boolean): Result<ValidatedMcpEndpoint> {
        if (!allowLocalhostHttp) {
            return validateExternalHttps(rawUrl)
        }

        return runCatching {
            for (ch in rawUrl) {
                if (ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F) {
                    throw IllegalArgumentException("URL contains NUL or ASCII control characters")
                }
            }

            val trimmed = rawUrl.trim()
            require(trimmed.isNotEmpty()) { "URL must not be blank" }
            require(trimmed.none { it.isWhitespace() }) { "URL must not contain whitespace" }

            if (trimmed.startsWith("https://", ignoreCase = true)) {
                return validateExternalHttps(rawUrl)
            }

            require(trimmed.startsWith("http://", ignoreCase = true)) {
                "Only https:// or opt-in localhost http:// URLs are allowed"
            }

            val afterScheme = trimmed.substring(7)
            val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
            val authority = if (authorityEnd == -1) afterScheme else afterScheme.substring(0, authorityEnd)
            val suffix = if (authorityEnd == -1) "" else afterScheme.substring(authorityEnd)

            require(authority.isNotEmpty()) { "URL authority must not be empty" }
            require(!authority.contains('@')) { "URL must not contain embedded credentials" }
            require(!authority.contains('\\')) { "URL authority must not contain backslashes" }
            require(!authority.contains('%')) { "URL authority must not contain '%' or IPv6 zone IDs" }

            if (authority.startsWith('[')) {
                validateLoopbackIpv6Authority(authority, suffix)
            } else {
                validateLoopbackHostOrIpv4Authority(authority, suffix)
            }
        }
    }

    /**
     * Returns true iff [base] and [target] share the exact same scheme, case-insensitive host, and port.
     */
    fun isSameOrigin(base: ValidatedMcpEndpoint, target: ValidatedMcpEndpoint): Boolean =
        base.scheme.equals(target.scheme, ignoreCase = true) &&
            base.host.equals(target.host, ignoreCase = true) &&
            base.port == target.port

    private fun validateExternalHttps(rawUrl: String): Result<ValidatedMcpEndpoint> =
        UrlSafetyValidator.validateHttpsUrl(rawUrl).map { validated ->
            ValidatedMcpEndpoint(
                normalizedUrl = validated.normalizedUrl,
                scheme = HTTPS_SCHEME,
                host = validated.host,
                port = validated.port ?: DEFAULT_HTTPS_PORT,
                isLocalhost = false
            )
        }

    private fun validateLoopbackIpv6Authority(
        authority: String,
        suffix: String
    ): ValidatedMcpEndpoint {
        val closeIdx = authority.indexOf(']')
        require(closeIdx != -1) { "Malformed IPv6 authority: missing closing ']'" }

        val rawHost = authority.substring(1, closeIdx)
        require(rawHost.equals("::1", ignoreCase = true)) {
            "Localhost HTTP opt-in only permits loopback host [::1]"
        }

        val port = parseRequiredPort(authority.substring(closeIdx + 1))
        return ValidatedMcpEndpoint(
            normalizedUrl = "http://[::1]:$port$suffix",
            scheme = HTTP_SCHEME,
            host = "::1",
            port = port,
            isLocalhost = true
        )
    }

    private fun validateLoopbackHostOrIpv4Authority(
        authority: String,
        suffix: String
    ): ValidatedMcpEndpoint {
        require(!authority.contains('[') && !authority.contains(']')) {
            "Malformed brackets in URL authority"
        }

        val firstColon = authority.indexOf(':')
        val lastColon = authority.lastIndexOf(':')
        require(firstColon != -1 && firstColon == lastColon) {
            "Localhost HTTP URLs require an explicit port"
        }

        val rawHost = authority.substring(0, firstColon)
        val normalizedHost = rawHost.lowercase()
        require(normalizedHost == "127.0.0.1" || normalizedHost == "localhost") {
            "Localhost HTTP opt-in only permits 127.0.0.1, localhost, or [::1]"
        }

        val port = parseRequiredPort(authority.substring(firstColon))
        return ValidatedMcpEndpoint(
            normalizedUrl = "http://$normalizedHost:$port$suffix",
            scheme = HTTP_SCHEME,
            host = normalizedHost,
            port = port,
            isLocalhost = true
        )
    }

    private fun parseRequiredPort(portSuffix: String): Int {
        require(portSuffix.startsWith(':')) {
            "Localhost HTTP URLs require an explicit port"
        }
        val digits = portSuffix.substring(1)
        require(digits.isNotEmpty() && digits.all { it in '0'..'9' }) {
            "Invalid port '$digits'"
        }
        val port = digits.toIntOrNull()
            ?: throw IllegalArgumentException("Port out of range: '$digits'")
        require(port in 1..65535) { "Port must be in 1..65535 (got $port)" }
        return port
    }
}
