package com.cinchrt.shared.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HitlPolicyTest {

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
}
