package com.cinchrt.shared.agent

import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.agent.context.ProducerCoverage
import com.cinchrt.shared.agent.context.StoreCoverage
import com.cinchrt.shared.tools.ToolSource
import kotlinx.serialization.Serializable

/**
 * Human-in-the-loop (HITL) approval policy for agent tool invocations.
 */
@Serializable
enum class HitlApprovalMode {
    STRICT_ASK_ALL,
    AUTO_READ_GATE_MUTATING,
    SESSION_TRUST
}

/**
 * Risk classification for tools exposed to the agent loop.
 */
@Serializable
enum class ToolRiskTier {
    READ_ONLY,
    NETWORK_READ,
    NETWORK_FETCH,
    MUTATING_FILE,
    SHELL_EXEC,
    MCP_EXTERNAL,
    CUSTOM_TOOL
}

/**
 * Approval lifecycle state for a single tool call.
 */
@Serializable
enum class ToolApprovalState {
    PENDING,
    AUTO_APPROVED,
    APPROVED,
    REJECTED,
    CANCELLED
}

/**
 * Execution lifecycle status for a single tool call trace.
 */
@Serializable
enum class ToolCallStatus {
    PENDING_APPROVAL,
    RUNNING,
    SUCCEEDED,
    FAILED,
    REJECTED,
    CANCELLED
}

/**
 * Dry-run or post-apply unified diff summary attached to `apply_patch` tool traces.
 */
@Serializable
data class InlineDiffPreview(
    val path: String,
    val linesAdded: Int,
    val linesRemoved: Int,
    val hunksCount: Int,
    val unifiedDiffText: String,
    val dryRunError: String? = null
)

/**
 * Ordered trace entry representing one tool invocation in an agentic assistant turn.
 */
@Serializable
data class ToolCallTrace(
    val id: String,
    val stepIndex: Int,
    val toolName: String,
    val argumentsJson: String,
    val riskTier: ToolRiskTier,
    val approvalState: ToolApprovalState,
    val status: ToolCallStatus,
    val output: String = "",
    val errorCode: String? = null,
    val durationMs: Long = 0L,
    val diffPreview: InlineDiffPreview? = null,
    val evidenceId: String? = null,
    val producerCoverage: ProducerCoverage? = null,
    val storeCoverage: StoreCoverage? = null,
    val previewShortened: Boolean = false,
    val workspaceRevision: Long? = null,
    val duplicatePage: Boolean = false
)

/**
 * Pure policy engine mapping tool names and [AgentTool] metadata to risk tiers and HITL approval requirements.
 */
object HitlPolicy {
    fun riskTierFor(toolName: String): ToolRiskTier = when (toolName) {
        "list_files",
        "read_file",
        "search_files",
        "git_status",
        "git_diff" -> ToolRiskTier.READ_ONLY

        "web_search" -> ToolRiskTier.NETWORK_READ
        "fetch_url" -> ToolRiskTier.NETWORK_FETCH
        "apply_patch" -> ToolRiskTier.MUTATING_FILE
        "run_command" -> ToolRiskTier.SHELL_EXEC
        else -> ToolRiskTier.SHELL_EXEC
    }

    fun riskTierFor(tool: AgentTool?, toolName: String): ToolRiskTier {
        tool?.riskTierOverride?.let { return it }
        return when (tool?.source) {
            ToolSource.MCP -> ToolRiskTier.MCP_EXTERNAL
            ToolSource.CUSTOM -> ToolRiskTier.CUSTOM_TOOL
            ToolSource.BUILT_IN, null -> riskTierFor(toolName)
        }
    }

    fun requiresApproval(toolName: String, mode: HitlApprovalMode): Boolean = when (mode) {
        HitlApprovalMode.STRICT_ASK_ALL -> true
        HitlApprovalMode.AUTO_READ_GATE_MUTATING ->
            riskTierFor(toolName) !in AUTO_APPROVED_TIERS

        HitlApprovalMode.SESSION_TRUST -> false
    }

    fun requiresApproval(
        tool: AgentTool?,
        toolName: String,
        mode: HitlApprovalMode
    ): Boolean = when (mode) {
        HitlApprovalMode.STRICT_ASK_ALL -> true
        HitlApprovalMode.AUTO_READ_GATE_MUTATING ->
            riskTierFor(tool, toolName) !in AUTO_APPROVED_TIERS

        HitlApprovalMode.SESSION_TRUST -> false
    }

    private val AUTO_APPROVED_TIERS = setOf(
        ToolRiskTier.READ_ONLY,
        ToolRiskTier.NETWORK_READ
    )
}
