# SPEC-007: Phase 3B-2 — Backing Mini-IDE Code Editor & Bidirectional Chat Handoff

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-12-03`
- **Linked Technical Spec**: [SPEC-007-phase3b2-mini-ide-code-editor-tech-spec.md](factory/specs/SPEC-007-phase3b2-mini-ide-code-editor-tech-spec.md)

## 1. Problem Statement

CinchRT's `Workspace` tab currently provides a read-only file preview alongside manual patch application and Termux command execution, forcing developers to drop out to external apps whenever they want to inspect syntax-highlighted code, make quick manual edits, create a new source file, or jump straight from an agent's inline diff or `read_file` tool trace into the file itself. Phase 3B-2 upgrades the `Workspace` tab into a lightweight, mobile-first **Mini-IDE** backed by a pure-Compose multi-tab code editor, zero-dependency linear-time syntax highlighter, and bidirectional **Chat ↔ Editor** handoff—completing the Phase 3 roadmap.

## 2. Target Users & Context

- **Primary Users**: Mobile developers using CinchRT on Android phones (`412dp` compact) and foldables/tablets (`840dp` expanded, e.g., Google Pixel Fold) to browse project trees, read and edit code with syntax highlighting, save changes safely to Termux or SAF workspaces, and fluidly alternate between autonomous Chat agent loops and manual editing.
- **Platform & Toolchain Constraints**:
  - **Zero New Maven Dependencies**: Pure Kotlin `:shared` lexer/buffer engine + native Jetpack Compose Material 3 (`BasicTextField`, `VisualTransformation`, `AnnotatedString`), existing `WorkspaceFileSystem` (Termux POSIX + Android SAF), JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`, and offline Gradle verification per `AGENTS.md`.

## 3. Scope

### In Scope
1. **Zero-Dependency Linear-Time Syntax Highlighter (`:shared`)**:
   - `CodeLanguage` detection by file extension and special filename for `KOTLIN`, `JAVA`, `PYTHON`, `JAVASCRIPT`, `TYPESCRIPT`, `JSON`, `YAML`, `XML`, `MARKDOWN`, `SHELL`, `C_CPP`, `RUST`, `GO`, `GRADLE`, and `PLAIN_TEXT`.
   - Single-pass `O(n)` `CodeSyntaxHighlighter` emitting sorted, non-overlapping `SyntaxSpan` tokens (`KEYWORD`, `TYPE_OR_ANNOTATION`, `STRING`, `NUMBER`, `COMMENT`, `PUNCTUATION`, `PROPERTY_KEY`) with zero catastrophic-backtracking regexes.
   - **Large-File Performance Guard**: Live syntax highlighting enabled up to `128 KB` (`131,072` bytes); files between `128 KB` and `512 KB` automatically fall back to plain monospace editing with an informational banner; binary files and files `> 512 KB` (`WorkspaceDefaults.DEFAULT_MAX_READ_BYTES`) are rejected cleanly with safe error messaging.
2. **Multi-Tab Editor State, Undo/Redo, Find/Replace & Safe File Creation (`:shared`)**:
   - `EditorStateManager` managing multiple open file tabs per active workspace, dirty (`unsaved`) indicators, bounded per-tab Undo/Redo history (max `100` snapshots), in-file Find & Replace (case-sensitive toggle, Next/Prev match navigation, Replace / Replace All), Go-to-Line (`1..lineCount`), Reload-from-disk, and close-dirty-tab confirmation flow.
   - **Create New File** (`+ New File`): Confined strictly within the active workspace via `WorkspacePathConfiner` (rejecting path traversal `..`, absolute paths, NUL/control chars, and existing-file overwrite), writing via `WorkspaceFileSystem.writeFileBytes` and opening the new file immediately in an editor tab.
3. **Pure-Compose Adaptive Mini-IDE Inside the Workspace Tab (`:androidApp`)**:
   - Preserves the clean 4-tab main navigation (`Models`, `Chat`, `Benchmark`, `Workspace`) while upgrading `WorkspaceScreen` with an **`Editor`** inspector tab (`workspace_tab_editor`).
   - Tapping any file in the Workspace file explorer opens it directly in a tab in the Editor (and switches to the Editor pane on compact screens; on expanded `840dp` foldable layouts, shows workspace/file explorer alongside the live Editor).
   - Pure-Compose `CodeEditorPane` with horizontal scrollable tab strip (dirty dot `•` + close button), toolbar (`Save`, `Undo`, `Redo`, `Find`, `Go to Line`, `Reload`, `Ask Chat`), line-number gutter, `BasicTextField` with `SyntaxHighlightTransformation`, and discard-unsaved-changes confirmation dialog.
4. **Bidirectional Chat ↔ Mini-IDE Handoff (`:androidApp`)**:
   - **Chat → Editor (`Open in Editor`)**: `InlineDiffCard` (`apply_patch`) and file-referencing `ToolCallTimelineCard`s (`read_file`, `apply_patch`) expose an **`Open in Editor`** button (`chat_open_in_editor_<callId>`) that switches to the `Workspace` tab, opens the target workspace file in the Editor, and jumps to the referenced line (e.g., `startLine` when present).
   - **Editor → Chat (`Ask Chat`)**: Toolbar button (`editor_ask_chat_button`) prefills `ChatViewModel`'s composer with a structured reference to the active file path and current line/context and switches to the `Chat` tab.

### Non-Goals (Explicitly Out of Scope)
- **File Delete / Rename in File Tree**: Deferred beyond v1 to avoid accidental destructive filesystem operations on mobile touchscreens.
- **LSP / Autocomplete / Inline Diagnostics**: Out of scope for lightweight pure-Compose Mini-IDE v1.
- **Third-Party Native/WebView Editor Libraries** (e.g., Sora Editor, CodeMirror): Explicitly excluded to maintain zero new Maven dependencies and full Robolectric Compose testability.
- **Phase 4 Hybrid Cloud Fallbacks**: Tracked separately.

## 4. Functional Requirements & User Stories

1. As a mobile developer, I want to tap any source file in my Workspace file tree and edit it in a syntax-highlighted multi-tab code editor with line numbers, Undo/Redo, Find & Replace, Go-to-Line, and manual Save so I can make quick fixes without leaving CinchRT.
2. As a developer working on a new feature, I want to create a new file inside my confined Workspace and start editing it immediately without risking path traversal or overwriting existing files.
3. As a developer reviewing an agent's work in Chat, I want a one-tap **Open in Editor** button on inline diffs and `read_file` tool traces to jump straight to that file, and an **Ask Chat** button in the Editor to send file/line context back into Chat.
4. As a user opening large or binary files on a phone, I want the editor to stay responsive by automatically disabling syntax highlighting above `128 KB` and rejecting binary or `> 512 KB` files cleanly without freezing or crashing.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated `:shared:jvmTest` or `:androidApp:testDebugUnitTest` (Robolectric `@Config(sdk = [34])`) checks verified offline per `AGENTS.md`:

- **AC-1 (Zero New Dependencies & Full Offline Verification)**: Zero new Maven/Gradle dependencies added to `gradle/libs.versions.toml` or `*.gradle.kts`; full offline verification (`:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline`) exits `0` with all existing tests (406+ baseline) plus all new `SPEC-007` tests passing.
- **AC-2 (Zero-Dependency Linear-Time Syntax Lexer)**: `CodeLanguage.fromFilePath` accurately classifies supported extensions/filenames; `CodeSyntaxHighlighter.tokenize` produces sorted, non-overlapping spans for keywords, types/annotations, strings (including escapes), numbers, and comments across Kotlin, Python, JSON, XML, Shell, and JS/TS in `O(n)` time, and returns `emptyList()` when input exceeds `128 KB`. Verified by `CodeSyntaxHighlighterTest` (`:shared:jvmTest`).
- **AC-3 (Multi-Tab Editor State, Undo/Redo, Find/Replace, Go-to-Line & Confinement)**: `EditorStateManager` manages multi-tab open/select/close/dirty state, bounded Undo/Redo (`<= 100` snapshots), case-sensitive/insensitive Find & Replace (`replaceCurrent`, `replaceAll`), clamped Go-to-Line offset math, binary/`> 512 KB` rejection, and `WorkspacePathConfiner` new-file path validation. Verified by `EditorStateManagerTest` (`:shared:jvmTest`).
- **AC-4 (Pure-Compose `CodeEditorPane` & Dialogs)**: `SyntaxHighlightTransformation` preserves exact 1:1 `OffsetMapping.Identity`; `CodeEditorPane` renders multi-tab bar with dirty indicator, Save/Undo/Redo/Find/Go-to-Line/Ask-Chat actions, line-number gutter, Find & Replace bar, large-file plain-text notice (`> 128 KB`), and dirty-tab discard confirmation dialog. Verified by Robolectric `CodeEditorPaneTest`.
- **AC-5 (Workspace Mini-IDE Editing, Save & New File Creation)**: Tapping a file in `WorkspaceScreen` opens it in the `Editor` tab; editing marks the tab dirty; tapping **Save** writes back via `WorkspaceFileSystem.writeFileBytes` and clears dirty state; `+ New File` creates a workspace-confined file and rejects traversal (`../escape.kt`) or existing-file collisions safely. Verified by `MiniIdeFlowUiTest`.
- **AC-6 (Bidirectional Chat ↔ Editor Handoff)**: `InlineDiffCard` and file-referencing `ToolCallTimelineCard`s (`read_file`, `apply_patch`) render **`Open in Editor`** (`chat_open_in_editor_<callId>`) which navigates to `Workspace` (`Editor` tab) and loads that file; tapping **`Ask Chat`** (`editor_ask_chat_button`) in the Editor navigates to `Chat` and prefills the composer with active file/line context. Verified across compact (`412dp`) and expanded (`840dp`) layouts by `AgentTraceCardsTest` and `MiniIdeFlowUiTest`.

## 6. Security, Privacy & Operational Requirements

- **Strict Workspace Confinement**: Every open, save, reload, and new-file operation MUST normalize and confine paths via `WorkspacePathConfiner` and execute through `WorkspaceFileSystem` (never raw `File(path)` outside workspace root); `+ New File` rejects existing paths (`exists(path) == true`) to prevent silent overwrites.
- **No Unbounded Memory or Main-Thread Stalls**: File reads enforce `WorkspaceDefaults.DEFAULT_MAX_READ_BYTES` (`512 KB`), binary detection rejects NUL/binary blobs, and syntax lexing short-circuits cleanly above `128 KB`.
- **Unsaved Data Protection**: Closing a dirty tab prompts for explicit Discard/Cancel confirmation, and switching workspaces clears editor state safely.

## 7. Open Questions & Decisions

- [x] **Q1 — Navigation Shell**: Resolved -> Upgrade existing `Workspace` tab into the Mini-IDE (keeping 4-tab main nav clean).
- [x] **Q2 — Editor Stack**: Resolved -> Pure Compose + zero-dependency `:shared` syntax lexer.
- [x] **Q3 — File Operations**: Resolved -> Open, edit, save existing files + Create New File (workspace-confined; defer delete/rename).
- [x] **Q4 — Large-File Strategy**: Resolved -> Live syntax highlighting up to `128 KB` (auto-fallback to plain monospace above `128 KB`), hard editor open cap at `512 KB` with binary rejection.
- [x] **Q5 — Chat ↔ Editor Handoff**: Resolved -> Bidirectional (`Open in Editor` from Chat diffs/tool cards + `Ask Chat` from Editor toolbar).

*(All blocking questions resolved.)*

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-12-04T21:47:01Z`
- **Run ID**: `RUN-20261204-001`
