package com.cinchrt.shared.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McpEndpointValidatorTest {

    @Test
    fun remoteModeAcceptsPublicHttpsAndRejectsHttpCredentialsPrivateIpsAndLocalhost() {
        val ok = McpEndpointValidator.validate("HTTPS://MCP.Example.com/v1/sse", allowLocalhostHttp = false)
            .getOrThrow()
        assertEquals("https://mcp.example.com/v1/sse", ok.normalizedUrl)
        assertEquals("https", ok.scheme)
        assertEquals("mcp.example.com", ok.host)
        assertEquals(443, ok.port)
        assertFalse(ok.isLocalhost)

        val withPort = McpEndpointValidator.validate("https://api.github.com:8443/mcp", allowLocalhostHttp = false)
            .getOrThrow()
        assertEquals(8443, withPort.port)
        assertFalse(withPort.isLocalhost)

        val blocked = listOf(
            "http://mcp.example.com/v1",
            "http://127.0.0.1:8080/mcp",
            "http://localhost:3000/mcp",
            "http://[::1]:8080/mcp",
            "https://user:pass@mcp.example.com/v1",
            "https://10.0.0.1/mcp",
            "https://172.16.0.1/mcp",
            "https://192.168.1.1/mcp",
            "https://169.254.169.254/latest/meta-data/",
            "https://100.64.0.1/mcp",
            "https://0.0.0.0/mcp",
            "https://[fc00::1]/mcp",
            "https://[fe80::1]/mcp",
            "https://localhost/mcp",
            "https://127.0.0.1/mcp",
            "https://[::1]/mcp",
            "https://metadata.google.internal/"
        )
        for (url in blocked) {
            assertTrue(
                McpEndpointValidator.validate(url, allowLocalhostHttp = false).isFailure,
                "Expected remote mode rejection for: $url"
            )
        }
    }

    @Test
    fun localhostOptInAcceptsOnlyExplicitPortLoopbackAndPublicHttps() {
        val v4 = McpEndpointValidator.validate("http://127.0.0.1:8080/mcp", allowLocalhostHttp = true)
            .getOrThrow()
        assertEquals("http://127.0.0.1:8080/mcp", v4.normalizedUrl)
        assertEquals("http", v4.scheme)
        assertEquals("127.0.0.1", v4.host)
        assertEquals(8080, v4.port)
        assertTrue(v4.isLocalhost)

        val named = McpEndpointValidator.validate("HTTP://LOCALHOST:3000/sse?a=1", allowLocalhostHttp = true)
            .getOrThrow()
        assertEquals("http://localhost:3000/sse?a=1", named.normalizedUrl)
        assertEquals("localhost", named.host)
        assertEquals(3000, named.port)
        assertTrue(named.isLocalhost)

        val v6 = McpEndpointValidator.validate("http://[::1]:9090/mcp", allowLocalhostHttp = true)
            .getOrThrow()
        assertEquals("http://[::1]:9090/mcp", v6.normalizedUrl)
        assertEquals("::1", v6.host)
        assertEquals(9090, v6.port)
        assertTrue(v6.isLocalhost)

        val remoteHttps = McpEndpointValidator.validate("https://mcp.example.com/mcp", allowLocalhostHttp = true)
            .getOrThrow()
        assertFalse(remoteHttps.isLocalhost)
        assertEquals(443, remoteHttps.port)

        val blockedInLocalhostMode = listOf(
            "http://127.0.0.1/mcp",
            "http://localhost/mcp",
            "http://[::1]/mcp",
            "http://127.0.0.1:/mcp",
            "http://127.0.0.1:0/mcp",
            "http://127.0.0.1:70000/mcp",
            "http://user@127.0.0.1:8080/mcp",
            "http://127.0.0.1\\@evil.com:8080/mcp",
            "http://[::1%lo]:8080/mcp",
            "http://127.0.0.2:8080/mcp",
            "http://192.168.1.50:8080/mcp",
            "http://10.0.0.5:8080/mcp",
            "http://169.254.169.254:80/latest/meta-data/",
            "http://100.64.0.1:8080/mcp",
            "http://0.0.0.0:8080/mcp",
            "http://[fc00::1]:8080/mcp",
            "http://2130706433:8080/mcp",
            "http://0x7f000001:8080/mcp",
            "http://0177.0.0.1:8080/mcp",
            "http://sub.localhost:8080/mcp",
            "http://localhost.:8080/mcp",
            "http://example.com:8080/mcp",
            "http://127.0.0.1:8080/\u0000",
            "ftp://localhost:8080/mcp"
        )
        for (url in blockedInLocalhostMode) {
            assertTrue(
                McpEndpointValidator.validate(url, allowLocalhostHttp = true).isFailure,
                "Expected localhost opt-in rejection for: $url"
            )
        }
    }

    @Test
    fun isSameOriginMatchesExactSchemeHostAndPortOnly() {
        val httpsDefault = McpEndpointValidator.validate("https://mcp.example.com/sse", false).getOrThrow()
        val httpsExplicit443 = McpEndpointValidator.validate("https://MCP.Example.com:443/messages", false).getOrThrow()
        val https8443 = McpEndpointValidator.validate("https://mcp.example.com:8443/messages", false).getOrThrow()
        val otherHost = McpEndpointValidator.validate("https://evil.example.com/messages", false).getOrThrow()
        val localHost = McpEndpointValidator.validate("http://localhost:8080/sse", true).getOrThrow()
        val localIp = McpEndpointValidator.validate("http://127.0.0.1:8080/messages", true).getOrThrow()
        val localHostDiffPort = McpEndpointValidator.validate("http://localhost:9090/messages", true).getOrThrow()

        assertTrue(McpEndpointValidator.isSameOrigin(httpsDefault, httpsExplicit443))
        assertFalse(McpEndpointValidator.isSameOrigin(httpsDefault, https8443))
        assertFalse(McpEndpointValidator.isSameOrigin(httpsDefault, otherHost))
        assertFalse(McpEndpointValidator.isSameOrigin(localHost, localIp))
        assertFalse(McpEndpointValidator.isSameOrigin(localHost, localHostDiffPort))
    }
}
