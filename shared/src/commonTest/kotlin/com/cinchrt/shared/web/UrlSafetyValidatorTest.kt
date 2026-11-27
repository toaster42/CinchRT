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
    fun rejectsPrivateReservedAndMalformedIpv6AddressesAndAcceptsPublicIpv6() {
        val blockedIpv6Urls = listOf(
            "https://[::]/",
            "https://[::1]/",
            "https://[0:0:0:0:0:0:0:1]/",
            "https://[fc00::1]/",
            "https://[fd12:3456:789a::1]/",
            "https://[fe80::1]/",
            "https://[febf::1]/",
            "https://[fe80::1%eth0]/",
            "https://[ff02::1]/",
            "https://[::ffff:127.0.0.1]/",
            "https://[::ffff:10.0.0.1]/",
            "https://[::ffff:169.254.169.254]/",
            "https://[::ffff:7f00:1]/",
            "https://[::127.0.0.1]/",
            "https://[::10.0.0.1]/",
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

        assertTrue(UrlSafetyValidator.validateHttpsUrl("https://[::ffff:8.8.8.8]/").isSuccess)
    }

    @Test
    fun publicIpHelpersValidateRawByteArraysSafely() {
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(127, 0, 0)))
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(127, 0, 0, 1)))
        assertFalse(UrlSafetyValidator.isPublicIpv4(byteArrayOf(10, 0, 0, 1)))
        assertTrue(UrlSafetyValidator.isPublicIpv4(byteArrayOf(8, 8, 4, 4)))

        assertFalse(UrlSafetyValidator.isPublicIpv6(ByteArray(15)))
        val loopbackV6 = ByteArray(16).apply { this[15] = 1 }
        assertFalse(UrlSafetyValidator.isPublicIpv6(loopbackV6))
        val ulaV6 = ByteArray(16).apply { this[0] = 0xfd.toByte() }
        assertFalse(UrlSafetyValidator.isPublicIpv6(ulaV6))
        val publicV6 = ByteArray(16).apply {
            this[0] = 0x26
            this[1] = 0x06
            this[15] = 0x11
        }
        assertTrue(UrlSafetyValidator.isPublicIpv6(publicV6))
    }
}
