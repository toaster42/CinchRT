package com.cinchrt.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import java.util.Locale

private val ABLITERATED_SUFFIX_REGEX = Regex("-Abliterated$", RegexOption.IGNORE_CASE)
private val INSTRUCT_SUFFIX_REGEX = Regex("-Instruct$", RegexOption.IGNORE_CASE)

@Composable
internal fun ChatSlimToolbar(
    uiState: ChatScreenUiState,
    configOpen: Boolean,
    onRefreshConnectivity: () -> Unit,
    onClearMessages: () -> Unit,
    onToggleConfig: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier
            .fillMaxWidth()
            .testTag("chat_slim_toolbar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 10.dp),
            ) {
                val condensed = maxWidth < 640.dp
                val workspaceLabel = uiState.activeWorkspaceName?.takeIf { it.isNotBlank() } ?: "No Workspace"
                val hasFallback = uiState.fallbackHistory.isNotEmpty() && uiState.activeBackend != null
                val canClear = uiState.messages.isNotEmpty()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.CenterStart),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Left slot: Brand / Workspace breadcrumb + Online indicator
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!condensed) {
                            Text(
                                text = "CinchRT",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                            Text(
                                text = "/",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                maxLines = 1,
                            )
                        }

                        Row(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .widthIn(min = 56.dp)
                                .testTag("chat_workspace_badge"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = workspaceLabel,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        ConnectivityPill(
                            isOnline = uiState.isOnline,
                            condensed = condensed,
                            onClick = onRefreshConnectivity,
                            modifier = Modifier.testTag("chat_connectivity_badge"),
                        )
                    }

                    // Right slot: Inline telemetry + Clear + Runtime Config toggle
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = formatCompactTelemetry(
                                telemetry = uiState.latestTelemetry,
                                activeBackend = uiState.activeBackend,
                                condensed = condensed,
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                            color = if (hasFallback) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .widthIn(max = if (condensed) 110.dp else 240.dp)
                                .padding(end = 2.dp)
                                .testTag("chat_telemetry_banner"),
                        )

                        IconButton(
                            onClick = onClearMessages,
                            enabled = canClear,
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("chat_clear_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Clear conversation",
                                tint = if (canClear) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                },
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        Surface(
                            onClick = onToggleConfig,
                            shape = RoundedCornerShape(8.dp),
                            color = if (configOpen) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (configOpen) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                            ),
                            modifier = Modifier
                                .size(36.dp)
                                .semantics {
                                    stateDescription = if (configOpen) "Expanded" else "Collapsed"
                                }
                                .testTag("chat_toggle_config_button"),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.Tune,
                                    contentDescription = "Toggle runtime configuration",
                                    tint = if (configOpen) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun ConnectivityPill(
    isOnline: Boolean,
    condensed: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dotColor = if (isOnline) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    }
    val accessibilityLabel = if (isOnline) {
        "Web tools online. Tap to refresh."
    } else {
        "Web tools offline. Tap to refresh."
    }

    if (condensed) {
        Box(
            modifier = modifier
                .sizeIn(minWidth = 36.dp, minHeight = 36.dp)
                .clip(CircleShape)
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityLabel
                    stateDescription = if (isOnline) "Online" else "Offline"
                }
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            StatusDot(color = dotColor, size = 8.dp)
        }
    } else {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = if (isOnline) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = modifier.semantics {
                contentDescription = accessibilityLabel
                stateDescription = if (isOnline) "Online" else "Offline"
            },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                StatusDot(color = dotColor, size = 6.dp)
                Text(
                    text = if (isOnline) "Online" else "Offline",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = if (isOnline) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun ChatComposerDock(
    destination: @Composable () -> Unit,
    uiState: ChatScreenUiState,
    isCompact: Boolean,
    onComposerChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onToggleConfig: () -> Unit,
    onToggleAgentMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val placeholder = if (uiState.apiActive) "Message the API model" else uiState.activeWorkspaceName?.takeIf { it.isNotBlank() }?.let {
        "Ask or run an agent task in $it…"
    } ?: "Ask a local coding question…"

    val isSelectedModelLoaded =
        uiState.loadedModelId != null && uiState.loadedModelId == uiState.selectedModelId
    val shortModel = uiState.selectedModel?.displayName?.let {
        formatShortModelName(it, maxLength = if (isCompact) 14 else 22)
    } ?: "No model"
    val backendBadge = if (isSelectedModelLoaded && uiState.activeBackend != null) {
        uiState.activeBackend.name
    } else {
        when (val mode = uiState.backendMode) {
            ChatBackendMode.Auto -> "Auto"
            is ChatBackendMode.Pinned -> mode.backend.name
        }
    }
    val modelPillLabel = "$shortModel · $backendBadge"
    val dotColor = when {
        isSelectedModelLoaded -> MaterialTheme.colorScheme.secondary
        uiState.loadedModelId != null -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 1.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicTextField(
                value = uiState.composerText,
                onValueChange = onComposerChange,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                maxLines = 5,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .testTag("chat_composer_input"),
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (uiState.composerText.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (uiState.apiActive) {
                        Text("API · Text only · Agent off", style = MaterialTheme.typography.labelSmall)
                    } else {
                        // Model & Backend pill (toggles Runtime Config inspector/sheet)
                        Surface(
                            onClick = onToggleConfig,
                            shape = CircleShape,
                            color = if (isSelectedModelLoaded) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (isSelectedModelLoaded) {
                                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                            ),
                            modifier = Modifier.testTag("chat_model_pill"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                StatusDot(color = dotColor, size = 6.dp)
                                Text(
                                    text = modelPillLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isSelectedModelLoaded) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                )
                                Icon(
                                    imageVector = Icons.Outlined.ExpandMore,
                                    contentDescription = "Toggle model settings",
                                    tint = if (isSelectedModelLoaded) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }

                        // Agent quick toggle chip
                        ComposerStatusChip(
                            label = "Agent",
                            active = uiState.agentModeEnabled,
                            activeContainer = MaterialTheme.colorScheme.primaryContainer,
                            activeContent = MaterialTheme.colorScheme.onPrimaryContainer,
                            onClick = onToggleAgentMode,
                            isToggle = true,
                            modifier = Modifier.testTag("chat_agent_chip"),
                        )

                        // Keep the full transcript viewport once a local conversation starts.
                        if (uiState.messages.isNotEmpty()) Box(Modifier.height(36.dp)) { destination() }

                        val hitlLabel = when (uiState.hitlApprovalMode) {
                            HitlApprovalMode.STRICT_ASK_ALL -> "Strict"
                            HitlApprovalMode.AUTO_READ_GATE_MUTATING -> "Gate"
                            HitlApprovalMode.SESSION_TRUST -> "Trust"
                        }
                        val isTrust = uiState.hitlApprovalMode == HitlApprovalMode.SESSION_TRUST
                        ComposerStatusChip(
                            label = hitlLabel,
                            active = isTrust,
                            activeContainer = MaterialTheme.colorScheme.tertiaryContainer,
                            activeContent = MaterialTheme.colorScheme.onTertiaryContainer,
                            onClick = onToggleConfig,
                            modifier = Modifier.testTag("chat_hitl_chip"),
                        )

                        if (uiState.generationConfig.enableThinking) {
                            ComposerStatusChip(
                                label = "Think ${uiState.generationConfig.thinkingTokenBudget}",
                                active = false,
                                activeContainer = MaterialTheme.colorScheme.surfaceVariant,
                                activeContent = MaterialTheme.colorScheme.onSurfaceVariant,
                                monospace = true,
                                onClick = onToggleConfig,
                                modifier = Modifier.testTag("chat_think_chip"),
                            )
                        }
                    }
                }

                if (uiState.isGenerating) {
                    Button(
                        onClick = onStop,
                        shape = CircleShape,
                        contentPadding = if (isCompact) {
                            PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        } else {
                            ButtonDefaults.ContentPadding
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .testTag("chat_stop_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Stop,
                            contentDescription = "Stop Generation",
                            modifier = Modifier.size(16.dp),
                        )
                        if (!isCompact) {
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Stop", maxLines = 1)
                        }
                    }
                } else {
                    Button(
                        onClick = onSend,
                        enabled = uiState.composerText.isNotBlank() && !uiState.isLoadingModel &&
                            (uiState.apiActive || uiState.loadedModelId != null),
                        shape = CircleShape,
                        contentPadding = if (isCompact) {
                            PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        } else {
                            ButtonDefaults.ContentPadding
                        },
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .testTag("chat_send_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.Send,
                            contentDescription = "Send",
                            modifier = Modifier.size(15.dp),
                        )
                        if (!isCompact) {
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("Send", maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerStatusChip(
    label: String,
    active: Boolean,
    activeContainer: Color,
    activeContent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
    isToggle: Boolean = false,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) activeContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (active) {
                activeContent.copy(alpha = 0.25f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = modifier.then(
            if (isToggle) {
                Modifier.semantics {
                    role = Role.Checkbox
                    selected = active
                    stateDescription = if (active) "On" else "Off"
                }
            } else {
                Modifier
            },
        ),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            ),
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = if (active) activeContent else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
        )
    }
}

@Composable
internal fun StatusDot(
    color: Color,
    size: Dp = 7.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color),
    )
}

internal fun formatShortModelName(displayName: String, maxLength: Int = 20): String {
    val trimmed = displayName.trim()
        .removeSuffix(".litertlm")
        .replace(ABLITERATED_SUFFIX_REGEX, "")
        .replace(INSTRUCT_SUFFIX_REGEX, "")
    return if (trimmed.length <= maxLength) {
        trimmed
    } else {
        trimmed.take((maxLength - 1).coerceAtLeast(1)).trimEnd('-', '_', ' ') + "…"
    }
}

internal fun formatCompactTelemetry(
    telemetry: GenerationTelemetry?,
    activeBackend: HardwareBackend?,
    condensed: Boolean,
): String {
    if (telemetry == null) {
        return activeBackend?.name ?: "Idle"
    }
    return if (condensed) {
        String.format(Locale.US, "%dms · %.0f t/s", telemetry.ttftMs, telemetry.decodeTokensPerSec)
    } else {
        String.format(
            Locale.US,
            "%s · %dms · %.1f t/s · %d MB",
            telemetry.activeBackend.name,
            telemetry.ttftMs,
            telemetry.decodeTokensPerSec,
            telemetry.peakMemoryMb,
        )
    }
}
