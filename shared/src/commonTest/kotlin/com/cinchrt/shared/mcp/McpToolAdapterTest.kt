package com.cinchrt.shared.mcp

import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.HitlPolicy
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.tools.ToolSource
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McpToolAdapterTest {

    private class FakeMcpTransport(
        var callResponder: suspend (McpServerConfig, String, JsonObject) -> Result<McpToolCallOutput> = { _, name, _ ->
            Result.success(McpToolCallOutput(text = "ok:$name"))
        }
    ) : McpClientTransport {
        var callCount = 0
        var lastToolName: String? = null
        var lastArguments: JsonObject? = null

        override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> =
            Result.success(emptyList())

        override suspend fun callTool(
            server: McpServerConfig,
            remoteToolName: String,
            arguments: JsonObject
        ): Result<McpToolCallOutput> {
            callCount++
            lastToolName = remoteToolName
            lastArguments = arguments
            return callResponder(server, remoteToolName, arguments)
        }
    }

    @Test
    fun mcpToolNamingSanitizesSlugsAndResolvesCollisionsDeterministically() {
        assertEquals("github_mcp", McpToolNaming.sanitizeServerSlug("  GitHub MCP!  "))
        assertEquals("server", McpToolNaming.sanitizeServerSlug("___---___"))
        assertEquals("my-server_1", McpToolNaming.sanitizeServerSlug("-my-server_1-"))
        assertEquals(32, McpToolNaming.sanitizeServerSlug("a".repeat(45)).length)

        assertEquals("create_issue", McpToolNaming.sanitizeToolSlug("Create Issue"))
        assertEquals("tool", McpToolNaming.sanitizeToolSlug("!!!"))
        assertEquals(48, McpToolNaming.sanitizeToolSlug("b".repeat(60)).length)
        assertEquals("mcp__gh__list", McpToolNaming.qualifiedName("gh", "list"))

        val longPrefix = "x".repeat(48)
        val tools = listOf(
            McpDiscoveredTool(remoteName = "get.user"),
            McpDiscoveredTool(remoteName = "get/user"),
            McpDiscoveredTool(remoteName = "get_user_2"),
            McpDiscoveredTool(remoteName = "get:user"),
            McpDiscoveredTool(remoteName = "${longPrefix}_one"),
            McpDiscoveredTool(remoteName = "${longPrefix}_two")
        )
        val map = McpToolNaming.assignQualifiedNames("My Server!", tools)
        assertEquals("mcp__my_server__get_user", map["get.user"])
        assertEquals("mcp__my_server__get_user_2", map["get/user"])
        assertEquals("mcp__my_server__get_user_2_2", map["get_user_2"])
        assertEquals("mcp__my_server__get_user_3", map["get:user"])

        val longOne = map["${longPrefix}_one"]!!
        val longTwo = map["${longPrefix}_two"]!!
        assertEquals("mcp__my_server__$longPrefix", longOne)
        assertEquals("mcp__my_server__${"x".repeat(46)}_2", longTwo)
        assertEquals(map.values.size, map.values.toSet().size)
    }

    @Test
    fun requiresNetworkReflectsTransportAndLocalhostOptIn() {
        val transport = FakeMcpTransport()
        val tool = McpDiscoveredTool(remoteName = "ping")

        val remoteServer = McpServerConfig(
            id = "srv-1",
            name = "Remote",
            slug = "remote",
            transportType = McpTransportType.STREAMABLE_HTTP,
            endpointUrl = "https://mcp.example.com/mcp"
        )
        assertTrue(
            McpToolAdapter("mcp__remote__ping", remoteServer, tool, McpToolPolicy(), transport).requiresNetwork
        )

        val localhostOptInServer = McpServerConfig(
            id = "srv-2",
            name = "Local",
            slug = "local",
            transportType = McpTransportType.LEGACY_SSE,
            endpointUrl = "http://127.0.0.1:8080/sse",
            allowLocalhostHttp = true
        )
        assertFalse(
            McpToolAdapter("mcp__local__ping", localhostOptInServer, tool, McpToolPolicy(), transport).requiresNetwork
        )

        val localhostNotOptedIn = localhostOptInServer.copy(allowLocalhostHttp = false)
        assertTrue(
            McpToolAdapter("mcp__local__ping", localhostNotOptedIn, tool, McpToolPolicy(), transport).requiresNetwork
        )

        val stdioServer = McpServerConfig(
            id = "srv-3",
            name = "Termux",
            slug = "termux",
            transportType = McpTransportType.TERMUX_STDIO,
            stdioCommand = "mcp-fs"
        )
        assertFalse(
            McpToolAdapter("mcp__termux__ping", stdioServer, tool, McpToolPolicy(), transport).requiresNetwork
        )
    }

    @Test
    fun readOnlyHintAloneNeverAutoTrustsWhileExplicitPolicyDoes() {
        val transport = FakeMcpTransport()
        val server = McpServerConfig(
            id = "srv-1",
            name = "Docs",
            slug = "docs",
            transportType = McpTransportType.STREAMABLE_HTTP,
            endpointUrl = "https://docs.example.com/mcp"
        )
        val hintedTool = McpDiscoveredTool(
            remoteName = "search",
            description = "Search docs",
            inputSchemaJson = """{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}""",
            annotations = McpToolAnnotations(readOnlyHint = true, destructiveHint = false)
        )

        val untrustedAdapter = McpToolAdapter(
            name = "mcp__docs__search",
            server = server,
            tool = hintedTool,
            policy = McpToolPolicy(enabled = true, trustedReadOnly = false),
            transport = transport
        )
        assertEquals(ToolSource.MCP, untrustedAdapter.source)
        assertEquals(ToolRiskTier.MCP_EXTERNAL, untrustedAdapter.riskTierOverride)
        assertEquals(ToolRiskTier.MCP_EXTERNAL, HitlPolicy.riskTierFor(untrustedAdapter, untrustedAdapter.name))
        assertTrue(
            HitlPolicy.requiresApproval(untrustedAdapter, untrustedAdapter.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING)
        )
        assertTrue(untrustedAdapter.mcpMetadata.readOnlyHint)
        assertTrue(untrustedAdapter.parameterSchemaSummary.contains("\"q\": string (required)"))

        val trustedAdapter = McpToolAdapter(
            name = "mcp__docs__search",
            server = server,
            tool = hintedTool,
            policy = McpToolPolicy(enabled = true, trustedReadOnly = true),
            transport = transport
        )
        assertEquals(ToolRiskTier.READ_ONLY, trustedAdapter.riskTierOverride)
        assertFalse(
            HitlPolicy.requiresApproval(trustedAdapter, trustedAdapter.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING)
        )
    }

    @Test
    fun executeShortCircuitsOfflineRemoteAndMapsIsErrorAndTransportFailures() = runTest {
        val transport = FakeMcpTransport()
        val remoteServer = McpServerConfig(
            id = "srv-remote",
            name = "Remote",
            slug = "remote",
            transportType = McpTransportType.STREAMABLE_HTTP,
            endpointUrl = "https://mcp.example.com/mcp"
        )
        val tool = McpDiscoveredTool(remoteName = "fetch_item")
        val offlineProvider = NetworkConnectivityProvider { false }

        val offlineAdapter = McpToolAdapter(
            name = "mcp__remote__fetch_item",
            server = remoteServer,
            tool = tool,
            policy = McpToolPolicy(),
            transport = transport,
            connectivityProvider = offlineProvider
        )
        val offlineRes = offlineAdapter.execute(buildJsonObject { put("id", 1) })
        assertFalse(offlineRes.success)
        assertEquals(McpErrorCodes.OFFLINE, offlineRes.errorCode)
        assertEquals(0, transport.callCount)

        // Localhost opt-in executes even when device connectivity is offline
        val localServer = McpServerConfig(
            id = "srv-local",
            name = "Local",
            slug = "local",
            transportType = McpTransportType.STREAMABLE_HTTP,
            endpointUrl = "http://127.0.0.1:8080/mcp",
            allowLocalhostHttp = true
        )
        val localAdapter = McpToolAdapter(
            name = "mcp__local__fetch_item",
            server = localServer,
            tool = tool,
            policy = McpToolPolicy(),
            transport = transport,
            connectivityProvider = offlineProvider
        )
        val args = buildJsonObject { put("id", 42) }
        val localOk = localAdapter.execute(args)
        assertTrue(localOk.success)
        assertEquals("ok:fetch_item", localOk.output)
        assertEquals(1, transport.callCount)
        assertEquals("fetch_item", transport.lastToolName)
        assertEquals(args, transport.lastArguments)

        // Tool returns isError = true -> MCP_EXECUTION_FAILED
        transport.callResponder = { _, _, _ ->
            Result.success(McpToolCallOutput(text = "Remote tool failed", isError = true))
        }
        val errResult = localAdapter.execute(args)
        assertFalse(errResult.success)
        assertEquals(McpErrorCodes.MCP_EXECUTION_FAILED, errResult.errorCode)
        assertEquals("Remote tool failed", errResult.output)

        // Transport returns typed protocol error -> preserved error code
        transport.callResponder = { _, _, _ ->
            Result.failure(McpTransportException(McpErrorCodes.MCP_PROTOCOL_ERROR, "Bad JSON-RPC"))
        }
        val protoErr = localAdapter.execute(args)
        assertFalse(protoErr.success)
        assertEquals(McpErrorCodes.MCP_PROTOCOL_ERROR, protoErr.errorCode)
        assertEquals("Bad JSON-RPC", protoErr.output)

        // CancellationException propagates
        transport.callResponder = { _, _, _ -> throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> {
            localAdapter.execute(args)
        }
    }
}
