package com.cinchrt.app.ui.chat

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ClearAll
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.ui.components.GpuAcceleratorSetupBanner
import com.cinchrt.app.ui.models.HighRamConfirmationDialog
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.chat.ChatRole
import com.cinchrt.shared.chat.ChatTurn
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    isExpanded: Boolean,
    modifier: Modifier = Modifier,
    onOpenToolsModal: () -> Unit = {},
    onOpenFileInEditor: ((path: String, line: Int?) -> Unit)? = null,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val platformUiActions = LocalPlatformUiActions.current
    var showWebSearchKeyDialog by rememberSaveable { mutableStateOf(false) }

    uiState.pendingHighRamModel?.let { model ->
        val estimatedMb = model.estimatedRamMb
            ?: (model.fileSizeBytes / (1024L * 1024L)).toInt().coerceAtLeast(1)
        HighRamConfirmationDialog(
            modelName = model.displayName,
            estimatedRamMb = estimatedMb,
            deviceTotalRamMb = uiState.deviceTotalRamMb,
            actionLabel = "Load Anyway",
            onConfirm = viewModel::confirmHighRamLoad,
            onDismiss = viewModel::dismissHighRamConfirmation,
        )
    }

    if (showWebSearchKeyDialog) {
        WebSearchApiKeyDialog(
            hasKey = uiState.hasWebSearchApiKey,
            maskedKey = uiState.maskedWebSearchApiKey,
            onSaveKey = { key ->
                viewModel.saveWebSearchApiKey(
                    apiKey = key,
                    savedMessage = platformUiActions.secretSavedMessage("Brave Search API key"),
                    storageErrorMessage = platformUiActions.secretStorageErrorMessage("Brave Search API key"),
                )
                showWebSearchKeyDialog = false
            },
            onClearKey = {
                viewModel.clearWebSearchApiKey()
                showWebSearchKeyDialog = false
            },
            onDismiss = { showWebSearchKeyDialog = false },
        )
    }

    val runtimeCallbacks = remember(viewModel, onOpenToolsModal) {
        ChatRuntimeCallbacks(
            onSelectModel = viewModel::selectModel,
            onSelectBackendMode = viewModel::selectBackendMode,
            onLoadModel = viewModel::requestLoadSelectedModel,
            onUnloadModel = viewModel::unloadModel,
            onUpdateTemperature = viewModel::updateTemperature,
            onUpdateTopK = viewModel::updateTopK,
            onUpdateMaxTokens = viewModel::updateMaxOutputTokens,
            onUpdateEnableThinking = viewModel::updateEnableThinking,
            onUpdateThinkingTokenBudget = viewModel::updateThinkingTokenBudget,
            onSetAgentMode = viewModel::setAgentMode,
            onSetHitlApprovalMode = viewModel::setHitlApprovalMode,
            onRefreshConnectivity = viewModel::refreshConnectivity,
            onOpenWebSearchKeyDialog = { showWebSearchKeyDialog = true },
            onOpenToolsModal = onOpenToolsModal,
            onClearMessages = viewModel::clearMessages,
        )
    }

    if (isExpanded) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .testTag("chat_expanded_layout")
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(0.42f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (uiState.gpuSetupState !is GpuAcceleratorSetupState.NotApplicable) {
                    GpuAcceleratorSetupBanner(
                        state = uiState.gpuSetupState,
                        onStartDownload = viewModel::startGpuSetupDownload,
                        onCancelDownload = viewModel::cancelGpuSetupDownload,
                    )
                }
                ChatRuntimeControlsCard(
                    uiState = uiState,
                    callbacks = runtimeCallbacks,
                )
            }

            Column(
                modifier = Modifier
                    .weight(0.58f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ChatConversationPane(
                    uiState = uiState,
                    onComposerChange = viewModel::updateComposerText,
                    onSend = viewModel::sendMessage,
                    onStop = viewModel::stopGeneration,
                    onApproveToolCall = viewModel::approveToolCall,
                    onRejectToolCall = viewModel::rejectToolCall,
                    onRevokeSessionTrust = viewModel::revokeSessionTrust,
                    onOpenFileInEditor = onOpenFileInEditor,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    } else {
        var configExpanded by rememberSaveable { mutableStateOf(false) }

        Column(
            modifier = modifier
                .fillMaxSize()
                .testTag("chat_compact_layout")
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val modelTitle = uiState.selectedModel?.displayName ?: "No model installed"
                            val loadedBadge = if (uiState.loadedModelId != null) {
                                "Loaded (${uiState.activeBackend?.name ?: "Active"})"
                            } else {
                                "Not loaded"
                            }
                            Text(
                                text = modelTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "$loadedBadge • ${uiState.backendMode.label()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!configExpanded && uiState.loadedModelId == null && uiState.selectedModel != null) {
                                FilledTonalButton(
                                    onClick = viewModel::requestLoadSelectedModel,
                                    enabled = !uiState.isLoadingModel,
                                    modifier = Modifier.testTag("chat_load_model_button"),
                                ) {
                                    Text(if (uiState.isLoadingModel) "Loading…" else "Load")
                                }
                            }
                            IconButton(
                                onClick = { configExpanded = !configExpanded },
                                modifier = Modifier.testTag("chat_toggle_config_button"),
                            ) {
                                Icon(
                                    imageVector = if (configExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    contentDescription = "Toggle runtime configuration",
                                )
                            }
                        }
                    }

                    if (configExpanded) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ChatRuntimeControlsBody(
                                uiState = uiState,
                                callbacks = runtimeCallbacks,
                            )
                        }
                    }
                }
            }

            if (uiState.gpuSetupState !is GpuAcceleratorSetupState.NotApplicable) {
                GpuAcceleratorSetupBanner(
                    state = uiState.gpuSetupState,
                    onStartDownload = viewModel::startGpuSetupDownload,
                    onCancelDownload = viewModel::cancelGpuSetupDownload,
                )
            }

            ChatConversationPane(
                uiState = uiState,
                onComposerChange = viewModel::updateComposerText,
                onSend = viewModel::sendMessage,
                onStop = viewModel::stopGeneration,
                onApproveToolCall = viewModel::approveToolCall,
                onRejectToolCall = viewModel::rejectToolCall,
                onRevokeSessionTrust = viewModel::revokeSessionTrust,
                onOpenFileInEditor = onOpenFileInEditor,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}

private data class ChatRuntimeCallbacks(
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
    val onRefreshConnectivity: () -> Unit,
    val onOpenWebSearchKeyDialog: () -> Unit,
    val onOpenToolsModal: () -> Unit,
    val onClearMessages: () -> Unit,
)

@Composable
private fun ChatRuntimeControlsCard(
    uiState: ChatScreenUiState,
    callbacks: ChatRuntimeCallbacks,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Tune, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Runtime & Sampling Config",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            ChatRuntimeControlsBody(
                uiState = uiState,
                callbacks = callbacks,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ChatRuntimeControlsBody(
    uiState: ChatScreenUiState,
    callbacks: ChatRuntimeCallbacks,
) {
    var modelMenuExpanded by remember { mutableStateOf(false) }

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

    Text(
        text = "Backend Mode",
        style = MaterialTheme.typography.labelLarge,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilterChip(
            selected = uiState.backendMode is ChatBackendMode.Auto,
            onClick = { callbacks.onSelectBackendMode(ChatBackendMode.Auto) },
            label = { Text(ChatBackendMode.Auto.label()) },
        )
        HardwareBackend.entries.forEach { backend ->
            FilterChip(
                selected = uiState.backendMode == ChatBackendMode.Pinned(backend),
                onClick = { callbacks.onSelectBackendMode(ChatBackendMode.Pinned(backend)) },
                label = { Text(backend.name) },
            )
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = callbacks.onLoadModel,
            enabled = uiState.selectedModel != null && !uiState.isLoadingModel,
            modifier = Modifier.testTag("chat_load_model_button"),
        ) {
            Text(
                when {
                    uiState.isLoadingModel -> "Loading…"
                    uiState.loadedModelId == uiState.selectedModelId && uiState.loadedModelId != null -> "Reload Model"
                    else -> "Load Model"
                },
            )
        }
        if (uiState.loadedModelId != null) {
            OutlinedButton(onClick = callbacks.onUnloadModel) {
                Text("Unload")
            }
        }
        TextButton(onClick = callbacks.onClearMessages) {
            Icon(Icons.Outlined.ClearAll, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Clear")
        }
    }

    if (uiState.isLoadingModel) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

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
                text = "Enable multi-step workspace & web tool loop",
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

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        AssistChip(
            onClick = {},
            modifier = Modifier.testTag("chat_workspace_badge"),
            label = {
                Text(
                    text = "Workspace: ${uiState.activeWorkspaceName ?: "None"}",
                    style = MaterialTheme.typography.labelSmall,
                )
            },
        )
        AssistChip(
            onClick = callbacks.onRefreshConnectivity,
            modifier = Modifier.testTag("chat_connectivity_badge"),
            label = {
                Text(
                    text = if (uiState.isOnline) "Web Tools: Online" else "Web Tools: Offline",
                    style = MaterialTheme.typography.labelSmall,
                )
            },
            colors = AssistChipDefaults.assistChipColors(
                containerColor = if (uiState.isOnline) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                labelColor = if (uiState.isOnline) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ),
        )
    }

    Text(
        text = "Tool Approval Policy (HITL)",
        style = MaterialTheme.typography.labelLarge,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        OutlinedButton(
            onClick = callbacks.onOpenWebSearchKeyDialog,
            modifier = Modifier.testTag("chat_web_search_key_button"),
        ) {
            Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(if (uiState.hasWebSearchApiKey) "Brave Search Key (Saved)" else "Brave Search Key")
        }
        OutlinedButton(
            onClick = callbacks.onOpenToolsModal,
            modifier = Modifier.testTag("chat_open_tools_button"),
        ) {
            Icon(Icons.Outlined.Build, contentDescription = null, modifier = Modifier.size(18.dp))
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
                text = "Stream collapsible model reasoning",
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
        Text(
            text = "Thinking Budget: ${config.thinkingTokenBudget} tokens",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = config.thinkingTokenBudget.toFloat().coerceIn(0f, 2048f),
            onValueChange = { callbacks.onUpdateThinkingTokenBudget((it / 256f).roundToInt() * 256) },
            valueRange = 0f..2048f,
            steps = 7,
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

        Text(
            text = "Temperature: ${"%.2f".format(config.temperature)}",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = config.temperature,
            onValueChange = callbacks.onUpdateTemperature,
            valueRange = 0f..1.5f,
            steps = 14,
        )

        Text(
            text = "Top-K: ${config.topK}",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = config.topK.toFloat(),
            onValueChange = { callbacks.onUpdateTopK(it.roundToInt()) },
            valueRange = 1f..100f,
        )

        Text(
            text = "Max Output Tokens: ${config.maxOutputTokens}",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = config.maxOutputTokens.toFloat(),
            onValueChange = { callbacks.onUpdateMaxTokens((it / 32f).roundToInt() * 32) },
            valueRange = 64f..2048f,
        )
    }
}

private val THINKING_BUDGET_PRESETS = listOf(0, 256, 512, 1024, 2048)

private fun hitlModeLabel(mode: HitlApprovalMode): String = when (mode) {
    HitlApprovalMode.STRICT_ASK_ALL -> "Strict (Ask All)"
    HitlApprovalMode.AUTO_READ_GATE_MUTATING -> "Auto Read / Gate Mutating"
    HitlApprovalMode.SESSION_TRUST -> "Session Trust"
}

@Composable
private fun WebSearchApiKeyDialog(
    hasKey: Boolean,
    maskedKey: String?,
    onSaveKey: (String) -> Unit,
    onClearKey: () -> Unit,
    onDismiss: () -> Unit,
) {
    var keyInput by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Brave Search API Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (LocalPlatformUiActions.current.supportsTermuxSetup) {
                        "Optional Brave Search subscription key for web_search. Encrypted with Android Keystore (AES-GCM) and sent only to api.search.brave.com. Without a key, web_search falls back to keyless DuckDuckGo Lite."
                    } else {
                        "Optional Brave Search subscription key for web_search. Encrypted at rest (AES-256-GCM) and sent only to api.search.brave.com. Without a key, web_search falls back to keyless DuckDuckGo Lite."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (hasKey && maskedKey != null) {
                    Text(
                        text = "Current key: $maskedKey",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    label = { Text(if (hasKey) "Replace Brave API Key" else "Brave API Key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("chat_web_search_key_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSaveKey(keyInput) },
                enabled = keyInput.isNotBlank(),
                modifier = Modifier.testTag("chat_web_search_key_save"),
            ) {
                Text("Save Key")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasKey) {
                    TextButton(
                        onClick = onClearKey,
                        modifier = Modifier.testTag("chat_web_search_key_clear"),
                    ) {
                        Text("Clear")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        },
    )
}

@Composable
private fun ChatConversationPane(
    uiState: ChatScreenUiState,
    onComposerChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onApproveToolCall: (String) -> Unit,
    onRejectToolCall: (String) -> Unit,
    onRevokeSessionTrust: () -> Unit,
    onOpenFileInEditor: ((path: String, line: Int?) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LiveTelemetryBanner(
            activeBackend = uiState.activeBackend,
            fallbackHistory = uiState.fallbackHistory,
            telemetry = uiState.latestTelemetry,
            loadedModelId = uiState.loadedModelId,
        )

        if (uiState.hitlApprovalMode == HitlApprovalMode.SESSION_TRUST) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("chat_session_trust_banner"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Session Trust active: all tools auto-approved without confirmation.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onRevokeSessionTrust,
                        modifier = Modifier.testTag("chat_session_trust_revoke_button"),
                    ) {
                        Text("Revoke")
                    }
                }
            }
        }

        if (!uiState.statusMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = uiState.statusMessage,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }

        if (!uiState.errorMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = uiState.errorMessage,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }

        val listState = rememberLazyListState()
        val coroutineScope = rememberCoroutineScope()
        val hasOutputBelow by remember { derivedStateOf { listState.canScrollForward } }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("chat_messages_list"),
                contentPadding = PaddingValues(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (uiState.messages.isEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            ),
                        ) {
                            Text(
                                text = "Select and load an installed .litertlm model, then ask a coding question offline.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    items(uiState.messages, key = { it.id }) { turn ->
                        ChatTurnBubble(
                            turn = turn,
                            onApproveToolCall = onApproveToolCall,
                            onRejectToolCall = onRejectToolCall,
                            onOpenFileInEditor = onOpenFileInEditor,
                        )
                    }
                }
            }

            if (uiState.isGenerating && uiState.pendingApprovalCallId == null && hasOutputBelow) {
                StreamingBelowIndicator(
                    onClick = {
                        coroutineScope.launch {
                            scrollListToBottom(listState)
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = uiState.composerText,
                onValueChange = onComposerChange,
                placeholder = { Text("Ask a local coding question…") },
                maxLines = 4,
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat_composer_input"),
            )
            if (uiState.isGenerating) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.testTag("chat_stop_button"),
                ) {
                    Icon(Icons.Outlined.Stop, contentDescription = "Stop Generation")
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Stop")
                }
            } else {
                Button(
                    onClick = onSend,
                    enabled = uiState.composerText.isNotBlank(),
                    modifier = Modifier.testTag("chat_send_button"),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Send")
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Send")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveTelemetryBanner(
    activeBackend: HardwareBackend?,
    fallbackHistory: List<FallbackAttempt>,
    telemetry: GenerationTelemetry?,
    loadedModelId: String?,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("chat_telemetry_banner"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AssistChip(
                    onClick = {},
                    label = {
                        Text(
                            text = if (activeBackend != null) {
                                "Backend: ${activeBackend.name}"
                            } else {
                                "Backend: Idle"
                            },
                            style = MaterialTheme.typography.labelSmall,
                        )
                    },
                )
                if (fallbackHistory.isNotEmpty() && activeBackend != null) {
                    val primaryFailure = fallbackHistory.first()
                    AssistChip(
                        onClick = {},
                        label = {
                            Text(
                                text = "${primaryFailure.backend.name} -> ${activeBackend.name}: ${primaryFailure.message}",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            labelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        ),
                    )
                }
                if (loadedModelId != null) {
                    AssistChip(
                        onClick = {},
                        label = {
                            Text(
                                text = "Model: $loadedModelId",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                    )
                }
            }

            if (telemetry != null) {
                Text(
                    text = "TTFT ${telemetry.ttftMs} ms • Prefill ${"%.1f".format(telemetry.prefillTokensPerSec)} tok/s • Decode ${"%.1f".format(telemetry.decodeTokensPerSec)} tok/s • Peak ${telemetry.peakMemoryMb} MB",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "TTFT -- ms • Prefill -- tok/s • Decode -- tok/s • Peak -- MB",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private suspend fun scrollListToBottom(listState: LazyListState) {
    val lastIndex = listState.layoutInfo.totalItemsCount - 1
    if (lastIndex < 0) return

    listState.animateScrollToItem(lastIndex)
    // A tall single assistant turn can remain taller than the viewport after aligning its top
    // edge; advance by remaining bottom overflow without using Int.MAX_VALUE offsets.
    var iterations = 0
    while (listState.canScrollForward && iterations < 16) {
        val layoutInfo = listState.layoutInfo
        val currentLastIndex = layoutInfo.totalItemsCount - 1
        if (currentLastIndex < 0) break
        val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull() ?: break
        if (lastVisible.index < currentLastIndex) {
            listState.animateScrollToItem(currentLastIndex)
        } else {
            val remaining = (lastVisible.offset + lastVisible.size + layoutInfo.afterContentPadding) -
                layoutInfo.viewportEndOffset
            val delta = if (remaining > 0) remaining.toFloat() else layoutInfo.viewportSize.height.toFloat()
            if (delta <= 0f) break
            val consumed = listState.animateScrollBy(delta)
            if (consumed <= 0.5f) break
        }
        iterations += 1
    }
}

@Composable
private fun ChatTurnBubble(
    turn: ChatTurn,
    onApproveToolCall: (String) -> Unit,
    onRejectToolCall: (String) -> Unit,
    onCopyMessage: ((String) -> Unit)? = null,
    onOpenFileInEditor: ((path: String, line: Int?) -> Unit)? = null,
) {
    val isUser = turn.role == ChatRole.USER
    val containerColor = if (isUser) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
    }
    val contentColor = if (isUser) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val platformUiActions = LocalPlatformUiActions.current
    var copied by remember(turn.id) { mutableStateOf(false) }
    var copyCount by remember(turn.id) { mutableIntStateOf(0) }

    LaunchedEffect(copyCount) {
        if (copyCount > 0) {
            delay(2000L)
            copied = false
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isUser) "You" else "Assistant",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = contentColor,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (turn.isStreaming) {
                        Text(
                            text = "Streaming…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else if (turn.wasCancelled) {
                        Text(
                            text = "Stopped",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (!isUser && turn.text.isNotEmpty()) {
                        if (copied) {
                            Text(
                                text = "Copied",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("chat_copied_indicator_${turn.id}"),
                            )
                        }
                        IconButton(
                            onClick = {
                                platformUiActions.copyToClipboard("Assistant message", turn.text)
                                onCopyMessage?.invoke(turn.text)
                                copied = true
                                copyCount += 1
                            },
                            modifier = Modifier.testTag("chat_copy_message_${turn.id}"),
                        ) {
                            Icon(
                                imageVector = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                                contentDescription = if (copied) "Copied" else "Copy message",
                                tint = if (copied) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
            }
            if (!isUser && (turn.isThinking || turn.thinkingText.isNotBlank())) {
                ThinkingTraceCard(
                    turnId = turn.id,
                    thinkingText = turn.thinkingText,
                    isThinking = turn.isThinking,
                    thinkingDurationMs = turn.thinkingDurationMs,
                    hasAnswerStarted = turn.text.isNotEmpty(),
                )
            }
            if (!isUser && turn.toolCalls.isNotEmpty()) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    turn.toolCalls.forEach { trace ->
                        key(trace.id) {
                            ToolCallTimelineCard(
                                trace = trace,
                                onApprove = onApproveToolCall,
                                onReject = onRejectToolCall,
                                onOpenInEditor = onOpenFileInEditor,
                            )
                        }
                    }
                }
            }
            when {
                isUser -> {
                    Text(
                        text = turn.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = contentColor,
                    )
                }
                turn.isStreaming && turn.text.isEmpty() && !turn.isThinking && turn.toolCalls.isEmpty() -> {
                    TypingIndicator()
                }
                turn.text.isNotEmpty() -> {
                    MarkdownMessageContent(
                        markdown = turn.text,
                        textColor = contentColor,
                    )
                }
            }
            turn.telemetry?.let { t ->
                Text(
                    text = "${t.activeBackend.name} • TTFT ${t.ttftMs} ms • ${"%.1f".format(t.decodeTokensPerSec)} tok/s • ${t.peakMemoryMb} MB",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
