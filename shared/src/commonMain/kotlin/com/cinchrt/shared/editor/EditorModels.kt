package com.cinchrt.shared.editor

/**
 * Immutable UI/domain state for a single open editor tab.
 */
data class EditorTabState(
    val relativePath: String,
    val displayName: String,
    val language: CodeLanguage,
    val originalContent: String,
    val content: String,
    val isSyntaxHighlightingDisabled: Boolean = false,
    val cursorLine: Int = 1,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val isSaving: Boolean = false,
    val lastSavedEpochMs: Long? = null
) {
    val isDirty: Boolean
        get() = content != originalContent

    val lineCount: Int
        get() = if (content.isEmpty()) 1 else content.count { it == '\n' } + 1
}

/**
 * Immutable state for the active tab's in-file Find & Replace bar.
 */
data class EditorFindState(
    val isVisible: Boolean = false,
    val query: String = "",
    val replacement: String = "",
    val matchCase: Boolean = false,
    val matchRanges: List<IntRange> = emptyList(),
    val activeMatchIndex: Int = -1
)

/**
 * Immutable multi-tab workspace editor state exposed by [EditorStateManager].
 */
data class EditorWorkspaceState(
    val tabs: List<EditorTabState> = emptyList(),
    val activeTabPath: String? = null,
    val findState: EditorFindState = EditorFindState(),
    val pendingCloseTabPath: String? = null
) {
    val activeTab: EditorTabState?
        get() = tabs.firstOrNull { it.relativePath == activeTabPath }
}
