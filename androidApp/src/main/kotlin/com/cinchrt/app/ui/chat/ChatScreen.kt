package com.cinchrt.app.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ClearAll
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinchrt.app.ui.models.HighRamConfirmationDialog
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
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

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
                ChatRuntimeControlsCard(
                    uiState = uiState,
                    onSelectModel = viewModel::selectModel,
                    onSelectBackendMode = viewModel::selectBackendMode,
                    onLoadModel = viewModel::requestLoadSelectedModel,
                    onUnloadModel = viewModel::unloadModel,
                    onUpdateTemperature = viewModel::updateTemperature,
                    onUpdateTopK = viewModel::updateTopK,
                    onUpdateMaxTokens = viewModel::updateMaxOutputTokens,
                    onClearMessages = viewModel::clearMessages,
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
                            if (uiState.loadedModelId == null && uiState.selectedModel != null) {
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
                        ChatRuntimeControlsBody(
                            uiState = uiState,
                            onSelectModel = viewModel::selectModel,
                            onSelectBackendMode = viewModel::selectBackendMode,
                            onLoadModel = viewModel::requestLoadSelectedModel,
                            onUnloadModel = viewModel::unloadModel,
                            onUpdateTemperature = viewModel::updateTemperature,
                            onUpdateTopK = viewModel::updateTopK,
                            onUpdateMaxTokens = viewModel::updateMaxOutputTokens,
                            onClearMessages = viewModel::clearMessages,
                        )
                    }
                }
            }

            ChatConversationPane(
                uiState = uiState,
                onComposerChange = viewModel::updateComposerText,
                onSend = viewModel::sendMessage,
                onStop = viewModel::stopGeneration,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ChatRuntimeControlsCard(
    uiState: ChatScreenUiState,
    onSelectModel: (String) -> Unit,
    onSelectBackendMode: (ChatBackendMode) -> Unit,
    onLoadModel: () -> Unit,
    onUnloadModel: () -> Unit,
    onUpdateTemperature: (Float) -> Unit,
    onUpdateTopK: (Int) -> Unit,
    onUpdateMaxTokens: (Int) -> Unit,
    onClearMessages: () -> Unit,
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
                onSelectModel = onSelectModel,
                onSelectBackendMode = onSelectBackendMode,
                onLoadModel = onLoadModel,
                onUnloadModel = onUnloadModel,
                onUpdateTemperature = onUpdateTemperature,
                onUpdateTopK = onUpdateTopK,
                onUpdateMaxTokens = onUpdateMaxTokens,
                onClearMessages = onClearMessages,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ChatRuntimeControlsBody(
    uiState: ChatScreenUiState,
    onSelectModel: (String) -> Unit,
    onSelectBackendMode: (ChatBackendMode) -> Unit,
    onLoadModel: () -> Unit,
    onUnloadModel: () -> Unit,
    onUpdateTemperature: (Float) -> Unit,
    onUpdateTopK: (Int) -> Unit,
    onUpdateMaxTokens: (Int) -> Unit,
    onClearMessages: () -> Unit,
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
                        onSelectModel(model.id)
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
            onClick = { onSelectBackendMode(ChatBackendMode.Auto) },
            label = { Text("Auto (NPU -> GPU -> CPU)") },
        )
        HardwareBackend.entries.forEach { backend ->
            FilterChip(
                selected = uiState.backendMode == ChatBackendMode.Pinned(backend),
                onClick = { onSelectBackendMode(ChatBackendMode.Pinned(backend)) },
                label = { Text(backend.name) },
            )
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = onLoadModel,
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
            OutlinedButton(onClick = onUnloadModel) {
                Text("Unload")
            }
        }
        TextButton(onClick = onClearMessages) {
            Icon(Icons.Outlined.ClearAll, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Clear")
        }
    }

    if (uiState.isLoadingModel) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }

    val config = uiState.generationConfig
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Temperature: ${"%.2f".format(config.temperature)}",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = config.temperature,
            onValueChange = onUpdateTemperature,
            valueRange = 0f..1.5f,
            steps = 14,
        )

        Text(
            text = "Top-K: ${config.topK}",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = config.topK.toFloat(),
            onValueChange = { onUpdateTopK(it.roundToInt()) },
            valueRange = 1f..100f,
        )

        Text(
            text = "Max Output Tokens: ${config.maxOutputTokens}",
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(
            value = config.maxOutputTokens.toFloat(),
            onValueChange = { onUpdateMaxTokens((it / 32f).roundToInt() * 32) },
            valueRange = 64f..2048f,
        )
    }
}

@Composable
private fun ChatConversationPane(
    uiState: ChatScreenUiState,
    onComposerChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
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
                        ChatTurnBubble(turn = turn)
                    }
                }
            }

            if (uiState.isGenerating && hasOutputBelow) {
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
    onCopyMessage: ((String) -> Unit)? = null,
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
    val context = LocalContext.current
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
            verticalArrangement = Arrangement.spacedBy(4.dp),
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
                                context.getSystemService(ClipboardManager::class.java)
                                    ?.setPrimaryClip(ClipData.newPlainText("Assistant message", turn.text))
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
            when {
                isUser -> {
                    Text(
                        text = turn.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = contentColor,
                    )
                }
                turn.isStreaming && turn.text.isEmpty() -> {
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
