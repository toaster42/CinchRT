package com.cinchrt.app.ui.editor

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cinchrt.shared.editor.EditorFindState
import com.cinchrt.shared.editor.EditorTabState
import com.cinchrt.shared.editor.EditorWorkspaceState

private val EDITOR_FONT_SIZE = 13.sp
private val EDITOR_LINE_HEIGHT = 20.sp
private val TOOLBAR_BUTTON_PADDING = PaddingValues(horizontal = 10.dp, vertical = 4.dp)

/**
 * Pure-Compose Material 3 multi-tab code editor with syntax highlighting, synchronized
 * line-number gutter, Find & Replace bar, Go-to-Line, and unsaved-changes confirmation.
 */
@Composable
fun CodeEditorPane(
    editorState: EditorWorkspaceState,
    onSelectTab: (String) -> Unit,
    onRequestCloseTab: (String) -> Unit,
    onContentChange: (String) -> Unit,
    onCursorLineChange: (Int) -> Unit,
    onSave: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onToggleFind: () -> Unit,
    onFindQueryChange: (String) -> Unit,
    onFindMatchCaseChange: (Boolean) -> Unit,
    onReplacementChange: (String) -> Unit,
    onFindNext: () -> Unit,
    onFindPrevious: () -> Unit,
    onReplaceCurrent: () -> Unit,
    onReplaceAll: () -> Unit,
    onGoToLine: (Int) -> Unit,
    onReload: () -> Unit,
    onAskChat: () -> Unit,
    onNewFileClick: () -> Unit,
    onConfirmDiscardClose: () -> Unit,
    onCancelDiscardClose: () -> Unit,
    isCompactEmbedded: Boolean = false,
    cursorJumpOffset: Int? = null,
    cursorJumpTick: Int = 0,
    cursorJumpTabPath: String? = null,
    onConsumeCursorJump: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
    initialSelection: TextRange? = null,
    onSelectionChange: (EditorTabState, TextRange) -> Unit = { _, _ -> },
) {
    val activeTab = editorState.activeTab ?: editorState.tabs.firstOrNull()
    var showGoToLineDialog by rememberSaveable { mutableStateOf(false) }
    var lastConsumedJumpTick by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(activeTab?.relativePath) {
        if (activeTab == null) {
            showGoToLineDialog = false
        }
    }

    LaunchedEffect(cursorJumpTick) {
        if (cursorJumpTick <= 0 && lastConsumedJumpTick != 0) {
            lastConsumedJumpTick = 0
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("editor_pane"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (editorState.tabs.isEmpty() || activeTab == null) {
            EmptyEditorCard(onNewFileClick = onNewFileClick)
        } else {
            EditorTabStrip(
                tabs = editorState.tabs,
                activeTabPath = activeTab.relativePath,
                onSelectTab = onSelectTab,
                onRequestCloseTab = onRequestCloseTab,
                onNewFileClick = onNewFileClick,
            )

            EditorToolbar(
                activeTab = activeTab,
                onSave = onSave,
                onUndo = onUndo,
                onRedo = onRedo,
                onToggleFind = onToggleFind,
                onOpenGoToLine = { showGoToLineDialog = true },
                onReload = onReload,
                onAskChat = onAskChat,
            )

            if (activeTab.isSyntaxHighlightingDisabled) {
                LargeFilePlainTextBanner()
            }

            if (editorState.findState.isVisible) {
                EditorFindReplaceBar(
                    findState = editorState.findState,
                    onFindQueryChange = onFindQueryChange,
                    onFindMatchCaseChange = onFindMatchCaseChange,
                    onReplacementChange = onReplacementChange,
                    onFindPrevious = onFindPrevious,
                    onFindNext = onFindNext,
                    onReplaceCurrent = onReplaceCurrent,
                    onReplaceAll = onReplaceAll,
                )
            }

            val surfaceModifier = if (isCompactEmbedded) {
                Modifier
                    .fillMaxWidth()
                    .height(360.dp)
            } else {
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
            }

            val targetTabMatches =
                cursorJumpTabPath == null || cursorJumpTabPath == activeTab.relativePath
            val hasPendingJump = cursorJumpTick > 0 &&
                cursorJumpTick != lastConsumedJumpTick &&
                cursorJumpOffset != null &&
                targetTabMatches
            val effectiveJumpOffset = if (hasPendingJump) cursorJumpOffset else null
            val effectiveJumpTick = if (hasPendingJump) cursorJumpTick else 0

            EditorCodeSurface(
                activeTab = activeTab,
                onContentChange = onContentChange,
                onCursorLineChange = onCursorLineChange,
                initialSelection = initialSelection,
                onSelectionChange = onSelectionChange,
                cursorJumpOffset = effectiveJumpOffset,
                cursorJumpTick = effectiveJumpTick,
                onJumpConsumed = { consumedTick ->
                    lastConsumedJumpTick = consumedTick
                    onConsumeCursorJump(consumedTick)
                },
                modifier = surfaceModifier,
            )
        }
    }

    if (activeTab != null && showGoToLineDialog) {
        GoToLineDialog(
            maxLine = activeTab.lineCount,
            currentLine = activeTab.cursorLine,
            onConfirmLine = { targetLine ->
                showGoToLineDialog = false
                onGoToLine(targetLine)
            },
            onDismiss = { showGoToLineDialog = false },
        )
    }

    val pendingClosePath = editorState.pendingCloseTabPath
    if (pendingClosePath != null) {
        DiscardUnsavedChangesDialog(
            filePath = pendingClosePath,
            onDiscard = onConfirmDiscardClose,
            onCancel = onCancelDiscardClose,
        )
    }
}

@Composable
private fun EmptyEditorCard(
    onNewFileClick: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "No file open in the editor",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "Select a file from the workspace tree or create a new file to start editing.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onNewFileClick,
                modifier = Modifier.testTag("editor_new_file_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("New File")
            }
        }
    }
}

@Composable
private fun EditorTabStrip(
    tabs: List<EditorTabState>,
    activeTabPath: String,
    onSelectTab: (String) -> Unit,
    onRequestCloseTab: (String) -> Unit,
    onNewFileClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (tab in tabs) {
            val isActive = tab.relativePath == activeTabPath
            val containerColor = if (isActive) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
            val contentColor = if (isActive) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = containerColor,
                border = if (isActive) {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                } else {
                    null
                },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clickable { onSelectTab(tab.relativePath) }
                            .padding(vertical = 4.dp, horizontal = 4.dp)
                            .testTag("editor_tab_${tab.relativePath}"),
                    ) {
                        Text(
                            text = tab.displayName,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (tab.isDirty) {
                        Text(
                            text = "•",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("editor_dirty_dot_${tab.relativePath}"),
                        )
                    }

                    IconButton(
                        onClick = { onRequestCloseTab(tab.relativePath) },
                        modifier = Modifier
                            .size(28.dp)
                            .testTag("editor_tab_close_${tab.relativePath}"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Close ${tab.displayName}",
                            tint = contentColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        OutlinedButton(
            onClick = onNewFileClick,
            contentPadding = TOOLBAR_BUTTON_PADDING,
            modifier = Modifier
                .heightIn(min = 34.dp)
                .testTag("editor_new_file_button"),
        ) {
            Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text("New File", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditorToolbar(
    activeTab: EditorTabState,
    onSave: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onToggleFind: () -> Unit,
    onOpenGoToLine: () -> Unit,
    onReload: () -> Unit,
    onAskChat: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilledTonalButton(
                onClick = onSave,
                enabled = activeTab.isDirty && !activeTab.isSaving,
                contentPadding = TOOLBAR_BUTTON_PADDING,
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .testTag("editor_save_button"),
            ) {
                Text(
                    text = if (activeTab.isSaving) "Saving..." else "Save",
                    style = MaterialTheme.typography.labelMedium,
                )
            }

            OutlinedButton(
                onClick = onUndo,
                enabled = activeTab.canUndo,
                contentPadding = TOOLBAR_BUTTON_PADDING,
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .testTag("editor_undo_button"),
            ) {
                Text("Undo", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                onClick = onRedo,
                enabled = activeTab.canRedo,
                contentPadding = TOOLBAR_BUTTON_PADDING,
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .testTag("editor_redo_button"),
            ) {
                Text("Redo", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                onClick = onToggleFind,
                contentPadding = TOOLBAR_BUTTON_PADDING,
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .testTag("editor_find_toggle"),
            ) {
                Text("Find", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                onClick = onOpenGoToLine,
                contentPadding = TOOLBAR_BUTTON_PADDING,
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .testTag("editor_goto_line_button"),
            ) {
                Text("Go to Line", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                onClick = onReload,
                contentPadding = TOOLBAR_BUTTON_PADDING,
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .testTag("editor_reload_button"),
            ) {
                Text("Reload", style = MaterialTheme.typography.labelMedium)
            }

            FilledTonalButton(
                onClick = onAskChat,
                contentPadding = TOOLBAR_BUTTON_PADDING,
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .testTag("editor_ask_chat_button"),
            ) {
                Text("Ask Chat", style = MaterialTheme.typography.labelMedium)
            }
        }

        Text(
            text = "${activeTab.relativePath} · Ln ${activeTab.cursorLine}/${activeTab.lineCount} · ${activeTab.language.displayName}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LargeFilePlainTextBanner() {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("editor_large_file_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "File exceeds 128 KB; syntax highlighting is disabled for responsiveness.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditorFindReplaceBar(
    findState: EditorFindState,
    onFindQueryChange: (String) -> Unit,
    onFindMatchCaseChange: (Boolean) -> Unit,
    onReplacementChange: (String) -> Unit,
    onFindPrevious: () -> Unit,
    onFindNext: () -> Unit,
    onReplaceCurrent: () -> Unit,
    onReplaceAll: () -> Unit,
) {
    val hasMatches = findState.matchRanges.isNotEmpty()
    val matchSummary = if (!hasMatches) {
        "0 / 0"
    } else {
        val current = if (findState.activeMatchIndex >= 0) findState.activeMatchIndex + 1 else 1
        "$current / ${findState.matchRanges.size}"
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("editor_find_bar"),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = findState.query,
                    onValueChange = onFindQueryChange,
                    singleLine = true,
                    label = { Text("Find") },
                    modifier = Modifier
                        .widthIn(min = 150.dp, max = 260.dp)
                        .testTag("editor_find_input"),
                )

                Text(
                    text = matchSummary,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FilterChip(
                    selected = findState.matchCase,
                    onClick = { onFindMatchCaseChange(!findState.matchCase) },
                    label = { Text("Match Case") },
                    modifier = Modifier.testTag("editor_find_match_case"),
                )

                OutlinedButton(
                    onClick = onFindPrevious,
                    enabled = hasMatches,
                    contentPadding = TOOLBAR_BUTTON_PADDING,
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .testTag("editor_find_prev"),
                ) {
                    Text("Prev", style = MaterialTheme.typography.labelMedium)
                }

                OutlinedButton(
                    onClick = onFindNext,
                    enabled = hasMatches,
                    contentPadding = TOOLBAR_BUTTON_PADDING,
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .testTag("editor_find_next"),
                ) {
                    Text("Next", style = MaterialTheme.typography.labelMedium)
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = findState.replacement,
                    onValueChange = onReplacementChange,
                    singleLine = true,
                    label = { Text("Replace") },
                    modifier = Modifier
                        .widthIn(min = 150.dp, max = 260.dp)
                        .testTag("editor_replace_input"),
                )

                OutlinedButton(
                    onClick = onReplaceCurrent,
                    enabled = findState.query.isNotEmpty() && hasMatches,
                    contentPadding = TOOLBAR_BUTTON_PADDING,
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .testTag("editor_replace_current"),
                ) {
                    Text("Replace", style = MaterialTheme.typography.labelMedium)
                }

                OutlinedButton(
                    onClick = onReplaceAll,
                    enabled = findState.query.isNotEmpty() && hasMatches,
                    contentPadding = TOOLBAR_BUTTON_PADDING,
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .testTag("editor_replace_all"),
                ) {
                    Text("Replace All", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun EditorCodeSurface(
    activeTab: EditorTabState,
    onContentChange: (String) -> Unit,
    onCursorLineChange: (Int) -> Unit,
    cursorJumpOffset: Int?,
    cursorJumpTick: Int,
    initialSelection: TextRange?,
    onSelectionChange: (EditorTabState, TextRange) -> Unit,
    onJumpConsumed: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDarkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val verticalScrollState = rememberScrollState()
    val horizontalScrollState = rememberScrollState()
    val density = LocalDensity.current

    var textFieldValue by remember(activeTab.relativePath) {
        val length = activeTab.content.length
        val selection = when {
            cursorJumpTick > 0 && cursorJumpOffset != null -> TextRange(cursorJumpOffset.coerceIn(0, length))
            initialSelection != null -> TextRange(
                initialSelection.start.coerceIn(0, length),
                initialSelection.end.coerceIn(0, length),
            )
            else -> TextRange(computeLineStartOffset(activeTab.content, activeTab.cursorLine))
        }
        mutableStateOf(TextFieldValue(text = activeTab.content, selection = selection))
    }

    val effectiveValue = if (textFieldValue.text == activeTab.content) {
        textFieldValue
    } else if (!activeTab.isDirty && !activeTab.canUndo && !activeTab.canRedo) {
        // Reload replaced the buffer and cleared its history. The old selection
        // may still be in bounds but point at unrelated text.
        TextFieldValue(
            text = activeTab.content,
            selection = TextRange(computeLineStartOffset(activeTab.content, activeTab.cursorLine)),
        )
    } else {
        val clampedStart = textFieldValue.selection.start.coerceIn(0, activeTab.content.length)
        val clampedEnd = textFieldValue.selection.end.coerceIn(0, activeTab.content.length)
        TextFieldValue(
            text = activeTab.content,
            selection = TextRange(clampedStart, clampedEnd),
        )
    }

    SideEffect {
        if (textFieldValue.text != activeTab.content) {
            textFieldValue = effectiveValue
        }
        onSelectionChange(activeTab, effectiveValue.selection)
    }

    LaunchedEffect(activeTab.relativePath, cursorJumpTick) {
        if (cursorJumpTick > 0 && cursorJumpOffset != null) {
            val clampedOffset = cursorJumpOffset.coerceIn(0, activeTab.content.length)
            textFieldValue = TextFieldValue(
                text = activeTab.content,
                selection = TextRange(clampedOffset),
            )
            val targetLine = computeCursorLine(activeTab.content, clampedOffset)
            if (targetLine != activeTab.cursorLine) {
                onCursorLineChange(targetLine)
            }
            if (targetLine > 1 && verticalScrollState.maxValue == 0) {
                withFrameNanos {}
            }
            val lineHeightPx = with(density) { EDITOR_LINE_HEIGHT.toPx() }
            val targetScrollY = ((targetLine - 1) * lineHeightPx).toInt()
                .coerceIn(0, verticalScrollState.maxValue)
            verticalScrollState.scrollTo(targetScrollY)
            onJumpConsumed(cursorJumpTick)
        }
    }

    val lineNumbersText = remember(activeTab.lineCount) {
        (1..activeTab.lineCount).joinToString("\n")
    }
    val gutterDigits = activeTab.lineCount.toString().length.coerceAtLeast(2)
    val gutterWidth = (gutterDigits * 9 + 20).dp

    val visualTransformation = remember(
        activeTab.language,
        isDarkTheme,
        activeTab.isSyntaxHighlightingDisabled,
    ) {
        SyntaxHighlightTransformation(
            language = activeTab.language,
            isDarkTheme = isDarkTheme,
            enabled = !activeTab.isSyntaxHighlightingDisabled,
        )
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)),
        modifier = modifier,
    ) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .width(gutterWidth)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .verticalScroll(verticalScrollState)
                    .padding(horizontal = 6.dp, vertical = 8.dp)
                    .testTag("editor_line_gutter"),
            ) {
                Text(
                    text = lineNumbersText,
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = EDITOR_FONT_SIZE,
                        lineHeight = EDITOR_LINE_HEIGHT,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            HorizontalDivider(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(1.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                val viewportWidth = maxWidth
                val viewportHeight = maxHeight
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(verticalScrollState)
                        .horizontalScroll(horizontalScrollState),
                ) {
                    BasicTextField(
                        value = effectiveValue,
                        onValueChange = { updated ->
                            val previousLine = computeCursorLine(
                                effectiveValue.text,
                                effectiveValue.selection.start,
                            )
                            val textChanged = updated.text != effectiveValue.text
                            textFieldValue = updated
                            if (textChanged) {
                                onContentChange(updated.text)
                            }
                            val updatedLine = computeCursorLine(updated.text, updated.selection.start)
                            if (textChanged || updatedLine != previousLine || updatedLine != activeTab.cursorLine) {
                                onCursorLineChange(updatedLine)
                            }
                        },
                        textStyle = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = EDITOR_FONT_SIZE,
                            lineHeight = EDITOR_LINE_HEIGHT,
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        visualTransformation = visualTransformation,
                        modifier = Modifier
                            .widthIn(min = viewportWidth)
                            .heightIn(min = viewportHeight)
                            .testTag("editor_text_field"),
                        decorationBox = { innerTextField ->
                            Box(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                innerTextField()
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun computeCursorLine(text: String, cursorOffset: Int): Int {
    val clamped = cursorOffset.coerceIn(0, text.length)
    var line = 1
    for (i in 0 until clamped) {
        if (text[i] == '\n') {
            line++
        }
    }
    return line
}

private fun computeLineStartOffset(text: String, targetLine: Int): Int {
    if (text.isEmpty()) return 0
    val lineCount = text.count { it == '\n' } + 1
    val clampedLine = targetLine.coerceIn(1, lineCount)
    if (clampedLine == 1) return 0
    var currentLine = 1
    for (i in text.indices) {
        if (text[i] == '\n') {
            currentLine++
            if (currentLine == clampedLine) {
                return (i + 1).coerceAtMost(text.length)
            }
        }
    }
    return text.length
}
