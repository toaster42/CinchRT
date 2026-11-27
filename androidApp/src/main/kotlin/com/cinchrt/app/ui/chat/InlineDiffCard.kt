package com.cinchrt.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cinchrt.shared.agent.InlineDiffPreview

/**
 * Renders a color-coded unified diff preview card with optional HITL Approve/Reject actions.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InlineDiffCard(
    callId: String,
    preview: InlineDiffPreview,
    showApprovalActions: Boolean,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hunkWord = if (preview.hunksCount == 1) "hunk" else "hunks"
    val diffLines = preview.unifiedDiffText.lines()

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("chat_inline_diff_$callId"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = preview.path.ifBlank { "(unknown file)" },
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = "+${preview.linesAdded} / -${preview.linesRemoved} (${preview.hunksCount} $hunkWord)",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (!preview.dryRunError.isNullOrBlank()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = "Patch dry-run warning",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = preview.dryRunError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            if (preview.unifiedDiffText.isBlank()) {
                Text(
                    text = "No diff preview available.",
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(10.dp),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    Column(
                        modifier = Modifier
                            .width(IntrinsicSize.Max)
                            .padding(vertical = 6.dp),
                    ) {
                        diffLines.forEach { line ->
                            DiffLineRow(line = line)
                        }
                    }
                }
            }

            if (showApprovalActions) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onReject,
                        modifier = Modifier.testTag("chat_hitl_reject_$callId"),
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
                        onClick = onApprove,
                        modifier = Modifier.testTag("chat_hitl_approve_$callId"),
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
    }
}

@Composable
private fun DiffLineRow(line: String) {
    val lineStyle = classifyDiffLineStyle(line)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(lineStyle.backgroundColor)
            .padding(horizontal = 10.dp, vertical = 1.dp),
    ) {
        Text(
            text = line.ifEmpty { " " },
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = if (lineStyle.isHeader) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = lineStyle.textColor,
            softWrap = false,
            maxLines = 1,
        )
    }
}

private data class DiffLineVisualStyle(
    val backgroundColor: Color,
    val textColor: Color,
    val isHeader: Boolean = false,
)

@Composable
private fun classifyDiffLineStyle(line: String): DiffLineVisualStyle = when {
    line.startsWith("@@") -> DiffLineVisualStyle(
        backgroundColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        textColor = MaterialTheme.colorScheme.primary,
        isHeader = true,
    )

    line.startsWith("+++") || line.startsWith("---") -> DiffLineVisualStyle(
        backgroundColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        textColor = MaterialTheme.colorScheme.onSurfaceVariant,
        isHeader = true,
    )

    line.startsWith("+") -> DiffLineVisualStyle(
        backgroundColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
        textColor = MaterialTheme.colorScheme.onSecondaryContainer,
    )

    line.startsWith("-") -> DiffLineVisualStyle(
        backgroundColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        textColor = MaterialTheme.colorScheme.onErrorContainer,
    )

    else -> DiffLineVisualStyle(
        backgroundColor = Color.Transparent,
        textColor = MaterialTheme.colorScheme.onSurface,
    )
}
