# Technical Spec: SPEC-007 — Phase 3B-2 Backing Mini-IDE Code Editor & Bidirectional Chat Handoff

- **Linked PRD**: [SPEC-007-phase3b2-mini-ide-code-editor.md](factory/specs/SPEC-007-phase3b2-mini-ide-code-editor.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Existing Kotlin Multiplatform (`:shared` JVM + Android) + Native Android Jetpack Compose Material 3 Adaptive (`:androidApp`), `WorkspaceFileSystem` (Termux POSIX + Android SAF), Gradle 9.3.1, JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`. **Zero new Maven dependencies.**

## 1. Architecture Overview

```mermaid
flowchart TB
    subgraph AndroidApp[":androidApp (Native Android + Compose)"]
        NAV["CinchRtApp<br/>(Bidirectional Chat ↔ Workspace Editor Routing)"]
        CHAT["ChatScreen / ChatViewModel<br/>InlineDiffCard & ToolCallTimelineCard<br/>('Open in Editor' Action)"]
        WS["WorkspaceScreen / WorkspaceViewModel<br/>(File Explorer + '+ New File' + Editor Tab)"]
        EDUI["com.cinchrt.app.ui.editor<br/>CodeEditorPane | SyntaxHighlightTransformation | EditorDialogs"]
    end

    subgraph SharedKMP[":shared (KMP commonMain: JVM + Android)"]
        LEX["com.cinchrt.shared.editor<br/>CodeLanguage | CodeSyntaxHighlighter (O(n), <=128KB)"]
        BUF["com.cinchrt.shared.editor<br/>EditorModels | EditorStateManager<br/>(Multi-Tab, Undo/Redo, Find/Replace, Go-to-Line, Validation)"]
        FS["WorkspaceFileSystem & WorkspacePathConfiner"]
    end

    NAV --> CHAT
    NAV --> WS
    CHAT -->|Open in Editor| NAV
    WS -->|Ask Chat| NAV
    WS --> EDUI
    WS --> BUF
    WS --> FS
    EDUI --> LEX
    BUF --> LEX
    BUF --> FS
```

## 2. Interfaces, Data Models & Contracts

### 2.1 Pure-Kotlin Syntax Highlighter (`com.cinchrt.shared.editor`)

```kotlin
enum class CodeLanguage(val displayName: String) {
    KOTLIN("Kotlin"),
    JAVA("Java"),
    PYTHON("Python"),
    JAVASCRIPT("JavaScript"),
    TYPESCRIPT("TypeScript"),
    JSON("JSON"),
    YAML("YAML"),
    XML("XML"),
    MARKDOWN("Markdown"),
    SHELL("Shell"),
    C_CPP("C/C++"),
    RUST("Rust"),
    GO("Go"),
    GRADLE("Gradle"),
    PLAIN_TEXT("Plain Text");

    companion object {
        fun fromFilePath(path: String): CodeLanguage
    }
}

enum class SyntaxTokenType {
    KEYWORD,
    TYPE_OR_ANNOTATION,
    STRING,
    NUMBER,
    COMMENT,
    PUNCTUATION,
    PROPERTY_KEY
}

data class SyntaxSpan(
    val start: Int,
    val end: Int,
    val type: SyntaxTokenType
)

object CodeSyntaxHighlighter {
    const val MAX_HIGHLIGHT_BYTES: Int = 128 * 1024

    fun isHighlightingEnabledForSize(byteLength: Int): Boolean =
        byteLength <= MAX_HIGHLIGHT_BYTES

    fun tokenize(text: String, language: CodeLanguage): List<SyntaxSpan>
}
```

- Single-pass linear scanner (`O(n)`): handles line comments (`//`, `#`, `--`), block comments (`/* ... */`, `<!-- ... -->`), double/single/triple-quoted strings with backslash escapes, annotations (`@Name`), JSON/YAML keys, numeric literals (decimal, hex, float), language keywords, and PascalCase type identifiers.
- Returns `emptyList()` immediately when `language == PLAIN_TEXT` or `text.encodeToByteArray().size > MAX_HIGHLIGHT_BYTES`.
- Every emitted `SyntaxSpan` satisfies `0 <= start < end <= text.length` and `prev.end <= next.start`.

### 2.2 Multi-Tab Editor State & Operations (`com.cinchrt.shared.editor`)

```kotlin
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
    val isDirty: Boolean get() = content != originalContent
    val lineCount: Int get() = if (content.isEmpty()) 1 else content.count { it == '\n' } + 1
}

data class EditorFindState(
    val isVisible: Boolean = false,
    val query: String = "",
    val replacement: String = "",
    val matchCase: Boolean = false,
    val matchRanges: List<IntRange> = emptyList(),
    val activeMatchIndex: Int = -1
)

data class EditorWorkspaceState(
    val tabs: List<EditorTabState> = emptyList(),
    val activeTabPath: String? = null,
    val findState: EditorFindState = EditorFindState(),
    val pendingCloseTabPath: String? = null
) {
    val activeTab: EditorTabState? get() = tabs.firstOrNull { it.relativePath == activeTabPath }
}
```

- **`EditorStateManager`**:
  - Pure-Kotlin stateful manager supporting:
    - `openFile(relativePath: String, rawBytes: ByteArray, targetLine: Int? = null): Result<EditorWorkspaceState>`: rejects binary content (NUL byte or invalid binary heuristic) and `rawBytes.size > WorkspaceDefaults.DEFAULT_MAX_READ_BYTES` (`512 KB`); if already open, activates existing tab (and updates `cursorLine` if `targetLine != null`); sets `isSyntaxHighlightingDisabled = rawBytes.size > CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES`.
    - `updateActiveContent(newContent: String)`: pushes prior content to bounded Undo stack (`MAX_HISTORY = 100`), clears Redo stack, recomputes active `findState` matches if visible.
    - `undo()` / `redo()`: pops/pushes snapshots cleanly.
    - `markSaved(relativePath: String, savedContent: String, savedAtEpochMs: Long)`.
    - `reloadTab(relativePath: String, rawBytes: ByteArray)`.
    - `requestCloseTab(relativePath: String)`: closes immediately if `!isDirty`; sets `pendingCloseTabPath = relativePath` if `isDirty`; `confirmDiscardCloseTab()` / `cancelCloseTab()`.
    - `toggleFind()`, `updateFindQuery(query, matchCase)`, `updateReplacement(replacement)`, `findNext()`, `findPrevious()`, `replaceCurrent()`, `replaceAll()`.
    - `goToLine(line: Int): Int`: clamps `line` into `1..lineCount`, updates `cursorLine`, and returns the 0-based character offset of that line's start.
    - `validateNewFilePath(rawRelativePath: String): Result<String>`: normalizes via `WorkspacePathConfiner.normalizeRelativePath`, rejects empty/root/trailing-slash/traversal or control characters.
    - `buildAskChatPrompt(tab: EditorTabState): String`: builds a concise contextual prompt (`"Regarding \`${tab.relativePath}\` (around line ${tab.cursorLine}): "`).

### 2.3 Pure-Compose Code Editor & Chat Handoff (`com.cinchrt.app.ui.*`)

- **`SyntaxHighlightTransformation`** (`com.cinchrt.app.ui.editor`):
  - Implements Compose `VisualTransformation` using `CodeSyntaxHighlighter.tokenize(text.text, language)` and theme-aware colors (`isDarkTheme`), returning `TransformedText(annotatedString, OffsetMapping.Identity)`.
- **`CodeEditorPane`** (`com.cinchrt.app.ui.editor`):
  - Stable test tags for Robolectric Compose UI verification:
    - `editor_pane`, `editor_tab_<relativePath>`, `editor_tab_close_<relativePath>`, `editor_dirty_dot_<relativePath>`
    - `editor_save_button`, `editor_undo_button`, `editor_redo_button`, `editor_find_toggle`, `editor_goto_line_button`, `editor_reload_button`, `editor_ask_chat_button`
    - `editor_find_bar`, `editor_find_input`, `editor_replace_input`, `editor_find_next`, `editor_replace_all`
    - `editor_large_file_banner`, `editor_line_gutter`, `editor_text_field`
    - `editor_new_file_button`, `editor_new_file_dialog`, `editor_discard_dialog`
- **Chat ↔ Editor Wiring**:
  - `InlineDiffCard` and `ToolCallTimelineCard` accept `onOpenInEditor: ((path: String, line: Int?) -> Unit)? = null` (default `null` for 100% backward compatibility) and render `chat_open_in_editor_<callId>` when a workspace file path is available (`diffPreview.path` or `read_file`/`apply_patch` `path` argument + optional `startLine`).
  - `ChatViewModel` adds `prefillComposerFromEditor(prompt: String)` updating `composerText` without erasing active history.
  - `CinchRtApp` connects:
    - `ChatScreen(onOpenFileInEditor = { path, line -> workspaceViewModel.openFileInEditor(path, targetLine = line); currentDestination = CinchRtDestination.WORKSPACE })`
    - `WorkspaceScreen(onAskChatFromEditor = { prompt -> chatViewModel.prefillComposerFromEditor(prompt); currentDestination = CinchRtDestination.CHAT })`
  - `WorkspaceInspectorTab` adds `EDITOR("Editor", "workspace_tab_editor")`.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task within the same wave owns strictly disjoint concrete paths:

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Shared `CodeLanguage` & `O(n)` `CodeSyntaxHighlighter` (`<= 128 KB` guard) + unit tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/editor/CodeLanguage.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/editor/CodeSyntaxHighlighter.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/editor/CodeSyntaxHighlighterTest.kt` | — |
| 1 | `T-02` | Shared `EditorModels` & `EditorStateManager` (multi-tab, undo/redo, find/replace, go-to-line, binary/size & path validation) + unit tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/editor/EditorModels.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/editor/EditorStateManager.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/editor/EditorStateManagerTest.kt` | — |
| 2 | `T-03` | Android pure-Compose `SyntaxHighlightTransformation`, `CodeEditorPane`, `EditorDialogs` + Robolectric UI tests | `androidApp/src/main/kotlin/com/cinchrt/app/ui/editor/SyntaxHighlightTransformation.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/editor/CodeEditorPane.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/editor/EditorDialogs.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/editor/CodeEditorPaneTest.kt` | `T-01`, `T-02` |
| 2 | `T-04` | Android Chat `"Open in Editor"` action buttons on `InlineDiffCard` & `ToolCallTimelineCard` + `AgentTraceCardsTest` | `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/InlineDiffCard.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ToolCallTimelineCard.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/chat/AgentTraceCardsTest.kt` | — |
| 3 | `T-05` | Android `WorkspaceViewModel`, `WorkspaceScreen` (`EDITOR` tab + `+ New File` + tap-to-open), `ChatViewModel`, `ChatScreen`, `CinchRtApp` bidirectional wiring + end-to-end `MiniIdeFlowUiTest` | `androidApp/src/main/kotlin/com/cinchrt/app/ui/workspace/WorkspaceViewModel.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/workspace/WorkspaceScreen.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatViewModel.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatScreen.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/navigation/CinchRtApp.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/editor/MiniIdeFlowUiTest.kt` | `T-03`, `T-04` |

## 4. Verification & Test Strategy

Run the verified offline Gradle command from `AGENTS.md` Section 1:

```powershell
$gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
$env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
$env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
$env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
$env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
& $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline
```

### AC Traceability Matrix

| AC | Verification Method | Target Test Suite / Check |
| :--- | :--- | :--- |
| **AC-1** | Dependency diff + full offline Gradle suite | `git diff -- gradle/libs.versions.toml "*.gradle.kts"` (empty) + full offline Gradle command exit `0` |
| **AC-2** | Syntax language detection, `O(n)` lexer & `128 KB` cutoff | `CodeSyntaxHighlighterTest` (`:shared:jvmTest`) |
| **AC-3** | Multi-tab state, Undo/Redo, Find/Replace, Go-to-Line, confinement | `EditorStateManagerTest` (`:shared:jvmTest`) |
| **AC-4** | `SyntaxHighlightTransformation` & `CodeEditorPane` UI tests | `CodeEditorPaneTest` (`:androidApp:testDebugUnitTest`, `@Config(sdk = [34])`) |
| **AC-5** | Workspace open/edit/save/`+ New File` flow tests | `MiniIdeFlowUiTest` (`:androidApp:testDebugUnitTest`, `@Config(sdk = [34])`) |
| **AC-6** | Bidirectional Chat ↔ Editor handoff (compact `412dp` & expanded `840dp`) | `AgentTraceCardsTest`, `MiniIdeFlowUiTest` |

## 5. Risks & Rollback Plan

- **Risk 1 — Nested Vertical Scroll Constraints in Compose**: `WorkspaceScreen` wraps compact mode in a `LazyColumn` and expanded right pane in `verticalScroll`. Placing a vertically scrollable `BasicTextField` with unbounded height inside a `LazyColumn` causes `"Vertical viewport was given unbounded height"`. *Mitigation*: Give `CodeEditorPane`'s editor surface a bounded height (`heightIn(min = 280.dp, max = 520.dp)` in compact scroll or `weight(1f)` inside bounded non-scrolling expanded container) and test both `w412dp-h915dp` and `w840dp-h900dp` in Robolectric.
- **Risk 2 — `BasicTextField` `VisualTransformation` Offset Mismatch**: Any length difference between raw text and transformed `AnnotatedString` crashes Compose with `IllegalStateException`. *Mitigation*: `SyntaxHighlightTransformation` applies only `SpanStyle` ranges to the exact original `text.text` string and uses `OffsetMapping.Identity`, verified by unit tests in `CodeEditorPaneTest`.
- **Rollback Plan**: All editor code lives in new `com.cinchrt.shared.editor` and `com.cinchrt.app.ui.editor` packages plus additive optional callbacks on Chat/Workspace screens; reverting the PR cleanly restores the Phase 3B-1 read-only Workspace file viewer with zero persistent schema changes.
