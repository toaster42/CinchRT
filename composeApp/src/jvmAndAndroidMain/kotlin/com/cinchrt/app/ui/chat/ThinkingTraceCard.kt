package com.cinchrt.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * Formats a thinking duration in milliseconds into a concise human-readable label.
 */
fun formatThinkingDuration(durationMs: Long): String {
    val safeMs = durationMs.coerceAtLeast(0L)
    return when {
        safeMs < 1_000L -> "$safeMs ms"
        safeMs < 60_000L -> String.format(Locale.US, "%.1f s", safeMs / 1000.0)
        else -> {
            val minutes = safeMs / 60_000L
            val seconds = (safeMs % 60_000L) / 1_000L
            "${minutes}m ${seconds}s"
        }
    }
}

/**
 * Collapsible Material 3 accordion displaying live or completed model reasoning traces.
 *
 * Auto-expands while [isThinking] is active before [hasAnswerStarted], and auto-collapses once
 * the final answer starts (or thinking finishes) unless the user has manually toggled it.
 */
@Composable
fun ThinkingTraceCard(
    turnId: String,
    thinkingText: String,
    isThinking: Boolean,
    thinkingDurationMs: Long,
    hasAnswerStarted: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!isThinking && thinkingText.isBlank()) {
        return
    }

    var userToggled by remember(turnId) { mutableStateOf(false) }
    var expanded by remember(turnId) { mutableStateOf(isThinking && !hasAnswerStarted) }

    LaunchedEffect(turnId, isThinking, hasAnswerStarted) {
        if (!userToggled) {
            expanded = isThinking && !hasAnswerStarted
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Surface(
                onClick = {
                    userToggled = true
                    expanded = !expanded
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("chat_thinking_accordion_$turnId"),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isThinking) {
                        PulsingTypingDots(dotColor = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "Thinking…",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Text(
                            text = "Thought for ${formatThinkingDuration(thinkingDurationMs)}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    Icon(
                        imageVector = if (expanded) {
                            Icons.Outlined.ExpandLess
                        } else {
                            Icons.Outlined.ExpandMore
                        },
                        contentDescription = if (expanded) {
                            "Collapse thinking trace"
                        } else {
                            "Expand thinking trace"
                        },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (expanded) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp)
                        .testTag("chat_thinking_content_$turnId")
                        .semantics(mergeDescendants = true) {},
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    ),
                ) {
                    Text(
                        text = thinkingText,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                    )
                }
            }
        }
    }
}
