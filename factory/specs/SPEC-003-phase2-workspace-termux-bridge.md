# SPEC-003: Phase 2 — Workspace Management, Git Workflows, Termux Bridge & Core Coding Tools

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-11-26`
- **Linked Technical Spec**: [SPEC-003-phase2-workspace-termux-bridge-tech-spec.md](factory/specs/SPEC-003-phase2-workspace-termux-bridge-tech-spec.md)

## 1. Problem Statement

Phases 1 and 1.5 (`SPEC-001`, `SPEC-002`) delivered an on-device LiteRT-LM runtime, Model Manager, benchmark/tool-call probe suite, and streaming Markdown chat UI. To move CinchRT from a local chat harness toward a real mobile coding harness, Phase 2 must give CinchRT safe, deterministic access to local codebases, Git workflows, on-device shell/test execution via Termux, and core file-reading, search, and unified-patch tools—all built on pure-Kotlin `:shared` contracts ready for Phase 3's autonomous agent loop and HITL approval gates.

## 2. Target Users & Context

- **Primary Users**: Mobile developers inspecting repositories, applying code patches, managing local Git branches/commits, and running builds/linters/tests directly from an Android phone or foldable (Google Pixel Fold) with Termux installed.
- **Platform & Toolchain Constraints**:
  - **Architecture**: Pure-Kotlin `:shared` KMP core (`jvm` + `android`) for workspace models, path confinement, unified diff patching, text search, Git command/output parsing, and the Phase 3–ready `ToolRegistry` + Native Android Jetpack Compose Material 3 UI (`:androidApp`) and Android SAF / Termux `RUN_COMMAND_SERVICE` drivers.
  - **Zero Heavy External Dependencies**: Keep zero new Maven dependencies (no JGit bloat; stays 100% compatible with JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`, and offline sandbox verification per `AGENTS.md`).
  - **Android 11–16 Package Visibility & Security**: Declare `<queries><package android:name="com.termux" /></queries>`, `<uses-permission android:name="com.termux.permission.RUN_COMMAND" />`, explicit `Intent` + `FLAG_MUTABLE | FLAG_ONE_SHOT` `PendingIntent` targeting a non-exported `TermuxResultReceiver` with per-execution nonce validation.

## 3. Scope

### In Scope
1. **Workspace Management (Termux POSIX + SAF Folder Access)**:
   - Persist registered workspaces locally (`WorkspacesRepository`, atomic JSON store) supporting two backing modes:
     - **`TERMUX_POSIX`**: Repositories cloned or opened inside Termux's native POSIX home directory (`~/cinchrt-workspaces/<slug>`) for frictionless Git/chmod/symlink/build execution.
     - **`SAF_TREE`**: Local device folders opened via Android Storage Access Framework (`ActivityResultContracts.OpenDocumentTree`, including Termux's built-in `com.termux.documents` DocumentsProvider) with persisted URI permissions.
   - Strict workspace path confinement (`WorkspacePathConfiner`) rejecting path traversal (`..`), NUL bytes, leading-slash escapes, and disallowed paths before any file read/search/patch executes.
2. **Termux Command Execution & Test Output Capture Bridge (`TermuxCommandBridge`)**:
   - Termux health/readiness checker verifying: (a) `com.termux` installed, (b) `com.termux.permission.RUN_COMMAND` granted (with runtime permission request button), and (c) `allow-external-apps=true` guidance/detection (explicit diagnostic when Termux returns `errCode == 2` / external-apps blocked).
   - Background execution via `com.termux.RUN_COMMAND` (`com.termux.app.RunCommandService`) returning structured `CommandExecutionResult` (`exitCode`, `stdout`, `stderr`, `stdoutTruncated`, `stderrTruncated`, `stdoutOriginalLength`, `stderrOriginalLength`, `durationMs`, `internalErrorCode`, `internalErrorMessage`).
   - Configurable execution timeout (default `60 s`, max `300 s`), cooperative coroutine cancellation, and one-time execution nonce verification on the non-exported `TermuxResultReceiver`.
   - Test/build output capture with structured pass/fail summary, truncation indicator (Termux's ~100 KB binder limit), and persisted recent command history per workspace.
3. **Local Git Workflows (Clone, Status, Diff, Branch Switch, Commit)**:
   - Execute Git operations via non-shell-interpolated argument arrays (`/data/data/com.termux/files/usr/bin/git` + explicit `String[]` args) inside the active Termux workspace:
     - **Clone**: Clone HTTPS or SSH repo into `~/cinchrt-workspaces/<sanitizedName>` (supports user's existing Termux SSH/git credentials OR an optional Keystore AES-GCM encrypted HTTPS Personal Access Token passed safely without appearing in logs/history/URLs, restricted to HTTPS URLs and redacted from all output/errors).
     - **Status**: Structured porcelain parser (`branch`, `ahead`/`behind`, `staged`, `unstaged`, `untracked` entries).
     - **Diff**: View unstaged/staged unified diffs (`git diff` / `git diff --cached`).
     - **Branch Switch / Create**: List local branches and switch/create branch safely (rejecting option-injection names starting with `-`).
     - **Stage & Local Commit**: Stage selected/all paths and commit locally with non-empty commit message. Remote `git push` remains strictly out of scope / manual in Phase 2.
4. **Core Coding Tools & Phase 3–Ready `ToolRegistry` (`:shared`)**:
   - Unified `ToolRegistry` & `AgentTool` contract accepting JSON arguments (`JsonObject`) matching Phase 1's `ToolCallProbeSuite` schemas:
     - `list_files` (`path`, `maxDepth`, `includeHidden`) — lists workspace files skipping `.git/`, `build/`, `.gradle/`, `node_modules/`.
     - `read_file` (`path`, `startLine`, `endLine`) — reads 1-based line ranges with line numbers, binary-file detection, and byte/line caps.
     - `search_files` (`query`, `path`, `isRegex`, `maxResults`) — literal or bounded regex text search returning `path`, `lineNumber`, and snippet, skipping binary and ignored directories.
     - `apply_patch` (`path`, `patch`, `dryRun`) — pure-Kotlin unified diff parser & applier validating hunk headers (`@@ -a,b +c,d @@`) and context lines strictly; `dryRun = true` computes preview stats/diff without touching disk; `dryRun = false` applies atomically and fails cleanly without partial corruption on hunk mismatch.
     - `run_command` (`command`, `workingDir`, `timeoutSec`) — executes shell/test commands via Termux bridge strictly confined to the active workspace directory, returning structured stdout/stderr/exitCode/truncation output.
     - `git_status` and `git_diff` — structured read-only Git inspection tools.
5. **Adaptive Workspace Tab & Interactive Tool/Termux Runner UI (`:androidApp`)**:
   - Add a 4th destination **`Workspace`** (`CinchRtDestination.WORKSPACE`) to `CinchRtApp` (adaptive phone single-pane + unfolded Pixel Fold dual-pane layout).
   - **Left/Top Pane**: Termux Bridge Health Banner (installed / permission / `allow-external-apps` status + setup instructions), Active Workspace Selector, "Open Local Folder (SAF)" & "Clone Git Repo" dialogs, Optional Git HTTPS PAT management sheet (Keystore-backed), and Git Status/Branch/Commit panel.
   - **Right/Main Pane**: Tabbed interactive inspector for **(a) Files & Search** (browse tree, read line-numbered files, run workspace search), **(b) Patch Tool** (paste/preview unified diff with `dryRun` validation and explicit Apply button), and **(c) Termux Runner** (execute build/test commands inside workspace, view exit code/duration/stdout/stderr/truncation badges and recent run log).

### Non-Goals (Explicitly Out of Scope)
- **Phase 3 Agentic Loop & Mini-IDE**: Autonomous multi-step LLM tool-calling loop in `ChatScreen`, inline diff cards inside chat, HITL approval modals for autonomous agent calls, full code editor, MCP client, and custom user tool definitions.
- **Remote Git Push / Pull / Merge Conflict Resolution UI**: Phase 2 focuses on local clone/status/diff/branch/commit; remote push remains deferred/manual.
- **Issues #6 & #7**: GFM Markdown tables (#6) and SAF Model Export (#7) are tracked separately and excluded from `SPEC-003`.
- **Root / Shizuku / Embedded Linux Chroot**: Execution bridge targets standard non-root Termux (`com.termux`).

## 4. Functional Requirements & User Stories

1. As a mobile developer, I want to either open a local device folder via SAF (including Termux's document provider) or clone a Git repository into a POSIX Termux workspace so I can inspect real projects from my phone or Pixel Fold.
2. As a developer working with private repositories, I want CinchRT to use my existing Termux SSH/Git credentials or an optional Keystore-encrypted HTTPS PAT (never logged or echoed in errors) to clone repositories and make local Git commits safely.
3. As a developer testing on-device, I want CinchRT to clearly tell me if Termux, `RUN_COMMAND` permission, or `allow-external-apps=true` needs setup, and then run build/test commands with captured `stdout`, `stderr`, exit code, duration, and truncation indicators.
4. As a developer preparing for Phase 3 autonomous agents, I want deterministic `list_files`, `read_file`, `search_files`, `apply_patch` (with `dryRun` preview), `run_command`, `git_status`, and `git_diff` tools behind a shared `ToolRegistry` that matches Phase 1's `ToolCallProbeSuite` JSON schemas, testable both in JVM unit tests and interactively in the new Workspace tab.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated unit/Robolectric Compose tests verified offline via `AGENTS.md`:

- **AC-1 (Zero New Dependencies & Full Offline Build Health)**: Zero new Maven/Gradle dependencies are added; full offline verification (`:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug --no-daemon --offline`) exits `0` with all Phase 1/1.5 regression tests plus new Phase 2 tests passing.
- **AC-2 (Workspace Path Confinement & Persistence)**: `WorkspacePathConfiner` rejects traversal (`..`, mixed slashes, NUL bytes, absolute root escapes) and normalizes safe workspace-relative paths; `WorkspacesRepository` persists and reloads `TERMUX_POSIX` and `SAF_TREE` workspaces atomically across restarts, verified by unit tests.
- **AC-3 (File Reading & Bounded Workspace Search Tools)**: `list_files`, `read_file` (1-based `startLine`..`endLine`, binary detection, size caps), and `search_files` (literal + regex, skips `.git`/`build`/binary files, respects `maxResults`) execute deterministically via `ToolRegistry` and `JvmLocalWorkspaceFileSystem` (and `SafWorkspaceFileSystem` under Robolectric), verified by unit tests.
- **AC-4 (Unified Diff `apply_patch` Dry-Run & Atomic Apply)**: `UnifiedDiffApplier` / `apply_patch` accurately applies single- and multi-hunk unified diffs, rejects hunk context mismatches without modifying the target file, previews changes without writing disk when `dryRun = true`, and matches Phase 1's `ToolCallProbeSuite` argument schema (`path`, `patch`, `dryRun`), verified by `:shared:jvmTest` unit tests.
- **AC-5 (Termux `RUN_COMMAND` Bridge, Android 14+ Receiver Security & Truncation)**:
  - `AndroidManifest.xml` declares `<queries><package android:name="com.termux" /></queries>`, `<uses-permission android:name="com.termux.permission.RUN_COMMAND" />`, and non-exported `TermuxResultReceiver`.
  - `TermuxCommandBridge` constructs explicit `com.termux`/`com.termux.app.RunCommandService` Intents with `FLAG_MUTABLE | FLAG_ONE_SHOT` `PendingIntent` carrying a per-execution nonce, rejects callbacks with invalid/replayed nonces, parses `stdout`, `stderr`, `exitCode`, truncation flags (`stdout_original_length`, `stderr_original_length`), and `err`/`errmsg` (including `allow-external-apps=true` diagnostics), and enforces command timeouts cleanly, verified by Robolectric unit tests.
- **AC-6 (Git Argument Safety, Porcelain Parsing & Secret-Safe PAT Handling)**:
  - Git commands (`clone`, `status`, `diff`, `branch`, `checkout`, `add`, `commit`) invoke `/data/data/com.termux/files/usr/bin/git` with direct argument arrays (zero `sh -c` string interpolation), reject branch/path/URL option-injection inputs (e.g., leading `-` arguments or non-HTTPS/SSH schemes), and parse `git status --porcelain=v1 -b` accurately into structured `GitStatusSnapshot`.
  - Optional Git HTTPS PAT is encrypted via Android Keystore AES-GCM (`KeystoreGitTokenStore`), rejected on whitespace/control chars without echoing secrets, passed only for allowlisted HTTPS clone operations without embedding in URLs or logs, and redacted from all stdout/stderr/UI errors, verified by unit tests.
- **AC-7 (ToolRegistry Schema Alignment with `ToolCallProbeSuite`)**: `ToolRegistry` dispatches JSON invocations for `read_file`, `apply_patch`, `run_command`, `list_files`, `search_files`, `git_status`, and `git_diff`, validating required argument types and returning structured `ToolExecutionResult` objects (never uncaught exceptions on invalid arguments), verified by `:shared:jvmTest` unit tests.
- **AC-8 (Adaptive Workspace Tab & Interactive Tool/Termux UI)**: `CinchRtApp` exposes 4 destinations (`Models`, `Chat`, `Benchmark`, `Workspace`) adapting cleanly across compact (`412dp`) and expanded (`840dp` Pixel Fold dual-pane) layouts; `WorkspaceScreen` renders Termux health diagnostics, workspace switcher/clone/SAF actions, Git status/commit controls, file read/search, patch dry-run/apply, and Termux command runner output cleanly without losing state on Activity recreation, verified by Robolectric Compose UI tests (`@Config(sdk = [34])`).

## 6. Security, Privacy & Operational Requirements

- **Strict Path Confinement**: Every file tool (`list_files`, `read_file`, `search_files`, `apply_patch`) and command `workingDir` must validate paths through `WorkspacePathConfiner` before execution; escaping the active workspace root is hard-denied.
- **No Shell Interpolation for Structured Git**: Structured Git workflows pass explicit `String[]` argument vectors directly to the `git` binary (with `--` argument terminators before paths/messages) and reject flag-injection values (`-` prefix on branch names, invalid clone URL schemes such as `ext::` or `file://`).
- **Receiver Spoofing Protection**: `TermuxResultReceiver` is `android:exported="false"` (reachable solely via CinchRT's own `PendingIntent`) and validates a one-time random `executionId` + `nonce` per invocation.
- **Secret Handling & Redaction**: Optional Git HTTPS PAT uses Android Keystore AES-GCM encryption, never appears in `git clone` URL strings or logs, is passed via `http.extraHeader` only for HTTPS requests, and is redacted from all `stdout`, `stderr`, `CommandExecutionResult`, and ViewModel error messages (including catching `IllegalArgumentException` / Keystore exceptions in `WorkspaceViewModel` per `AGENTS.md` Section 3).
- **NonCancellable Coroutine Safety**: Any cleanup inside `withContext(NonCancellable)` (such as cancelling pending Termux callback registrations or releasing file handles) follows `AGENTS.md` Section 3 with `currentCoroutineContext().ensureActive()` immediately afterward.

## 7. Open Questions & Decisions

- [x] **Q1 — Workspace Storage & Termux Interop**: Resolved -> **Termux-native POSIX workspaces (`~/cinchrt-workspaces/<repo>`) + Android SAF DocumentTree access** (including Termux's built-in `DocumentsProvider`).
- [x] **Q2 — Git Scope & Credentials**: Resolved -> **Local Git workflows** (clone, status, diff, branch switch, local commit) via Termux `git`, reusing existing Termux credentials plus optional Keystore-backed HTTPS PAT; remote push deferred/manual.
- [x] **Q3 — Phase 2 UI Surface**: Resolved -> **Dedicated adaptive 4th `Workspace` tab** with Termux health check, workspace/Git controls, file/search/patch tools, and Termux command/test runner console (keeping Phase 3 autonomous LLM agent loop decoupled).
- [x] **Q4 — Scope vs. Issues #6 & #7**: Resolved -> **Strictly Phase 2** (Issues #6 and #7 remain separate fast-track items).

*(All blocking questions resolved.)*

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-11-27T07:02:34Z`
- **Run ID**: `RUN-20261126-003`
