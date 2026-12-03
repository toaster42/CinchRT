package com.cinchrt.shared.agent

import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.McpToolDisplayMetadata
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolSource
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HitlPolicyTest {

    private class FakePolicyTool(
        override val name: String,
        override val source: ToolSource = ToolSource.BUILT_IN,
        override val riskTierOverride: ToolRiskTier? = null,
        override val mcpMetadata: McpToolDisplayMetadata? = null
    ) : AgentTool {
        override val description: String = "Fake tool $name"
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
            ToolExecutionResult(toolName = name, success = true, output = "ok")
    }

    private val allNineTools = listOf(
        "list_files",
        "read_file",
        "search_files",
        "git_status",
        "git_diff",
        "web_search",
        "fetch_url",
        "apply_patch",
        "run_command"
    )

    @Test
    fun riskTierForMapsAllNineToolsAndUnknownToolsConservatively() {
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor("list_files"))
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor("read_file"))
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor("search_files"))
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor("git_status"))
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor("git_diff"))
        assertEquals(ToolRiskTier.NETWORK_READ, HitlPolicy.riskTierFor("web_search"))
        assertEquals(ToolRiskTier.NETWORK_FETCH, HitlPolicy.riskTierFor("fetch_url"))
        assertEquals(ToolRiskTier.MUTATING_FILE, HitlPolicy.riskTierFor("apply_patch"))
        assertEquals(ToolRiskTier.SHELL_EXEC, HitlPolicy.riskTierFor("run_command"))
        assertEquals(ToolRiskTier.SHELL_EXEC, HitlPolicy.riskTierFor("unknown_future_tool"))
    }

    @Test
    fun strictAskAllRequiresApprovalForEveryToolIncludingUnknown() {
        for (tool in allNineTools + "unknown_tool") {
            assertTrue(
                HitlPolicy.requiresApproval(tool, HitlApprovalMode.STRICT_ASK_ALL),
                "Expected STRICT_ASK_ALL to require approval for $tool"
            )
        }
    }

    @Test
    fun autoReadGateMutatingAutoRunsReadOnlyAndWebSearchAndGatesMutatingOrFetchOrUnknown() {
        val autoApproved = listOf(
            "list_files",
            "read_file",
            "search_files",
            "git_status",
            "git_diff",
            "web_search"
        )
        for (tool in autoApproved) {
            assertFalse(
                HitlPolicy.requiresApproval(tool, HitlApprovalMode.AUTO_READ_GATE_MUTATING),
                "Expected AUTO_READ_GATE_MUTATING to auto-approve $tool"
            )
        }

        val gated = listOf(
            "apply_patch",
            "run_command",
            "fetch_url",
            "unknown_tool"
        )
        for (tool in gated) {
            assertTrue(
                HitlPolicy.requiresApproval(tool, HitlApprovalMode.AUTO_READ_GATE_MUTATING),
                "Expected AUTO_READ_GATE_MUTATING to gate $tool"
            )
        }
    }

    @Test
    fun sessionTrustAutoApprovesAllToolsIncludingUnknown() {
        for (tool in allNineTools + "unknown_tool") {
            assertFalse(
                HitlPolicy.requiresApproval(tool, HitlApprovalMode.SESSION_TRUST),
                "Expected SESSION_TRUST to auto-approve $tool"
            )
        }
    }

    @Test
    fun mcpAndCustomToolsGateByDefaultEvenWithReadOnlyHintUnlessExplicitlyOverridden() {
        val untrustedReadOnlyHintMcpTool = FakePolicyTool(
            name = "mcp__docs__search",
            source = ToolSource.MCP,
            riskTierOverride = null,
            mcpMetadata = McpToolDisplayMetadata(
                serverId = "srv-1",
                serverName = "Docs",
                remoteToolName = "search",
                readOnlyHint = true
            )
        )
        val untrustedCustomTool = FakePolicyTool(
            name = "custom__deploy_preview",
            source = ToolSource.CUSTOM,
            riskTierOverride = null
        )

        assertEquals(
            ToolRiskTier.MCP_EXTERNAL,
            HitlPolicy.riskTierFor(untrustedReadOnlyHintMcpTool, untrustedReadOnlyHintMcpTool.name)
        )
        assertEquals(
            ToolRiskTier.CUSTOM_TOOL,
            HitlPolicy.riskTierFor(untrustedCustomTool, untrustedCustomTool.name)
        )

        // Under AUTO_READ_GATE_MUTATING, both MCP and Custom tools pause by default
        assertTrue(
            HitlPolicy.requiresApproval(
                untrustedReadOnlyHintMcpTool,
                untrustedReadOnlyHintMcpTool.name,
                HitlApprovalMode.AUTO_READ_GATE_MUTATING
            )
        )
        assertTrue(
            HitlPolicy.requiresApproval(
                untrustedCustomTool,
                untrustedCustomTool.name,
                HitlApprovalMode.AUTO_READ_GATE_MUTATING
            )
        )
        // STRICT_ASK_ALL gates both
        assertTrue(
            HitlPolicy.requiresApproval(
                untrustedReadOnlyHintMcpTool,
                untrustedReadOnlyHintMcpTool.name,
                HitlApprovalMode.STRICT_ASK_ALL
            )
        )
        assertTrue(
            HitlPolicy.requiresApproval(
                untrustedCustomTool,
                untrustedCustomTool.name,
                HitlApprovalMode.STRICT_ASK_ALL
            )
        )
        // SESSION_TRUST auto-approves both
        assertFalse(
            HitlPolicy.requiresApproval(
                untrustedReadOnlyHintMcpTool,
                untrustedReadOnlyHintMcpTool.name,
                HitlApprovalMode.SESSION_TRUST
            )
        )
        assertFalse(
            HitlPolicy.requiresApproval(
                untrustedCustomTool,
                untrustedCustomTool.name,
                HitlApprovalMode.SESSION_TRUST
            )
        )

        // Explicit user opt-in (riskTierOverride = READ_ONLY) auto-approves under AUTO_READ_GATE_MUTATING
        val trustedMcpTool = FakePolicyTool(
            name = "mcp__docs__search",
            source = ToolSource.MCP,
            riskTierOverride = ToolRiskTier.READ_ONLY
        )
        val trustedCustomTool = FakePolicyTool(
            name = "custom__read_logs",
            source = ToolSource.CUSTOM,
            riskTierOverride = ToolRiskTier.READ_ONLY
        )
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor(trustedMcpTool, trustedMcpTool.name))
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor(trustedCustomTool, trustedCustomTool.name))
        assertFalse(
            HitlPolicy.requiresApproval(
                trustedMcpTool,
                trustedMcpTool.name,
                HitlApprovalMode.AUTO_READ_GATE_MUTATING
            )
        )
        assertFalse(
            HitlPolicy.requiresApproval(
                trustedCustomTool,
                trustedCustomTool.name,
                HitlApprovalMode.AUTO_READ_GATE_MUTATING
            )
        )
        // STRICT_ASK_ALL still gates even explicitly trusted read-only tools
        assertTrue(
            HitlPolicy.requiresApproval(
                trustedMcpTool,
                trustedMcpTool.name,
                HitlApprovalMode.STRICT_ASK_ALL
            )
        )
        assertTrue(
            HitlPolicy.requiresApproval(
                trustedCustomTool,
                trustedCustomTool.name,
                HitlApprovalMode.STRICT_ASK_ALL
            )
        )
    }

    @Test
    fun builtInAndNullToolDelegateToNameBasedRiskTier() {
        val builtInRead = FakePolicyTool(name = "read_file", source = ToolSource.BUILT_IN)
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor(builtInRead, "read_file"))
        assertFalse(HitlPolicy.requiresApproval(builtInRead, "read_file", HitlApprovalMode.AUTO_READ_GATE_MUTATING))

        assertEquals(ToolRiskTier.SHELL_EXEC, HitlPolicy.riskTierFor(null, "unknown_tool"))
        assertTrue(HitlPolicy.requiresApproval(null, "unknown_tool", HitlApprovalMode.AUTO_READ_GATE_MUTATING))
    }
}
