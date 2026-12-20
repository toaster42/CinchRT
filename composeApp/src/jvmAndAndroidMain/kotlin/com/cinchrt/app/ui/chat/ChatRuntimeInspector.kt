package com.cinchrt.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.model.HardwareBackend
import kotlin.math.roundToInt

internal data class ChatRuntimeCallbacks(
    val onSelectModel: (String) -> Unit,
    val onSelectBackendMode: (ChatBackendMode) -> Unit,
    val onLoadModel: () -> Unit,
    val onUnloadModel: () -> Unit,
    val onUpdateTemperature: (Float) -> Unit,
    val onUpdateTopK: (Int) -> Unit,
    val onUpdateMaxTokens: (Int) -> Unit,
    val onUpdateEnableThinking: (Boolean) -> Unit,
    val onUpdateThinkingTokenBudget: (Int) -> Unit,
    val onSetAgentMode: (Boolean) -> Unit,
    val onSetHitlApprovalMode: (HitlApprovalMode) -> Unit,
    val onOpenWebSearchKeyDialog: () -> Unit,
    val onOpenToolsModal: () -> Unit,
    val onClearMessages: () -> Unit,
)

@Composable
internal fun ChatRuntimeInspectorDrawer(
    uiState: ChatScreenUiState,
    callbacks: ChatRuntimeCallbacks,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .width(300.dp)
            .fillMaxHeight()
            .testTag("chat_runtime_inspector"),
    ) {
        VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Runtime Config",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Close runtime config",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ChatRuntimeControlsBody(
                        uiState = uiState,
                        callbacks = callbacks,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatRuntimeModalSheet(
    uiState: ChatScreenUiState,
    callbacks: ChatRuntimeCallbacks,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("chat_runtime_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Runtime Config",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                TextButton(onClick = onDismiss) {
                    Text("Done")
                }
            }
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(top = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val statusMsg = uiState.statusMessage
                if (!statusMsg.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = statusMsg,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
                val errorMsg = uiState.errorMessage
                if (!errorMsg.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = errorMsg,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
                ChatRuntimeControlsBody(
                    uiState = uiState,
                    callbacks = callbacks,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ChatRuntimeControlsBody(
    uiState: ChatScreenUiState,
    callbacks: ChatRuntimeCallbacks,
) {
    var modelMenuExpanded by remember { mutableStateOf(false) }

    // Section 1: MODEL & BACKEND
    InspectorSectionHeader("MODEL & BACKEND")

    ExposedDropdownMenuBox(
        expanded = modelMenuExpanded,
        onExpandedChange = { modelMenuExpanded = !modelMenuExpanded },
    ) {
        OutlinedTextField(
            value = uiState.selectedModel?.displayName ?: "No installed models",
            onValueChange = {},
            readOnly = true,
            label = { Text("Installed Model") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelMenuExpanded) },
            singleLine = true,
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = modelMenuExpanded,
            onDismissRequest = { modelMenuExpanded = false },
        ) {
            uiState.installedModels.forEach { model ->
                DropdownMenuItem(
                    text = { Text(model.displayName) },
                    onClick = {
                        callbacks.onSelectModel(model.id)
                        modelMenuExpanded = false
                    },
                )
            }
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilterChip(
            selected = uiState.backendMode is ChatBackendMode.Auto,
            onClick = { callbacks.onSelectBackendMode(ChatBackendMode.Auto) },
            label = { Text("Auto") },
        )
        HardwareBackend.entries.forEach { backend ->
            FilterChip(
                selected = uiState.backendMode == ChatBackendMode.Pinned(backend),
                onClick = { callbacks.onSelectBackendMode(ChatBackendMode.Pinned(backend)) },
                label = { Text(backend.name) },
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = callbacks.onLoadModel,
            enabled = uiState.selectedModel != null && !uiState.isLoadingModel,
            modifier = Modifier
                .weight(1f)
                .testTag("chat_load_model_button"),
        ) {
            Text(
                when {
                    uiState.isLoadingModel -> "Loading…"
                    uiState.loadedModelId == uiState.selectedModelId && uiState.loadedModelId != null -> "Reload"
                    else -> "Load Model"
                },
                maxLines = 1,
            )
        }
        if (uiState.loadedModelId != null) {
            OutlinedButton(onClick = callbacks.onUnloadModel) {
                Text("Unload", maxLines = 1)
            }
        }
    }

    if (uiState.isLoadingModel) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

    // Section 2: AGENT & SAFETY
    InspectorSectionHeader("AGENT & SAFETY")

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Agent Mode",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Multi-step workspace & web tools",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = uiState.agentModeEnabled,
            onCheckedChange = callbacks.onSetAgentMode,
            modifier = Modifier.testTag("chat_agent_mode_switch"),
        )
    }

    Text(
        text = "Tool Approval Policy (HITL)",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        HitlApprovalMode.entries.forEach { mode ->
            FilterChip(
                selected = uiState.hitlApprovalMode == mode,
                onClick = { callbacks.onSetHitlApprovalMode(mode) },
                modifier = Modifier.testTag("chat_hitl_mode_${mode.name}"),
                label = { Text(hitlModeLabel(mode)) },
            )
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedButton(
            onClick = callbacks.onOpenWebSearchKeyDialog,
            modifier = Modifier.testTag("chat_web_search_key_button"),
        ) {
            Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(if (uiState.hasWebSearchApiKey) "Brave Key (Saved)" else "Brave Search Key")
        }
        OutlinedButton(
            onClick = callbacks.onOpenToolsModal,
            modifier = Modifier.testTag("chat_open_tools_button"),
        ) {
            Icon(Icons.Outlined.Build, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                if (uiState.activeExternalToolCount > 0) {
                    "Tools & MCP (${uiState.activeExternalToolCount})"
                } else {
                    "Tools & MCP"
                },
            )
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

    // Section 3: REASONING & SAMPLING
    InspectorSectionHeader("REASONING & SAMPLING")

    val config = uiState.generationConfig
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Thinking Traces",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Stream collapsible reasoning",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = config.enableThinking,
            onCheckedChange = callbacks.onUpdateEnableThinking,
            modifier = Modifier.testTag("chat_thinking_toggle"),
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CompactSliderLabel(label = "Thinking Budget", value = "${config.thinkingTokenBudget} tok")
        Slider(
            value = config.thinkingTokenBudget.toFloat().coerceIn(0f, GenerationConfig.MAX_THINKING_TOKEN_BUDGET.toFloat()),
            onValueChange = { callbacks.onUpdateThinkingTokenBudget((it / THINKING_BUDGET_STEP).roundToInt() * THINKING_BUDGET_STEP) },
            valueRange = 0f..GenerationConfig.MAX_THINKING_TOKEN_BUDGET.toFloat(),
            steps = THINKING_BUDGET_SLIDER_STEPS,
            enabled = config.enableThinking,
            modifier = Modifier.testTag("chat_thinking_budget_slider"),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            THINKING_BUDGET_PRESETS.forEach { preset ->
                FilterChip(
                    selected = config.thinkingTokenBudget == preset,
                    onClick = { callbacks.onUpdateThinkingTokenBudget(preset) },
                    enabled = config.enableThinking,
                    modifier = Modifier.testTag("chat_thinking_budget_preset_$preset"),
                    label = { Text(preset.toString()) },
                )
            }
        }

        CompactSliderLabel(label = "Temperature", value = "%.2f".format(config.temperature))
        Slider(
            value = config.temperature,
            onValueChange = callbacks.onUpdateTemperature,
            valueRange = 0f..1.5f,
            steps = 14,
        )

        CompactSliderLabel(label = "Top-K", value = config.topK.toString())
        Slider(
            value = config.topK.toFloat(),
            onValueChange = { callbacks.onUpdateTopK(it.roundToInt()) },
            valueRange = 1f..100f,
        )

        CompactSliderLabel(label = "Max Output Tokens", value = config.maxOutputTokens.toString())
        Slider(
            value = config.maxOutputTokens.toFloat().coerceIn(64f, GenerationConfig.MAX_MAX_OUTPUT_TOKENS.toFloat()),
            onValueChange = { callbacks.onUpdateMaxTokens((it / 32f).roundToInt() * 32) },
            valueRange = 64f..GenerationConfig.MAX_MAX_OUTPUT_TOKENS.toFloat(),
        )
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

    TextButton(
        onClick = callbacks.onClearMessages,
        enabled = uiState.messages.isNotEmpty(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Clear Conversation")
    }
}

@Composable
private fun InspectorSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall.copy(
            letterSpacing = 0.6.sp,
            fontWeight = FontWeight.Bold,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun CompactSliderLabel(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = FontFamily.Monospace,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private const val THINKING_BUDGET_STEP = 512
private const val THINKING_BUDGET_SLIDER_STEPS = (GenerationConfig.MAX_THINKING_TOKEN_BUDGET / THINKING_BUDGET_STEP) - 1
private val THINKING_BUDGET_PRESETS = listOf(0, 1024, 2048, 4096, 8192)

internal fun hitlModeLabel(mode: HitlApprovalMode): String = when (mode) {
    HitlApprovalMode.STRICT_ASK_ALL -> "Strict (Ask All)"
    HitlApprovalMode.AUTO_READ_GATE_MUTATING -> "Auto Read / Gate Mutating"
    HitlApprovalMode.SESSION_TRUST -> "Session Trust"
}
