package com.cinchrt.app.ui.chat

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.ui.components.GpuAcceleratorSetupBanner
import com.cinchrt.app.ui.models.HighRamConfirmationDialog
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.chat.ChatRole
import com.cinchrt.shared.chat.ChatTurn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    var configOpen by rememberSaveable { mutableStateOf(false) }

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
            onOpenWebSearchKeyDialog = { showWebSearchKeyDialog = true },
            onOpenToolsModal = onOpenToolsModal,
            onClearMessages = viewModel::clearMessages,
        )
    }

    if (!uiState.apiActive && !isExpanded && configOpen) {
        ChatRuntimeModalSheet(
            uiState = uiState,
            callbacks = runtimeCallbacks,
            onDismiss = { configOpen = false },
        )
    }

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

    val layoutTestTag = if (isExpanded) "chat_expanded_layout" else "chat_compact_layout"
    val showActionableGpuBanner =
        uiState.gpuSetupState !is GpuAcceleratorSetupState.NotApplicable &&
            uiState.gpuSetupState !is GpuAcceleratorSetupState.Ready

    Row(
        modifier = modifier
            .fillMaxSize()
            .testTag(layoutTestTag),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            val destination: @Composable () -> Unit = {
                DestinationBar(viewModel.chatSessionController, uiState) { configOpen = false }
            }
            if (uiState.apiActive || uiState.messages.isEmpty()) destination()
            if (!uiState.apiActive) ChatSlimToolbar(
                uiState = uiState,
                configOpen = configOpen,
                onRefreshConnectivity = viewModel::refreshConnectivity,
                onClearMessages = viewModel::clearMessages,
                onToggleConfig = { configOpen = !configOpen },
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (isExpanded) Modifier.widthIn(max = 820.dp) else Modifier)
                        .padding(horizontal = if (isExpanded) 16.dp else 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!uiState.apiActive && showActionableGpuBanner) {
                        GpuAcceleratorSetupBanner(
                            state = uiState.gpuSetupState,
                            onStartDownload = viewModel::startGpuSetupDownload,
                            onCancelDownload = viewModel::cancelGpuSetupDownload,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }

                    val activeBackend = uiState.activeBackend
                    if (!uiState.apiActive && uiState.fallbackHistory.isNotEmpty() && activeBackend != null) {
                        val primaryFailure = uiState.fallbackHistory.first()
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                                .testTag("chat_fallback_banner"),
                        ) {
                            Text(
                                text = "Backend fallback: ${primaryFailure.backend.name} -> ${activeBackend.name}: ${primaryFailure.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }

                    if (!uiState.apiActive && uiState.hitlApprovalMode == HitlApprovalMode.SESSION_TRUST) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                                .testTag("chat_session_trust_banner"),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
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
                                    onClick = viewModel::revokeSessionTrust,
                                    modifier = Modifier.testTag("chat_session_trust_revoke_button"),
                                ) {
                                    Text("Revoke")
                                }
                            }
                        }
                    }

                    val statusMessage = uiState.statusMessage.takeUnless { uiState.apiActive }
                    if (!statusMessage.isNullOrBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = statusMessage,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }

                    val errorMessage = uiState.errorMessage
                    if (!errorMessage.isNullOrBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = errorMessage,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }

                    ChatMessagesArea(
                        uiState = uiState,
                        onLoadSelectedModel = viewModel::requestLoadSelectedModel,
                        onApproveToolCall = viewModel::approveToolCall,
                        onRejectToolCall = viewModel::rejectToolCall,
                        onOpenFileInEditor = onOpenFileInEditor,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )

                    ChatComposerDock(
                        destination = destination,
                        uiState = uiState,
                        isCompact = !isExpanded,
                        onComposerChange = { viewModel.updateComposerText(it, uiState) },
                        onSend = { viewModel.sendMessage(uiState) },
                        onStop = viewModel::stopGeneration,
                        onToggleConfig = { configOpen = !configOpen },
                        onToggleAgentMode = { viewModel.setAgentMode(!uiState.agentModeEnabled) },
                        modifier = Modifier.padding(bottom = if (isExpanded) 12.dp else 10.dp),
                    )
                }
            }
        }

        if (!uiState.apiActive && isExpanded && configOpen) {
            ChatRuntimeInspectorDrawer(
                uiState = uiState,
                callbacks = runtimeCallbacks,
                onClose = { configOpen = false },
            )
        }
    }
}

@Composable
private fun ChatMessagesArea(
    uiState: ChatScreenUiState,
    onLoadSelectedModel: () -> Unit,
    onApproveToolCall: (String) -> Unit,
    onRejectToolCall: (String) -> Unit,
    onOpenFileInEditor: ((path: String, line: Int?) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val hasOutputBelow by remember { derivedStateOf { listState.canScrollForward } }

    Box(modifier = modifier) {
        if (uiState.messages.isEmpty()) {
            if (uiState.apiActive) {
                Text("Text chat only. Agent, tools, thinking and runtime settings are local only.",
                    modifier = Modifier.padding(16.dp).testTag("chat_messages_list"))
            } else ChatEmptyState(
                uiState = uiState,
                onLoadSelectedModel = onLoadSelectedModel,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("chat_messages_list"),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("chat_messages_list"),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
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
}

@Composable
private fun ChatEmptyState(
    uiState: ChatScreenUiState,
    onLoadSelectedModel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val model = uiState.selectedModel
        val isSelectedModelLoaded = model != null && uiState.loadedModelId == model.id
        val title = when {
            model == null -> "No model installed"
            isSelectedModelLoaded -> "${model.displayName} is ready"
            uiState.loadedModelId != null -> "Switch to ${formatShortModelName(model.displayName, maxLength = 24)}?"
            else -> "Ready to load ${formatShortModelName(model.displayName, maxLength = 28)}"
        }
        val subtitle = when {
            model == null -> "Import or download a .litertlm model in the Models tab to start chatting offline."
            isSelectedModelLoaded -> "Ask a coding question or switch on Agent mode to edit your workspace."
            uiState.loadedModelId != null -> "A different model is currently loaded. Reload to switch to the selected model."
            else -> "Load the selected model to start an offline coding chat, or open Runtime Config to tune settings."
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 420.dp),
        )
        if (model != null && !isSelectedModelLoaded) {
            Spacer(modifier = Modifier.height(14.dp))
            Button(
                onClick = onLoadSelectedModel,
                enabled = !uiState.isLoadingModel,
                modifier = Modifier.testTag("chat_empty_load_model_button"),
            ) {
                Text(
                    when {
                        uiState.isLoadingModel -> "Loading…"
                        uiState.loadedModelId != null -> "Reload Model"
                        else -> "Load Model"
                    },
                )
            }
        }
    }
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

private suspend fun scrollListToBottom(listState: LazyListState) {
    val lastIndex = listState.layoutInfo.totalItemsCount - 1
    if (lastIndex < 0) return

    listState.scrollToItem(lastIndex)
    // A tall single assistant turn can remain taller than the viewport after aligning its top
    // edge; advance by remaining bottom overflow without using Int.MAX_VALUE offsets.
    var iterations = 0
    while (listState.canScrollForward && iterations < 16) {
        val layoutInfo = listState.layoutInfo
        val currentLastIndex = layoutInfo.totalItemsCount - 1
        if (currentLastIndex < 0) break
        val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull() ?: break
        if (lastVisible.index < currentLastIndex) {
            listState.scrollToItem(currentLastIndex)
        } else {
            val remaining = (lastVisible.offset + lastVisible.size + layoutInfo.afterContentPadding) -
                layoutInfo.viewportEndOffset
            val delta = if (remaining > 0) remaining.toFloat() else layoutInfo.viewportSize.height.toFloat()
            if (delta <= 0f) break
            val consumed = listState.scrollBy(delta)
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
    onOpenFileInEditor: ((path: String, line: Int?) -> Unit)? = null,
) {
    val isUser = turn.role == ChatRole.USER
    val platformUiActions = LocalPlatformUiActions.current
    var copied by remember(turn.id) { mutableStateOf(false) }
    var copyCount by remember(turn.id) { mutableIntStateOf(0) }

    LaunchedEffect(copyCount) {
        if (copyCount > 0) {
            delay(2000L)
            copied = false
        }
    }

    if (isUser) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(
                    topStart = 16.dp,
                    topEnd = 16.dp,
                    bottomStart = 16.dp,
                    bottomEnd = 4.dp,
                ),
                modifier = Modifier.widthIn(max = 580.dp),
            ) {
                Text(
                    text = turn.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (turn.isThinking || turn.thinkingText.isNotBlank()) {
                ThinkingTraceCard(
                    turnId = turn.id,
                    thinkingText = turn.thinkingText,
                    isThinking = turn.isThinking,
                    thinkingDurationMs = turn.thinkingDurationMs,
                    hasAnswerStarted = turn.text.isNotEmpty(),
                )
            }

            if (turn.toolCalls.isNotEmpty()) {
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
                turn.isStreaming && turn.text.isEmpty() && !turn.isThinking && turn.toolCalls.isEmpty() -> {
                    TypingIndicator()
                }
                turn.text.isNotEmpty() -> {
                    MarkdownMessageContent(
                        markdown = turn.text,
                        textColor = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }

            if (turn.isStreaming || turn.wasCancelled || turn.text.isNotEmpty() || turn.telemetry != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    turn.telemetry?.let { t ->
                        Text(
                            text = String.format(
                                Locale.US,
                                "%s · TTFT %dms · %.1f t/s · %d MB",
                                t.activeBackend.name,
                                t.ttftMs,
                                t.decodeTokensPerSec,
                                t.peakMemoryMb,
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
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
                    Spacer(modifier = Modifier.weight(1f))
                    if (turn.text.isNotEmpty()) {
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
                                copied = true
                                copyCount += 1
                            },
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("chat_copy_message_${turn.id}"),
                        ) {
                            Icon(
                                imageVector = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                                contentDescription = if (copied) "Copied" else "Copy message",
                                tint = if (copied) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
