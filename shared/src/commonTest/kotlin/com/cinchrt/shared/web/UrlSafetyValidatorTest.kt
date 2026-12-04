package com.cinchrt.shared.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrlSafetyValidatorTest {

    @Test
    fun acceptsValidPublicHttpsUrlsAndNormalizesSchemeAndHost() {
        val basic = UrlSafetyValidator.validateHttpsUrl("HTTPS://Developer.Android.COM/guide/components?q=1#top")
            .getOrThrow()
        assertEquals("https://developer.android.com/guide/components?q=1#top", basic.normalizedUrl)
        assertEquals("developer.android.com", basic.host)
        assertNull(basic.port)

        val withPort = UrlSafetyValidator.validateHttpsUrl("https://kotlinlang.org:8443/docs/")
            .getOrThrow()
        assertEquals("https://kotlinlang.org:8443/docs/", withPort.normalizedUrl)
        assertEquals("kotlinlang.org", withPort.host)
        assertEquals(8443, withPort.port)

        val trailingDot = UrlSafetyValidator.validateHttpsUrl("https://example.com./path")
            .getOrThrow()
        assertEquals("https://example.com/path", trailingDot.normalizedUrl)
        assertEquals("example.com", trailingDot.host)
    }

    @Test
    fun rejectsBlankControlCharsWhitespaceAndNonHttpsSchemes() {
        val rejected = listOf(
            "",
            "   ",
            "https://example.com/\u0000path",
            "https://example.com/\npath",
            "https://example.com/\tpath",
            "https://example.com/\u007fpath",
            "https://example.com/hello world",
            "https://example .com/path",
            "http://example.com",
            "file:///etc/passwd",
            "ftp://example.com/file",
            "javascript:alert(1)",
            "data:text/html,<h1>hi</h1>",
            "ext::sh -c id",
            "example.com/path"
        )
        for (url in rejected) {
            assertTrue(
                UrlSafetyValidator.validateHttpsUrl(url).isFailure,
                "Expected rejection for: '$url'"
            )
        }
    }

    @Test
    fun rejectsCredentialsBackslashAuthorityInvalidPortsAndReservedHostnames() {
        val rejected = listOf(
            "https://user:pass@example.com/",
            "https://user@example.com/",
            "https://@example.com/",
            "https://example.com\\@127.0.0.1/",
            "https://127.0.0.1\\",
            "https://example.com:0/",
            "https://example.com:65536/",
            "https://example.com:abc/",
            "https://example.com:/",
            "https:///",
            "https://localhost/",
            "https://localhost./",
            "https://LOCALHOST:8443/",
            "https://sub.localhost/",
            "https://myprinter.local/",
            "https://myprinter.local./",
            "https://metadata.google.internal/computeMetadata/v1/",
            "https://router.home.arpa/",
            "https://ip6-localhost/",
            "https://localdomain/",
            "https://host.localdomain/"
        )
        for (url in rejected) {
            assertTrue(
                UrlSafetyValidator.validateHttpsUrl(url).isFailure,
                "Expected rejection for: '$url'"
            )
        }
    }

    @Test
    fun rejectsPrivateLoopbackReservedAndObfuscatedIpv4Addresses() {
        val blockedIpv4Urls = listOf(
            "https://0.0.0.0/",
            "https://0.1.2.3/",
            "https://10.0.0.1/",
            "https://10.255.255.254/",
            "https://100.64.0.1/",
            "https://100.127.255.254/",
            "https://127.0.0.1/",
            "https://127.0.0.1./",
            "https://127.255.0.1:8443/",
            "https://169.254.169.254/latest/meta-data/",
            "https://169.254.0.1/",
            "https://172.16.0.1/",
            "https://172.31.255.254/",
            "https://192.0.0.1/",
            "https://192.0.2.1/",
            "https://192.88.99.1/",
            "https://192.88.99.254/",
            "https://192.168.1.1/",
            "https://198.18.0.1/",
            "https://198.19.255.254/",
            "https://198.51.100.1/",
            "https://203.0.113.1/",
            "https://224.0.0.1/",
            "https://240.0.0.1/",
            "https://255.255.255.255/",
            // Non-canonical numeric/hex/octal obfuscations
            "https://2130706433/",
            "https://0x7f000001/",
            "https://0177.0.0.1/",
            "https://127.0.0.01/",
            "https://0x7f.0.0.1/",
            "https://127.1/",
            "https://127.0.1/",
            "https://256.0.0.1/"
        )
        for (url in blockedIpv4Urls) {
            assertTrue(
                UrlSafetyValidator.validateHttpsUrl(url).isFailure,
                "Expected rejection for IPv4 URL: '$url'"
            )
        }
    }

    @Test
    fun acceptsPublicIpv4AddressesIncludingCidrBoundaries() {
        val publicIpv4Urls = listOf(
            "https://8.8.8.8/dns-query",
            "https://1.1.1.1/",
            "https://100.63.255.255/",
            "https://100.128.0.1/",
            "https://172.15.255.255/",
            "https://172.32.0.1/",
            "https://192.88.98.1/",
            "https://192.88.100.1/",
            "https://198.20.0.1/"
        )
        for (url in publicIpv4Urls) {
            assertTrue(
                UrlSafetyValidator.validateHttpsUrl(url).isSuccess,
                "Expected acceptance for public IPv4 URL: '$url'"
            )
        }
    }

    @Test
    fun rejectsNonGlobalSpecialPurposeAndMalformedIpv6AddressesAndAcceptsGlobalUnicastIpv6() {
        val blockedIpv6Urls = listOf(
            // Unspecified, loopback, ULA, link-local, site-local, multicast
            "https://[::]/",
            "https://[::1]/",
            "https://[0:0:0:0:0:0:0:1]/",
            "https://[fc00::1]/",
            "https://[fd12:3456:789a::1]/",
            "https://[fe80::1]/",
            "https://[febf::1]/",
            "https://[fe80::1%eth0]/",
            "https://[fec0::1]/",
            "https://[ff02::1]/",
            // IPv4-mapped (::ffff:0:0/96) and deprecated IPv4-compatible (::/96) — even with public IPv4
            "https://[::ffff:127.0.0.1]/",
            "https://[::ffff:10.0.0.1]/",
            "https://[::ffff:169.254.169.254]/",
            "https://[::ffff:7f00:1]/",
            "https://[::ffff:8.8.8.8]/",
            "https://[::127.0.0.1]/",
            "https://[::10.0.0.1]/",
            "https://[::8.8.8.8]/",
            // NAT64 and discard-only
            "https://[64:ff9b::8.8.8.8]/",
            "https://[64:ff9b:1::1]/",
            "https://[100::1]/",
            // Non-2000::/3 prefixes (unallocated / reserved / SRv6)
            "https://[1fff::1]/",
            "https://[4000::1]/",
            "https://[5f00::1]/",
            "https://[8000::1]/",
            // Special-purpose / documentation / transition ranges within 2000::/3
            "https://[2001::1]/",
            "https://[2001:2::1]/",
            "https://[2001:3::1]/",
            "https://[2001:4:112::1]/",
            "https://[2001:10::1]/",
            "https://[2001:1f:ffff::1]/",
            "https://[2001:20::1]/",
            "https://[2001:2f:ffff::1]/",
            "https://[2001:db8::1]/",
            "https://[2001:0db8:85a3::8a2e:0370:7334]/",
            "https://[2002:c000:0201::1]/",
            "https://[3fff::1]/",
            "https://[3fff:0fff::1]/",
            // Malformed IPv6 literals
            "https://[::1/",
            "https://[1::2::3]/",
            "https://[::1]:/",
            "https://2001:4860:4860::8888/"
        )
        for (url in blockedIpv6Urls) {
            assertTrue(
                UrlSafetyValidator.validateHttpsUrl(url).isFailure,
                "Expected rejection for IPv6 URL: '$url'"
            )
        }

        val publicIpv6 = UrlSafetyValidator.validateHttpsUrl("https://[2606:4700:4700::1111]:443/query")
            .getOrThrow()
        assertEquals("https://[2606:4700:4700::1111]:443/query", publicIpv6.normalizedUrl)
        assertEquals("2606:4700:4700::1111", publicIpv6.host)
        assertEquals(443, publicIpv6.port)

        val acceptedPublicIpv6Urls = listOf(
            "https://[2001:4860:4860::8888]/",
            "https://[2001:2:1::1]/",
            "https://[2001:4:113::1]/",
            "https://[2001:30::1]/",
            "https://[3fff:1000::1]/"
        )
        for (url in acceptedPublicIpv6Urls) {
            assertTrue(
                UrlSafetyValidator.validateHttpsUrl(url).isSuccess,
                "Expected acceptance for global unicast IPv6 URL: '$url'"
            )
        }
    }

    @Test
    fun publicIpHelpersValidateRawByteArraysSafely() {
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(127, 0, 0)))
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(127, 0, 0, 1)))
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(10, 0, 0, 1)))
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(192.toByte(), 88, 99, 1)))
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(192.toByte(), 88, 99, 254.toByte())))
        assertTrue(UrlSafetyValidator.isPublicIpv4(byteArrayOf(192.toByte(), 88, 98, 1)))
        assertTrue(UrlSafetyValidator.isPublicIpv4(byteArrayOf(192.toByte(), 88, 100, 1)))
        assertTrue(UrlSafetyValidator.isPublicIpv4(byteArrayOf(8, 8, 4, 4)))

        assertFalse(UrlSafetyValidator.isPublicIpv6(ByteArray(15)))

        val nonPublicV6Addresses = listOf(
            ipv6Bytes(),                                                   // ::/128
            ipv6Bytes(g7 = 1),                                             // ::1/128
            ipv6Bytes(g6 = 0x0808, g7 = 0x0808),                           // ::8.8.8.8 (::/96)
            ipv6Bytes(g5 = 0xFFFF, g6 = 0x0808, g7 = 0x0808),              // ::ffff:8.8.8.8
            ipv6Bytes(g0 = 0x0064, g1 = 0xFF9B, g6 = 0x0808, g7 = 0x0808), // 64:ff9b::8.8.8.8
            ipv6Bytes(g0 = 0x0064, g1 = 0xFF9B, g2 = 0x0001, g7 = 1),      // 64:ff9b:1::1
            ipv6Bytes(g0 = 0x0100, g7 = 1),                                // 100::1
            ipv6Bytes(g0 = 0x1FFF, g7 = 1),                                // 1fff::1
            ipv6Bytes(g0 = 0x2001, g1 = 0x0000, g7 = 1),                   // 2001::/32 (Teredo)
            ipv6Bytes(g0 = 0x2001, g1 = 0x0002, g2 = 0x0000, g7 = 1),      // 2001:2::/48 (Benchmarking)
            ipv6Bytes(g0 = 0x2001, g1 = 0x0003, g7 = 1),                   // 2001:3::/32 (AMT)
            ipv6Bytes(g0 = 0x2001, g1 = 0x0004, g2 = 0x0112, g7 = 1),      // 2001:4:112::/48 (AS112-v6)
            ipv6Bytes(g0 = 0x2001, g1 = 0x0010, g7 = 1),                   // 2001:10::/28 (ORCHID)
            ipv6Bytes(g0 = 0x2001, g1 = 0x001F, g2 = 0xFFFF, g7 = 1),      // 2001:10::/28 upper boundary
            ipv6Bytes(g0 = 0x2001, g1 = 0x0020, g7 = 1),                   // 2001:20::/28 (ORCHIDv2)
            ipv6Bytes(g0 = 0x2001, g1 = 0x002F, g2 = 0xFFFF, g7 = 1),      // 2001:20::/28 upper boundary
            ipv6Bytes(g0 = 0x2001, g1 = 0x0DB8, g7 = 1),                   // 2001:db8::/32 (Documentation)
            ipv6Bytes(g0 = 0x2002, g1 = 0xC000, g2 = 0x0201, g7 = 1),      // 2002::/16 (6to4)
            ipv6Bytes(g0 = 0x3FFF, g1 = 0x0000, g7 = 1),                   // 3fff::/20 (Documentation)
            ipv6Bytes(g0 = 0x3FFF, g1 = 0x0FFF, g7 = 1),                   // 3fff::/20 upper boundary
            ipv6Bytes(g0 = 0x4000, g7 = 1),                                // 4000::1
            ipv6Bytes(g0 = 0x5F00, g7 = 1),                                // 5f00::/16 (SRv6)
            ipv6Bytes(g0 = 0x8000, g7 = 1),                                // 8000::1
            ipv6Bytes(g0 = 0xFD00, g7 = 1),                                // fc00::/7 (ULA)
            ipv6Bytes(g0 = 0xFE80, g7 = 1),                                // fe80::/10 (link-local)
            ipv6Bytes(g0 = 0xFEC0, g7 = 1),                                // fec0::/10 (site-local)
            ipv6Bytes(g0 = 0xFF02, g7 = 1)                                 // ff00::/8 (multicast)
        )
        for (addr in nonPublicV6Addresses) {
            assertFalse(
                UrlSafetyValidator.isPublicIpv6(addr),
                "Expected isPublicIpv6=false for ${addr.joinToString(":") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }}"
            )
        }

        val publicV6Addresses = listOf(
            ipv6Bytes(g0 = 0x2001, g1 = 0x4860, g2 = 0x4860, g7 = 0x8888), // 2001:4860:4860::8888
            ipv6Bytes(g0 = 0x2001, g1 = 0x0002, g2 = 0x0001, g7 = 1),      // 2001:2:1::1
            ipv6Bytes(g0 = 0x2001, g1 = 0x0004, g2 = 0x0113, g7 = 1),      // 2001:4:113::1
            ipv6Bytes(g0 = 0x2001, g1 = 0x0030, g7 = 1),                   // 2001:30::1
            ipv6Bytes(g0 = 0x2606, g1 = 0x4700, g2 = 0x4700, g7 = 0x1111), // 2606:4700:4700::1111
            ipv6Bytes(g0 = 0x3FFF, g1 = 0x1000, g7 = 1)                    // 3fff:1000::1 (outside 3fff::/20)
        )
        for (addr in publicV6Addresses) {
            assertTrue(
                UrlSafetyValidator.isPublicIpv6(addr),
                "Expected isPublicIpv6=true for ${addr.joinToString(":") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }}"
            )
        }
    }

    private fun ipv6Bytes(
        g0: Int = 0,
        g1: Int = 0,
        g2: Int = 0,
        g3: Int = 0,
        g4: Int = 0,
        g5: Int = 0,
        g6: Int = 0,
        g7: Int = 0
    ): ByteArray {
        val groups = intArrayOf(g0, g1, g2, g3, g4, g5, g6, g7)
        return ByteArray(16).apply {
            for (i in groups.indices) {
                this[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
                this[i * 2 + 1] = (groups[i] and 0xFF).toByte()
            }
        }
    }
}
