package com.cinchrt.shared.web

/**
 * Validated and normalized HTTPS URL produced by [UrlSafetyValidator].
 */
data class ValidatedHttpsUrl(
    val normalizedUrl: String,
    val host: String,
    val port: Int?
)

/**
 * Pure-Kotlin SSRF-hardened validator for HTTPS URLs and resolved IPv4/IPv6 addresses.
 *
 * Enforces an explicit **Global Unicast Only** IP address policy aligned with the IANA
 * IPv4 and IPv6 Special-Purpose Address Registries (RFC 6890, RFC 7526, RFC 9637): only
 * globally routable public unicast IPv4/IPv6 addresses are permitted. All private, loopback,
 * link-local, carrier-grade NAT, NAT64, discard-only, benchmarking, documentation, multicast,
 * transition/tunneling (`2001::/32`, `2002::/16`, `192.88.99.0/24`), IPv4-mapped/compatible
 * (`::ffff:0:0/96`, `::/96`), and non-`2000::/3` IPv6 addresses are rejected.
 */
object UrlSafetyValidator {

    private val RESERVED_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".internal",
        ".home.arpa",
        ".ip6-localhost",
        ".localdomain"
    )

    private val RESERVED_EXACT_HOSTS = setOf(
        "localhost",
        "local",
        "internal",
        "home.arpa",
        "ip6-localhost",
        "localdomain"
    )

    /**
     * Validates [rawUrl] as an external HTTPS URL without credentials, control characters,
     * parser-confusion backslashes, reserved local hostnames, obfuscated numeric IPs, or
     * private/loopback/link-local/reserved IPv4/IPv6 literals.
     */
    fun validateHttpsUrl(rawUrl: String): Result<ValidatedHttpsUrl> = runCatching {
        for (ch in rawUrl) {
            if (ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F) {
                throw IllegalArgumentException("URL contains NUL or ASCII control characters")
            }
        }

        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "URL must not be blank" }
        require(trimmed.none { it.isWhitespace() }) { "URL must not contain whitespace" }
        require(trimmed.startsWith("https://", ignoreCase = true)) {
            "Only https:// URLs are allowed"
        }

        val afterScheme = trimmed.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (authorityEnd == -1) afterScheme else afterScheme.substring(0, authorityEnd)
        val suffix = if (authorityEnd == -1) "" else afterScheme.substring(authorityEnd)

        require(authority.isNotEmpty()) { "URL authority must not be empty" }
        require(!authority.contains('@')) { "URL must not contain embedded credentials" }
        require(!authority.contains('\\')) { "URL authority must not contain backslashes" }

        if (authority.startsWith('[')) {
            validateBracketedIpv6Authority(authority, suffix)
        } else {
            validateHostOrIpv4Authority(authority, suffix)
        }
    }

    private fun validateBracketedIpv6Authority(
        authority: String,
        suffix: String
    ): ValidatedHttpsUrl {
        val closeIdx = authority.indexOf(']')
        require(closeIdx != -1) { "Malformed IPv6 authority: missing closing ']'" }

        val rawHost = authority.substring(1, closeIdx)
        require(rawHost.isNotEmpty()) { "IPv6 host literal must not be empty" }
        require(!rawHost.contains('%')) { "IPv6 zone IDs are not allowed" }

        val remainder = authority.substring(closeIdx + 1)
        val port = parseOptionalPort(remainder)

        val ipv6Bytes = parseIpv6(rawHost)
            ?: throw IllegalArgumentException("Invalid IPv6 host literal: '$rawHost'")
        require(isPublicIpv6(ipv6Bytes)) {
            "IPv6 address '$rawHost' is private, loopback, link-local, or reserved"
        }

        val normalizedHost = rawHost.lowercase()
        val portPart = port?.let { ":$it" } ?: ""
        return ValidatedHttpsUrl(
            normalizedUrl = "https://[$normalizedHost]$portPart$suffix",
            host = normalizedHost,
            port = port
        )
    }

    private fun validateHostOrIpv4Authority(
        authority: String,
        suffix: String
    ): ValidatedHttpsUrl {
        require(!authority.contains('[') && !authority.contains(']')) {
            "Malformed brackets in URL authority"
        }

        val firstColon = authority.indexOf(':')
        val lastColon = authority.lastIndexOf(':')
        require(firstColon == lastColon) {
            "Multiple colons in non-bracketed URL authority"
        }

        val rawHost: String
        val port: Int?
        if (firstColon != -1) {
            rawHost = authority.substring(0, firstColon)
            port = parseOptionalPort(authority.substring(firstColon))
        } else {
            rawHost = authority
            port = null
        }

        require(rawHost.isNotEmpty()) { "URL host must not be empty" }
        require(!rawHost.contains('%')) { "URL host must not contain '%' or zone IDs" }
        require(rawHost.all { isValidHostChar(it) }) {
            "URL host contains unsupported characters"
        }
        require(!rawHost.startsWith('.') && !rawHost.contains("..")) {
            "URL host contains empty domain labels"
        }

        val host = rawHost.lowercase().trimEnd('.')
        require(host.isNotEmpty()) { "URL host must not be empty" }
        require(!isReservedHostname(host)) {
            "Reserved or local hostname '$host' is not allowed"
        }

        val labels = host.split('.')
        for (label in labels) {
            require(label.isNotEmpty()) { "URL host contains empty label" }
            require(!label.startsWith('-') && !label.endsWith('-')) {
                "URL host label '$label' must not start or end with '-'"
            }
        }

        if (labels.all { isNumericOrHexLabel(it) }) {
            require(labels.size == 4) {
                "Non-canonical numeric IPv4 host '$host' is not allowed"
            }
            val octets = ByteArray(4)
            for (i in 0 until 4) {
                val octet = parseCanonicalDecimalOctet(labels[i])
                    ?: throw IllegalArgumentException(
                        "Non-canonical or out-of-range IPv4 literal '$host' is not allowed"
                    )
                octets[i] = octet.toByte()
            }
            require(isPublicIpv4(octets)) {
                "IPv4 address '$host' is private, loopback, link-local, or reserved"
            }
        }

        val portPart = port?.let { ":$it" } ?: ""
        return ValidatedHttpsUrl(
            normalizedUrl = "https://$host$portPart$suffix",
            host = host,
            port = port
        )
    }

    /**
     * Returns true iff [bytes] is a 4-byte globally routable public unicast IPv4 address
     * under the **Global Unicast Only** policy (IANA IPv4 Special-Purpose Address Registry,
     * RFC 6890 / RFC 7526).
     *
     * Rejects `0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16`,
     * `172.16.0.0/12`, `192.0.0.0/24`, `192.0.2.0/24`, `192.88.99.0/24`, `192.168.0.0/16`,
     * `198.18.0.0/15`, `198.51.100.0/24`, `203.0.113.0/24`, and `>= 224.0.0.0`.
     */
    fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF

        return when {
            b0 == 0 -> false                                    // 0.0.0.0/8 ("this" network)
            b0 == 10 -> false                                   // 10.0.0.0/8 (RFC 1918)
            b0 == 100 && b1 in 64..127 -> false                 // 100.64.0.0/10 (CGNAT)
            b0 == 127 -> false                                  // 127.0.0.0/8 (loopback)
            b0 == 169 && b1 == 254 -> false                     // 169.254.0.0/16 (link-local / metadata)
            b0 == 172 && b1 in 16..31 -> false                  // 172.16.0.0/12 (RFC 1918)
            b0 == 192 && b1 == 0 && b2 == 0 -> false            // 192.0.0.0/24 (IETF protocol)
            b0 == 192 && b1 == 0 && b2 == 2 -> false            // 192.0.2.0/24 (TEST-NET-1)
            b0 == 192 && b1 == 88 && b2 == 99 -> false          // 192.88.99.0/24 (deprecated 6to4 relay anycast, RFC 7526)
            b0 == 192 && b1 == 168 -> false                     // 192.168.0.0/16 (RFC 1918)
            b0 == 198 && (b1 == 18 || b1 == 19) -> false        // 198.18.0.0/15 (benchmarking)
            b0 == 198 && b1 == 51 && b2 == 100 -> false         // 198.51.100.0/24 (TEST-NET-2)
            b0 == 203 && b1 == 0 && b2 == 113 -> false          // 203.0.113.0/24 (TEST-NET-3)
            b0 >= 224 -> false                                  // 224.0.0.0+ (multicast/reserved/broadcast)
            else -> true
        }
    }

    /**
     * Returns true iff [bytes] is a 16-byte globally routable public unicast IPv6 address
     * under the **Global Unicast Only** policy (IANA IPv6 Special-Purpose Address Registry,
     * RFC 6890 / RFC 9637).
     *
     * Requires `bytes` to reside in `2000::/3` (strictly rejecting `::/128`, `::1/128`,
     * `::/96`, `::ffff:0:0/96`, `64:ff9b::/96`, `64:ff9b:1::/48`, `100::/64`, `5f00::/16`,
     * `fc00::/7`, `fe80::/10`, `fec0::/10`, `ff00::/8`, and all unallocated/reserved space)
     * and additionally excludes non-globally-reachable sub-ranges within `2000::/3`:
     * `2001::/32`, `2001:2::/48`, `2001:3::/32`, `2001:4:112::/48`, `2001:10::/28`,
     * `2001:20::/28`, `2001:db8::/32`, `2002::/16`, and `3fff::/20`.
     */
    fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false

        val b0 = bytes[0].toInt() and 0xFF
        // Strictly enforce 2000::/3 global unicast (rejects ::/128, ::1/128, ::/96,
        // ::ffff:0:0/96, 64:ff9b::/96, 64:ff9b:1::/48, 100::/64, 5f00::/16, fc00::/7,
        // fe80::/10, fec0::/10, ff00::/8, and all unallocated/reserved prefixes).
        if ((b0 and 0xE0) != 0x20) return false

        val g0 = (b0 shl 8) or (bytes[1].toInt() and 0xFF)
        val g1 = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        val g2 = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)

        return when {
            g0 == 0x2001 && g1 == 0x0000 -> false                      // 2001::/32 (Teredo)
            g0 == 0x2001 && g1 == 0x0002 && g2 == 0x0000 -> false      // 2001:2::/48 (Benchmarking)
            g0 == 0x2001 && g1 == 0x0003 -> false                      // 2001:3::/32 (AMT)
            g0 == 0x2001 && g1 == 0x0004 && g2 == 0x0112 -> false      // 2001:4:112::/48 (AS112-v6)
            g0 == 0x2001 && (g1 and 0xFFF0) == 0x0010 -> false         // 2001:10::/28 (ORCHID)
            g0 == 0x2001 && (g1 and 0xFFF0) == 0x0020 -> false         // 2001:20::/28 (ORCHIDv2)
            g0 == 0x2001 && g1 == 0x0DB8 -> false                      // 2001:db8::/32 (Documentation)
            g0 == 0x2002 -> false                                      // 2002::/16 (6to4)
            g0 == 0x3FFF && (g1 and 0xF000) == 0x0000 -> false         // 3fff::/20 (Documentation, RFC 9637)
            g0 == 0x5F00 -> false                                      // 5f00::/16 (SRv6 SIDs)
            else -> true
        }
    }

    private fun parseOptionalPort(portSuffix: String): Int? {
        if (portSuffix.isEmpty()) return null
        require(portSuffix.startsWith(':')) { "Unexpected characters after host: '$portSuffix'" }
        val digits = portSuffix.substring(1)
        require(digits.isNotEmpty() && digits.all { it in '0'..'9' }) {
            "Invalid port '$digits'"
        }
        val port = digits.toIntOrNull()
            ?: throw IllegalArgumentException("Port out of range: '$digits'")
        require(port in 1..65535) { "Port must be in 1..65535 (got $port)" }
        return port
    }

    private fun isValidHostChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '.'

    private fun isReservedHostname(host: String): Boolean {
        if (host in RESERVED_EXACT_HOSTS) return true
        return RESERVED_SUFFIXES.any { host.endsWith(it) }
    }

    private fun isNumericOrHexLabel(label: String): Boolean {
        if (label.isEmpty()) return false
        if (label.all { it in '0'..'9' }) return true
        return label.startsWith("0x") && label.length > 2 &&
            label.substring(2).all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun parseCanonicalDecimalOctet(label: String): Int? {
        if (label.isEmpty() || !label.all { it in '0'..'9' }) return null
        if (label.length > 1 && label.startsWith('0')) return null
        val value = label.toIntOrNull() ?: return null
        return if (value in 0..255) value else null
    }

    private fun parseIpv6(literal: String): ByteArray? {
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
                if (part.length > 4 || !part.all { isHexChar(it) }) return null
                val value = part.toIntOrNull(16) ?: return null
                groups.add(value)
            }
        }
        return groups
    }

    private fun isHexChar(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
}
