package com.cinchrt.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cinchrt.shared.agent.ToolApprovalState
import com.cinchrt.shared.agent.ToolCallStatus
import com.cinchrt.shared.agent.ToolCallTrace
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private val prettyJson = Json { prettyPrint = true }
private val fileEditorToolNames = setOf("read_file", "apply_patch")

private data class EditorTarget(
    val path: String,
    val line: Int?,
)

/**
 * Displays a single ordered tool-call timeline card with risk tier, approval/status badges,
 * execution duration, expandable arguments/output, and inline HITL Approve/Reject controls.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolCallTimelineCard(
    trace: ToolCallTrace,
    onApprove: (String) -> Unit,
    onReject: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenInEditor: ((path: String, line: Int?) -> Unit)? = null,
) {
    var detailsExpanded by remember(trace.id) { mutableStateOf(false) }
    val formattedArgs = remember(trace.argumentsJson) { formatToolArgumentsJson(trace.argumentsJson) }
    val editorTarget = remember(trace.diffPreview, trace.toolName, trace.argumentsJson, onOpenInEditor) {
        if (trace.diffPreview == null && onOpenInEditor != null) {
            extractEditorTargetFromArguments(trace.toolName, trace.argumentsJson)
        } else {
            null
        }
    }
    val isPendingApproval = trace.status == ToolCallStatus.PENDING_APPROVAL
    val isFinished = trace.status == ToolCallStatus.SUCCEEDED || trace.status == ToolCallStatus.FAILED

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("chat_tool_call_${trace.id}"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        border = BorderStroke(
            width = 1.dp,
            color = if (isPendingApproval) {
                MaterialTheme.colorScheme.tertiary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "#${trace.stepIndex + 1}",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    Text(
                        text = trace.toolName,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    TimelinePill(
                        label = riskTierLabel(trace.riskTier),
                        containerColor = riskTierContainerColor(trace.riskTier),
                        contentColor = riskTierContentColor(trace.riskTier),
                    )
                    if (trace.status == ToolCallStatus.RUNNING ||
                        trace.status == ToolCallStatus.SUCCEEDED ||
                        trace.status == ToolCallStatus.FAILED
                    ) {
                        approvalBadgeLabel(trace.approvalState)?.let { approvalLabel ->
                            TimelinePill(
                                label = approvalLabel,
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    TimelinePill(
                        label = statusBadgeLabel(trace.status),
                        containerColor = statusContainerColor(trace.status),
                        contentColor = statusContentColor(trace.status),
                    )
                    if (isFinished) {
                        Text(
                            text = "${trace.durationMs} ms",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                    if (editorTarget != null && onOpenInEditor != null) {
                        OpenInEditorButton(
                            callId = trace.id,
                            onClick = { onOpenInEditor(editorTarget.path, editorTarget.line) },
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                }

                IconButton(
                    onClick = { detailsExpanded = !detailsExpanded },
                    modifier = Modifier.testTag("chat_tool_call_toggle_${trace.id}"),
                ) {
                    Icon(
                        imageVector = if (detailsExpanded) {
                            Icons.Outlined.ExpandLess
                        } else {
                            Icons.Outlined.ExpandMore
                        },
                        contentDescription = if (detailsExpanded) {
                            "Collapse tool call details"
                        } else {
                            "Expand tool call details"
                        },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            trace.evidenceId?.let { id ->
                Text(
                    text = buildString {
                        append("Source ").append(id)
                        if (trace.previewShortened) append(" · Shortened preview")
                        if (trace.duplicatePage) append(" · Repeated page")
                        if (trace.producerCoverage?.name == "LIMITED_BY_PRODUCER") append(" · Producer clipped")
                        if (trace.storeCoverage?.name == "LIMITED_BY_STORE") append(" · Storage limit")
                    },
                    modifier = Modifier.padding(horizontal = 12.dp),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            if (trace.diffPreview != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(modifier = Modifier.padding(8.dp)) {
                    InlineDiffCard(
                        callId = trace.id,
                        preview = trace.diffPreview!!,
                        showApprovalActions = isPendingApproval,
                        onApprove = { onApprove(trace.id) },
                        onReject = { onReject(trace.id) },
                        onOpenInEditor = onOpenInEditor,
                    )
                }
            } else if (isPendingApproval) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Approval required",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                    MonospaceDetailBlock(
                        label = "Arguments",
                        text = formattedArgs.ifBlank { "{}" },
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onReject(trace.id) },
                            modifier = Modifier.testTag("chat_hitl_reject_${trace.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Reject",
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        Button(
                            onClick = { onApprove(trace.id) },
                            modifier = Modifier.testTag("chat_hitl_approve_${trace.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Approve",
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                    }
                }
            }

            if (detailsExpanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (trace.diffPreview != null || !isPendingApproval) {
                        MonospaceDetailBlock(
                            label = "Arguments",
                            text = formattedArgs.ifBlank { "{}" },
                        )
                    }
                    if (!trace.errorCode.isNullOrBlank()) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Error: ${trace.errorCode}",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                    if (trace.output.isNotBlank()) {
                        MonospaceDetailBlock(
                            label = "Output",
                            text = trace.output,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelinePill(
    label: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = containerColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun MonospaceDetailBlock(
    label: String,
    text: String,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraSmall,
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            ),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(8.dp),
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    softWrap = false,
                )
            }
        }
    }
}

private fun extractEditorTargetFromArguments(
    toolName: String,
    argumentsJson: String,
): EditorTarget? {
    if (toolName !in fileEditorToolNames) return null
    val trimmed = argumentsJson.trim()
    if (trimmed.isEmpty()) return null
    val jsonObject = runCatching {
        Json.parseToJsonElement(trimmed) as? JsonObject
    }.getOrNull() ?: return null
    val rawPath = (jsonObject["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return null
    val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(rawPath, allowRoot = false)
        .getOrNull() ?: return null
    val startLine = (jsonObject["startLine"] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 1 }
    return EditorTarget(path = normalizedPath, line = startLine)
}

private fun formatToolArgumentsJson(rawJson: String): String {
    val trimmed = rawJson.trim()
    if (trimmed.isEmpty()) return ""
    return runCatching {
        val element = prettyJson.parseToJsonElement(trimmed)
        prettyJson.encodeToString(JsonElement.serializer(), element)
    }.getOrDefault(trimmed)
}

private fun riskTierLabel(tier: ToolRiskTier): String = when (tier) {
    ToolRiskTier.READ_ONLY -> "Read"
    ToolRiskTier.NETWORK_READ -> "Web Search"
    ToolRiskTier.NETWORK_FETCH -> "Web Fetch"
    ToolRiskTier.MUTATING_FILE -> "File Patch"
    ToolRiskTier.SHELL_EXEC -> "Shell"
    ToolRiskTier.MCP_EXTERNAL -> "MCP"
    ToolRiskTier.CUSTOM_TOOL -> "Custom"
}

@Composable
private fun riskTierContainerColor(tier: ToolRiskTier): Color = when (tier) {
    ToolRiskTier.READ_ONLY,
    ToolRiskTier.NETWORK_READ -> MaterialTheme.colorScheme.primaryContainer

    ToolRiskTier.NETWORK_FETCH,
    ToolRiskTier.MUTATING_FILE,
    ToolRiskTier.MCP_EXTERNAL,
    ToolRiskTier.CUSTOM_TOOL -> MaterialTheme.colorScheme.tertiaryContainer

    ToolRiskTier.SHELL_EXEC -> MaterialTheme.colorScheme.errorContainer
}

@Composable
private fun riskTierContentColor(tier: ToolRiskTier): Color = when (tier) {
    ToolRiskTier.READ_ONLY,
    ToolRiskTier.NETWORK_READ -> MaterialTheme.colorScheme.onPrimaryContainer

    ToolRiskTier.NETWORK_FETCH,
    ToolRiskTier.MUTATING_FILE,
    ToolRiskTier.MCP_EXTERNAL,
    ToolRiskTier.CUSTOM_TOOL -> MaterialTheme.colorScheme.onTertiaryContainer

    ToolRiskTier.SHELL_EXEC -> MaterialTheme.colorScheme.onErrorContainer
}

private fun approvalBadgeLabel(state: ToolApprovalState): String? = when (state) {
    ToolApprovalState.PENDING -> "Pending"
    ToolApprovalState.AUTO_APPROVED -> "Auto"
    ToolApprovalState.APPROVED -> "Approved"
    ToolApprovalState.REJECTED -> "Rejected"
    ToolApprovalState.CANCELLED -> "Cancelled"
}

private fun statusBadgeLabel(status: ToolCallStatus): String = when (status) {
    ToolCallStatus.PENDING_APPROVAL -> "Pending"
    ToolCallStatus.RUNNING -> "Running"
    ToolCallStatus.SUCCEEDED -> "Succeeded"
    ToolCallStatus.FAILED -> "Failed"
    ToolCallStatus.REJECTED -> "Rejected"
    ToolCallStatus.CANCELLED -> "Cancelled"
}

@Composable
private fun statusContainerColor(status: ToolCallStatus): Color = when (status) {
    ToolCallStatus.PENDING_APPROVAL -> MaterialTheme.colorScheme.tertiaryContainer
    ToolCallStatus.RUNNING -> MaterialTheme.colorScheme.primaryContainer
    ToolCallStatus.SUCCEEDED -> MaterialTheme.colorScheme.secondaryContainer
    ToolCallStatus.FAILED,
    ToolCallStatus.REJECTED -> MaterialTheme.colorScheme.errorContainer
    ToolCallStatus.CANCELLED -> MaterialTheme.colorScheme.surfaceVariant
}

@Composable
private fun statusContentColor(status: ToolCallStatus): Color = when (status) {
    ToolCallStatus.PENDING_APPROVAL -> MaterialTheme.colorScheme.onTertiaryContainer
    ToolCallStatus.RUNNING -> MaterialTheme.colorScheme.onPrimaryContainer
    ToolCallStatus.SUCCEEDED -> MaterialTheme.colorScheme.onSecondaryContainer
    ToolCallStatus.FAILED,
    ToolCallStatus.REJECTED -> MaterialTheme.colorScheme.onErrorContainer
    ToolCallStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
}
