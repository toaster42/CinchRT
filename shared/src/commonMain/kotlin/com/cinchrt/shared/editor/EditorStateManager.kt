package com.cinchrt.shared.editor

import com.cinchrt.shared.workspace.WorkspaceDefaults
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure-Kotlin multi-tab editor state manager supporting bounded per-tab Undo/Redo,
 * linear-time Find & Replace, Go-to-Line offset calculation, dirty-close protection,
 * binary/size validation, and workspace-confined new-file path validation.
 */
class EditorStateManager {

    private class TabHistory(
        val undoStack: ArrayDeque<String> = ArrayDeque(),
        val redoStack: ArrayDeque<String> = ArrayDeque()
    )

    private val _state = MutableStateFlow(EditorWorkspaceState())
    val state: StateFlow<EditorWorkspaceState> = _state.asStateFlow()

    private val tabHistories = LinkedHashMap<String, TabHistory>()

    /**
     * Validates [relativePath] and [rawBytes], then opens a new tab or activates an existing tab
     * without discarding unsaved user edits.
     */
    fun openFile(
        relativePath: String,
        rawBytes: ByteArray,
        targetLine: Int? = null
    ): Result<EditorWorkspaceState> {
        val normalizedPath = WorkspacePathConfiner
            .normalizeRelativePath(relativePath, allowRoot = false)
            .getOrElse { return Result.failure(it) }

        val text = decodeValidEditorText(rawBytes)
            .getOrElse { return Result.failure(it) }

        val current = _state.value
        val existingIndex = current.tabs.indexOfFirst { it.relativePath == normalizedPath }
        if (existingIndex >= 0) {
            val existingTab = current.tabs[existingIndex]
            val updatedTab = if (targetLine != null) {
                val clampedLine = targetLine.coerceIn(1, existingTab.lineCount)
                if (clampedLine != existingTab.cursorLine) {
                    existingTab.copy(cursorLine = clampedLine)
                } else {
                    existingTab
                }
            } else {
                existingTab
            }

            val updatedTabs = if (updatedTab !== existingTab) {
                current.tabs.replaceAt(existingIndex, updatedTab)
            } else {
                current.tabs
            }

            val switchedTab = current.activeTabPath != normalizedPath
            val nextFind = if (current.findState.isVisible) {
                recomputeFindState(
                    findState = current.findState,
                    content = updatedTab.content,
                    resetIndex = switchedTab
                )
            } else {
                current.findState
            }

            val nextState = current.copy(
                tabs = updatedTabs,
                activeTabPath = normalizedPath,
                findState = nextFind
            )
            _state.value = nextState
            return Result.success(nextState)
        }

        val lineCount = computeLineCount(text)
        val initialCursorLine = targetLine?.coerceIn(1, lineCount) ?: 1
        val newTab = EditorTabState(
            relativePath = normalizedPath,
            displayName = normalizedPath.substringAfterLast('/'),
            language = CodeLanguage.fromFilePath(normalizedPath),
            originalContent = text,
            content = text,
            isSyntaxHighlightingDisabled = !CodeSyntaxHighlighter.isHighlightingEnabledForSize(rawBytes.size),
            cursorLine = initialCursorLine,
            canUndo = false,
            canRedo = false,
            isSaving = false,
            lastSavedEpochMs = null
        )

        tabHistories[normalizedPath] = TabHistory()
        val updatedTabs = current.tabs + newTab
        val nextFind = if (current.findState.isVisible) {
            recomputeFindState(
                findState = current.findState,
                content = newTab.content,
                resetIndex = true
            )
        } else {
            current.findState
        }

        val nextState = current.copy(
            tabs = updatedTabs,
            activeTabPath = normalizedPath,
            findState = nextFind
        )
        _state.value = nextState
        return Result.success(nextState)
    }

    /**
     * Activates an already-open tab identified by [relativePath] and refreshes visible find matches.
     */
    fun selectTab(relativePath: String): EditorWorkspaceState {
        val current = _state.value
        val targetPath = normalizeForLookup(relativePath)
        val targetTab = current.tabs.firstOrNull { it.relativePath == targetPath } ?: return current
        if (current.activeTabPath == targetPath) return current

        val nextFind = if (current.findState.isVisible) {
            recomputeFindState(
                findState = current.findState,
                content = targetTab.content,
                resetIndex = true
            )
        } else {
            current.findState
        }

        val nextState = current.copy(
            activeTabPath = targetPath,
            findState = nextFind
        )
        _state.value = nextState
        return nextState
    }

    /**
     * Replaces the active tab's content, recording a bounded undo snapshot and clearing redo history.
     */
    fun updateActiveContent(newContent: String): EditorWorkspaceState {
        return applyActiveContentEdit(newContent)
    }

    /**
     * Updates the active tab's 1-based cursor line, clamped to `1..lineCount`.
     */
    fun updateCursorLine(line: Int): EditorWorkspaceState {
        val current = _state.value
        val activeIndex = current.activeTabIndex()
        if (activeIndex < 0) return current

        val activeTab = current.tabs[activeIndex]
        val clamped = line.coerceIn(1, activeTab.lineCount)
        if (clamped == activeTab.cursorLine) return current

        val nextState = current.copy(
            tabs = current.tabs.replaceAt(activeIndex, activeTab.copy(cursorLine = clamped))
        )
        _state.value = nextState
        return nextState
    }

    /**
     * Restores the previous content snapshot for the active tab, pushing current content to redo.
     */
    fun undo(): EditorWorkspaceState {
        val current = _state.value
        val activeIndex = current.activeTabIndex()
        if (activeIndex < 0) return current

        val activeTab = current.tabs[activeIndex]
        val history = tabHistories[activeTab.relativePath] ?: return current
        if (history.undoStack.isEmpty()) return current

        val previousContent = history.undoStack.removeLast()
        pushWithCap(history.redoStack, activeTab.content)

        return applyHistorySnapshot(
            current = current,
            activeIndex = activeIndex,
            activeTab = activeTab,
            targetContent = previousContent,
            history = history
        )
    }

    /**
     * Re-applies the next content snapshot for the active tab, pushing current content to undo.
     */
    fun redo(): EditorWorkspaceState {
        val current = _state.value
        val activeIndex = current.activeTabIndex()
        if (activeIndex < 0) return current

        val activeTab = current.tabs[activeIndex]
        val history = tabHistories[activeTab.relativePath] ?: return current
        if (history.redoStack.isEmpty()) return current

        val nextContent = history.redoStack.removeLast()
        pushWithCap(history.undoStack, activeTab.content)

        return applyHistorySnapshot(
            current = current,
            activeIndex = activeIndex,
            activeTab = activeTab,
            targetContent = nextContent,
            history = history
        )
    }

    /**
     * Updates the saving indicator on the tab matching [relativePath].
     */
    fun markSaving(relativePath: String, isSaving: Boolean): EditorWorkspaceState {
        val current = _state.value
        val targetPath = normalizeForLookup(relativePath)
        val index = current.tabs.indexOfFirst { it.relativePath == targetPath }
        if (index < 0) return current

        val tab = current.tabs[index]
        if (tab.isSaving == isSaving) return current

        val nextState = current.copy(
            tabs = current.tabs.replaceAt(index, tab.copy(isSaving = isSaving))
        )
        _state.value = nextState
        return nextState
    }

    /**
     * Records a successful save of [savedContent] at [savedAtEpochMs] while preserving any
     * concurrent edits in `content`.
     */
    fun markSaved(
        relativePath: String,
        savedContent: String,
        savedAtEpochMs: Long
    ): EditorWorkspaceState {
        val current = _state.value
        val targetPath = normalizeForLookup(relativePath)
        val index = current.tabs.indexOfFirst { it.relativePath == targetPath }
        if (index < 0) return current

        val tab = current.tabs[index]
        val updatedTab = tab.copy(
            originalContent = savedContent,
            isSaving = false,
            lastSavedEpochMs = savedAtEpochMs
        )
        val nextState = current.copy(
            tabs = current.tabs.replaceAt(index, updatedTab)
        )
        _state.value = nextState
        return nextState
    }

    /**
     * Reloads an open tab from disk bytes after validating size and UTF-8 text constraints,
     * resetting dirty state and undo/redo history.
     */
    fun reloadTab(relativePath: String, rawBytes: ByteArray): Result<EditorWorkspaceState> {
        val normalizedPath = WorkspacePathConfiner
            .normalizeRelativePath(relativePath, allowRoot = false)
            .getOrElse { return Result.failure(it) }

        val text = decodeValidEditorText(rawBytes)
            .getOrElse { return Result.failure(it) }

        val current = _state.value
        val index = current.tabs.indexOfFirst { it.relativePath == normalizedPath }
        if (index < 0) {
            return Result.failure(IllegalArgumentException("Tab is not open: $normalizedPath"))
        }

        val existingTab = current.tabs[index]
        tabHistories[normalizedPath]?.let {
            it.undoStack.clear()
            it.redoStack.clear()
        } ?: run {
            tabHistories[normalizedPath] = TabHistory()
        }

        val updatedTab = existingTab.copy(
            originalContent = text,
            content = text,
            isSyntaxHighlightingDisabled = !CodeSyntaxHighlighter.isHighlightingEnabledForSize(rawBytes.size),
            cursorLine = existingTab.cursorLine.coerceIn(1, computeLineCount(text)),
            canUndo = false,
            canRedo = false,
            isSaving = false
        )

        val updatedTabs = current.tabs.replaceAt(index, updatedTab)
        val nextFind = if (current.findState.isVisible && current.activeTabPath == normalizedPath) {
            recomputeFindState(
                findState = current.findState,
                content = updatedTab.content,
                resetIndex = true
            )
        } else {
            current.findState
        }
        val nextPendingClose = if (current.pendingCloseTabPath == normalizedPath) {
            null
        } else {
            current.pendingCloseTabPath
        }

        val nextState = current.copy(
            tabs = updatedTabs,
            findState = nextFind,
            pendingCloseTabPath = nextPendingClose
        )
        _state.value = nextState
        return Result.success(nextState)
    }

    /**
     * Closes [relativePath] immediately when clean, or sets `pendingCloseTabPath` when dirty.
     */
    fun requestCloseTab(relativePath: String): EditorWorkspaceState {
        val current = _state.value
        val targetPath = normalizeForLookup(relativePath)
        val tab = current.tabs.firstOrNull { it.relativePath == targetPath } ?: return current

        if (!tab.isDirty) {
            return closeTabInternal(tab.relativePath)
        }

        if (current.pendingCloseTabPath == tab.relativePath) return current
        val nextState = current.copy(pendingCloseTabPath = tab.relativePath)
        _state.value = nextState
        return nextState
    }

    /**
     * Discards unsaved edits on `pendingCloseTabPath` and closes that tab.
     */
    fun confirmDiscardCloseTab(): EditorWorkspaceState {
        val pendingPath = _state.value.pendingCloseTabPath ?: return _state.value
        return closeTabInternal(pendingPath)
    }

    /**
     * Cancels a pending dirty-tab close confirmation.
     */
    fun cancelCloseTab(): EditorWorkspaceState {
        val current = _state.value
        if (current.pendingCloseTabPath == null) return current
        val nextState = current.copy(pendingCloseTabPath = null)
        _state.value = nextState
        return nextState
    }

    /**
     * Clears all open tabs, undo/redo stacks, find state, and pending close state.
     */
    fun clearAll(): EditorWorkspaceState {
        tabHistories.clear()
        val resetState = EditorWorkspaceState()
        _state.value = resetState
        return resetState
    }

    /**
     * Toggles or sets visibility of the Find & Replace bar, refreshing matches when shown.
     */
    fun toggleFind(visible: Boolean? = null): EditorWorkspaceState {
        val current = _state.value
        val nextVisible = visible ?: !current.findState.isVisible
        val nextFind = if (nextVisible) {
            recomputeFindState(
                findState = current.findState.copy(isVisible = true),
                content = current.activeTab?.content,
                resetIndex = !current.findState.isVisible
            )
        } else {
            current.findState.copy(
                isVisible = false,
                matchRanges = emptyList(),
                activeMatchIndex = -1
            )
        }
        if (nextFind == current.findState) return current
        val nextState = current.copy(findState = nextFind)
        _state.value = nextState
        return nextState
    }

    /**
     * Updates the Find query and case-sensitivity flag, recomputing non-overlapping linear matches.
     */
    fun updateFindQuery(
        query: String,
        matchCase: Boolean = _state.value.findState.matchCase
    ): EditorWorkspaceState {
        val current = _state.value
        val updatedFind = recomputeFindState(
            findState = current.findState.copy(
                query = query,
                matchCase = matchCase
            ),
            content = current.activeTab?.content,
            resetIndex = true
        )
        val nextState = current.copy(findState = updatedFind)
        _state.value = nextState
        return nextState
    }

    /**
     * Updates the replacement string used by [replaceCurrent] and [replaceAll].
     */
    fun updateReplacement(replacement: String): EditorWorkspaceState {
        val current = _state.value
        if (current.findState.replacement == replacement) return current
        val nextState = current.copy(
            findState = current.findState.copy(replacement = replacement)
        )
        _state.value = nextState
        return nextState
    }

    /**
     * Advances to the next match (wrapping around to `0`) and updates `cursorLine`.
     */
    fun findNext(): EditorWorkspaceState {
        val current = _state.value
        val find = current.findState
        val matches = find.matchRanges
        if (matches.isEmpty()) return current

        val nextIndex = if (find.activeMatchIndex !in matches.indices) {
            0
        } else {
            (find.activeMatchIndex + 1) % matches.size
        }
        return moveToMatch(current, nextIndex)
    }

    /**
     * Moves to the previous match (wrapping around to `lastIndex`) and updates `cursorLine`.
     */
    fun findPrevious(): EditorWorkspaceState {
        val current = _state.value
        val find = current.findState
        val matches = find.matchRanges
        if (matches.isEmpty()) return current

        val prevIndex = if (find.activeMatchIndex <= 0 || find.activeMatchIndex !in matches.indices) {
            matches.lastIndex
        } else {
            find.activeMatchIndex - 1
        }
        return moveToMatch(current, prevIndex)
    }

    /**
     * Replaces the currently active match in the active tab, pushes an undo snapshot if content
     * changed, and advances to the next match.
     */
    fun replaceCurrent(): EditorWorkspaceState {
        val current = _state.value
        val activeTab = current.activeTab ?: return current
        val find = current.findState
        val matches = find.matchRanges
        if (find.query.isEmpty() || matches.isEmpty()) return current

        val idx = if (find.activeMatchIndex in matches.indices) find.activeMatchIndex else 0
        val targetRange = matches[idx]
        val content = activeTab.content
        if (targetRange.first < 0 || targetRange.last >= content.length) return current

        val newContent = buildString(
            content.length - (targetRange.last - targetRange.first + 1) + find.replacement.length
        ) {
            append(content, 0, targetRange.first)
            append(find.replacement)
            append(content, targetRange.last + 1, content.length)
        }

        if (newContent == content) {
            val nextIdx = (idx + 1) % matches.size
            return moveToMatch(current, nextIdx)
        }

        val searchResumeOffset = targetRange.first + find.replacement.length
        return applyActiveContentEdit(
            newContent = newContent,
            forceRecomputeFind = true,
            preferredMatchOffset = searchResumeOffset
        )
    }

    /**
     * Replaces all non-overlapping matches in a single pass, pushing at most one undo snapshot.
     */
    fun replaceAll(): EditorWorkspaceState {
        val current = _state.value
        val activeTab = current.activeTab ?: return current
        val find = current.findState
        val matches = find.matchRanges
        if (find.query.isEmpty() || matches.isEmpty()) return current

        val content = activeTab.content
        val newContent = buildString(content.length) {
            var cursor = 0
            for (range in matches) {
                if (range.first < cursor || range.last >= content.length) continue
                append(content, cursor, range.first)
                append(find.replacement)
                cursor = range.last + 1
            }
            append(content, cursor, content.length)
        }

        if (newContent == content) return current

        return applyActiveContentEdit(
            newContent = newContent,
            forceRecomputeFind = true,
            resetFindIndex = true
        )
    }

    /**
     * Clamps [line] into `1..activeTab.lineCount`, updates `cursorLine`, and returns the 0-based
     * character offset of the start of that line (`0` when no tab is open or `line <= 1`).
     */
    fun goToLine(line: Int): Int {
        val current = _state.value
        val activeIndex = current.activeTabIndex()
        if (activeIndex < 0) return 0

        val activeTab = current.tabs[activeIndex]
        val clampedLine = line.coerceIn(1, activeTab.lineCount)
        if (clampedLine != activeTab.cursorLine) {
            _state.value = current.copy(
                tabs = current.tabs.replaceAt(activeIndex, activeTab.copy(cursorLine = clampedLine))
            )
        }

        return lineStartOffset(activeTab.content, clampedLine)
    }

    /**
     * Validates and normalizes a workspace-relative path for creating a new file, rejecting NUL/control
     * characters, blank input, trailing directory separators, reserved `.`/`..` segments, and traversal.
     */
    fun validateNewFilePath(rawRelativePath: String): Result<String> {
        if (hasControlChars(rawRelativePath)) {
            return Result.failure(
                IllegalArgumentException("Path contains NUL byte or ASCII control characters")
            )
        }

        val trimmed = rawRelativePath.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("File path must not be blank"))
        }
        if (trimmed.endsWith('/') || trimmed.endsWith('\\')) {
            return Result.failure(
                IllegalArgumentException("New file path must not end with a directory separator")
            )
        }

        val lastSegment = trimmed.substringAfterLast('/').substringAfterLast('\\')
        if (lastSegment == "." || lastSegment == "..") {
            return Result.failure(
                IllegalArgumentException("New file name must not be a reserved directory segment")
            )
        }

        return WorkspacePathConfiner.normalizeRelativePath(trimmed, allowRoot = false)
    }

    /**
     * Formats a concise Chat composer prompt referencing [tab]'s path and current cursor line.
     */
    fun buildAskChatPrompt(tab: EditorTabState): String =
        "Regarding `${tab.relativePath}` (around line ${tab.cursorLine}): "

    private fun applyActiveContentEdit(
        newContent: String,
        forceRecomputeFind: Boolean = false,
        preferredMatchOffset: Int? = null,
        resetFindIndex: Boolean = false
    ): EditorWorkspaceState {
        val current = _state.value
        val activeIndex = current.activeTabIndex()
        if (activeIndex < 0) return current

        val activeTab = current.tabs[activeIndex]
        if (newContent == activeTab.content) return current

        val history = tabHistories.getOrPut(activeTab.relativePath) { TabHistory() }
        pushWithCap(history.undoStack, activeTab.content)
        history.redoStack.clear()

        val shouldRecomputeFind = forceRecomputeFind || current.findState.isVisible
        val nextFind = if (shouldRecomputeFind) {
            recomputeFindState(
                findState = current.findState,
                content = newContent,
                resetIndex = resetFindIndex,
                preferredMatchOffset = preferredMatchOffset
            )
        } else {
            current.findState
        }

        val newLineCount = computeLineCount(newContent)
        val matchCursorLine = if (
            preferredMatchOffset != null &&
            nextFind.activeMatchIndex in nextFind.matchRanges.indices
        ) {
            lineNumberAtOffset(newContent, nextFind.matchRanges[nextFind.activeMatchIndex].first)
        } else {
            activeTab.cursorLine.coerceIn(1, newLineCount)
        }

        val contentByteLength = newContent.encodeToByteArray().size
        val updatedTab = activeTab.copy(
            content = newContent,
            isSyntaxHighlightingDisabled = !CodeSyntaxHighlighter.isHighlightingEnabledForSize(contentByteLength),
            cursorLine = matchCursorLine,
            canUndo = history.undoStack.isNotEmpty(),
            canRedo = false
        )

        val nextState = current.copy(
            tabs = current.tabs.replaceAt(activeIndex, updatedTab),
            findState = nextFind
        )
        _state.value = nextState
        return nextState
    }

    private fun applyHistorySnapshot(
        current: EditorWorkspaceState,
        activeIndex: Int,
        activeTab: EditorTabState,
        targetContent: String,
        history: TabHistory
    ): EditorWorkspaceState {
        val newLineCount = computeLineCount(targetContent)
        val contentByteLength = targetContent.encodeToByteArray().size
        val updatedTab = activeTab.copy(
            content = targetContent,
            isSyntaxHighlightingDisabled = !CodeSyntaxHighlighter.isHighlightingEnabledForSize(contentByteLength),
            cursorLine = activeTab.cursorLine.coerceIn(1, newLineCount),
            canUndo = history.undoStack.isNotEmpty(),
            canRedo = history.redoStack.isNotEmpty()
        )

        val nextFind = if (current.findState.isVisible) {
            recomputeFindState(
                findState = current.findState,
                content = targetContent,
                resetIndex = false
            )
        } else {
            current.findState
        }

        val nextState = current.copy(
            tabs = current.tabs.replaceAt(activeIndex, updatedTab),
            findState = nextFind
        )
        _state.value = nextState
        return nextState
    }

    private fun closeTabInternal(normalizedPath: String): EditorWorkspaceState {
        val current = _state.value
        val index = current.tabs.indexOfFirst { it.relativePath == normalizedPath }
        if (index < 0) {
            if (current.pendingCloseTabPath == normalizedPath) {
                val cleared = current.copy(pendingCloseTabPath = null)
                _state.value = cleared
                return cleared
            }
            return current
        }

        tabHistories.remove(normalizedPath)
        val remainingTabs = current.tabs.filterIndexed { i, _ -> i != index }
        val activeChanged = current.activeTabPath == normalizedPath
        val nextActivePath = when {
            remainingTabs.isEmpty() -> null
            !activeChanged -> current.activeTabPath
            else -> remainingTabs[minOf(index, remainingTabs.lastIndex)].relativePath
        }
        val nextActiveContent = remainingTabs.firstOrNull { it.relativePath == nextActivePath }?.content
        val nextFind = if (current.findState.isVisible) {
            recomputeFindState(
                findState = current.findState,
                content = nextActiveContent,
                resetIndex = activeChanged
            )
        } else {
            current.findState
        }
        val nextPendingClose = if (current.pendingCloseTabPath == normalizedPath) {
            null
        } else {
            current.pendingCloseTabPath
        }

        val nextState = current.copy(
            tabs = remainingTabs,
            activeTabPath = nextActivePath,
            findState = nextFind,
            pendingCloseTabPath = nextPendingClose
        )
        _state.value = nextState
        return nextState
    }

    private fun moveToMatch(current: EditorWorkspaceState, matchIndex: Int): EditorWorkspaceState {
        val activeIndex = current.activeTabIndex()
        val match = current.findState.matchRanges.getOrNull(matchIndex)
        val updatedTabs = if (activeIndex >= 0 && match != null) {
            val tab = current.tabs[activeIndex]
            val targetLine = lineNumberAtOffset(tab.content, match.first)
            if (targetLine != tab.cursorLine) {
                current.tabs.replaceAt(activeIndex, tab.copy(cursorLine = targetLine))
            } else {
                current.tabs
            }
        } else {
            current.tabs
        }

        val nextState = current.copy(
            tabs = updatedTabs,
            findState = current.findState.copy(activeMatchIndex = matchIndex)
        )
        _state.value = nextState
        return nextState
    }

    private fun recomputeFindState(
        findState: EditorFindState,
        content: String?,
        resetIndex: Boolean,
        preferredMatchOffset: Int? = null
    ): EditorFindState {
        if (findState.query.isEmpty() || content.isNullOrEmpty()) {
            return findState.copy(matchRanges = emptyList(), activeMatchIndex = -1)
        }

        val matches = findMatchRanges(content, findState.query, findState.matchCase)
        if (matches.isEmpty()) {
            return findState.copy(matchRanges = emptyList(), activeMatchIndex = -1)
        }

        val nextIndex = when {
            preferredMatchOffset != null -> {
                val afterIdx = matches.indexOfFirst { it.first >= preferredMatchOffset }
                if (afterIdx >= 0) afterIdx else 0
            }
            resetIndex || findState.activeMatchIndex < 0 -> 0
            else -> findState.activeMatchIndex.coerceIn(0, matches.lastIndex)
        }
        return findState.copy(matchRanges = matches, activeMatchIndex = nextIndex)
    }

    private fun findMatchRanges(
        content: String,
        query: String,
        matchCase: Boolean
    ): List<IntRange> {
        if (query.isEmpty() || content.isEmpty() || query.length > content.length) {
            return emptyList()
        }
        val ranges = ArrayList<IntRange>()
        val ignoreCase = !matchCase
        var searchFrom = 0
        while (searchFrom <= content.length - query.length) {
            val found = content.indexOf(query, startIndex = searchFrom, ignoreCase = ignoreCase)
            if (found < 0) break
            ranges.add(found until (found + query.length))
            searchFrom = found + query.length
        }
        return ranges
    }

    private fun decodeValidEditorText(rawBytes: ByteArray): Result<String> {
        if (rawBytes.size > MAX_EDITOR_BYTES) {
            return Result.failure(
                IllegalArgumentException(
                    "File exceeds maximum editor size of $MAX_EDITOR_BYTES bytes (${rawBytes.size} bytes)"
                )
            )
        }
        if (rawBytes.any { it == 0.toByte() }) {
            return Result.failure(
                IllegalArgumentException("Binary files (containing NUL bytes) cannot be opened in the editor")
            )
        }
        return try {
            Result.success(rawBytes.decodeToString(throwOnInvalidSequence = true))
        } catch (e: Exception) {
            Result.failure(
                IllegalArgumentException("File is not valid UTF-8 text and cannot be opened in the editor", e)
            )
        }
    }

    private fun normalizeForLookup(relativePath: String): String =
        WorkspacePathConfiner.normalizeRelativePath(relativePath, allowRoot = false)
            .getOrNull() ?: relativePath

    private fun pushWithCap(stack: ArrayDeque<String>, snapshot: String) {
        if (stack.size >= MAX_HISTORY) {
            stack.removeFirst()
        }
        stack.addLast(snapshot)
    }

    private fun computeLineCount(text: String): Int =
        if (text.isEmpty()) 1 else text.count { it == '\n' } + 1

    private fun lineStartOffset(content: String, targetLine: Int): Int {
        if (targetLine <= 1 || content.isEmpty()) return 0
        var currentLine = 1
        var index = 0
        while (index < content.length) {
            if (content[index] == '\n') {
                currentLine++
                if (currentLine == targetLine) {
                    return index + 1
                }
            }
            index++
        }
        return content.length
    }

    private fun lineNumberAtOffset(content: String, offset: Int): Int {
        if (offset <= 0 || content.isEmpty()) return 1
        val limit = offset.coerceAtMost(content.length)
        var line = 1
        for (i in 0 until limit) {
            if (content[i] == '\n') {
                line++
            }
        }
        return line
    }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }

    private fun EditorWorkspaceState.activeTabIndex(): Int =
        if (activeTabPath == null) -1 else tabs.indexOfFirst { it.relativePath == activeTabPath }

    private fun List<EditorTabState>.replaceAt(
        index: Int,
        replacement: EditorTabState
    ): List<EditorTabState> = mapIndexed { i, item -> if (i == index) replacement else item }

    companion object {
        const val MAX_HISTORY: Int = 100
        const val MAX_EDITOR_BYTES: Int = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES
    }
}
