package com.cinchrt.shared.agent.context

import com.cinchrt.shared.agent.ToolCallStatus
import com.cinchrt.shared.agent.ToolCallTrace
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.tools.ApplyPatchTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolErrorCodes
import com.cinchrt.shared.tools.ToolSource
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/** Scoped to runTurn. Identity and the approval revision are never inferred from model arguments. */
internal class TurnContext(
    val traces: TraceStore,
    private val activeWorkspace: StateFlow<WorkspaceRecord?>?,
    val workspace: WorkspaceRecord?,
    private val workspaceLabel: () -> String?
) {
    private val originalLabel = if (activeWorkspace == null) workspaceLabel() else null

    fun checkWorkspace(revision: Long = traces.revision) {
        val changed = if (activeWorkspace != null) activeWorkspace.value != workspace else workspaceLabel() != originalLabel
        if (changed || revision != traces.revision) throw CancellationException("Workspace changed during agent turn")
    }

    fun capture(trace: ToolCallTrace, result: ToolExecutionResult, source: ToolSource?): TraceRecord {
        if (trace.status != ToolCallStatus.REJECTED) {
            when {
                source == ToolSource.MCP || source == ToolSource.CUSTOM ->
                    traces.applyEffect(WorkspaceEffect.UNKNOWN_MUTATION)
                trace.toolName == ApplyPatchTool.TOOL_NAME && result.success && result.metadata["applied"] == "true" -> {
                    val path = result.metadata["path"]?.let { WorkspacePathConfiner.normalizeRelativePath(it).getOrNull() }
                    if (path == null) traces.applyEffect(WorkspaceEffect.UNKNOWN_MUTATION)
                    else traces.applyEffect(WorkspaceEffect.KNOWN_PATHS, listOf(path))
                }
                trace.riskTier == ToolRiskTier.SHELL_EXEC || result.errorCode == ToolErrorCodes.WRITE_FAILED ||
                    result.errorCode == ToolErrorCodes.PATCH_CONFLICT ->
                    traces.applyEffect(WorkspaceEffect.UNKNOWN_MUTATION)
            }
        }
        return traces.append(trace.id, result.copy(toolName = trace.toolName), trace.status)
    }
}

internal fun ToolCallTrace.withEvidence(record: TraceRecord, shortened: Boolean) = copy(
    evidenceId = record.id,
    producerCoverage = record.coverage,
    storeCoverage = record.stored.storeCoverage,
    workspaceRevision = record.revision,
    previewShortened = shortened,
    output = record.text,
    errorCode = record.errorCode
)
