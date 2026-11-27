# Gate 2 Release Packet: RUN-20261126-003

- **Spec**: `factory/specs/SPEC-003-phase2-workspace-termux-bridge.md`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Branch / Commit Range**: `factory/RUN-20261126-003`
- **Prepared At**: `2026-11-27T08:06:45Z`
- **Overall Readiness**: `READY_FOR_GATE_2`

## 1. Summary of Changes

Phase 2 (`SPEC-003`) successfully transforms CinchRT from an on-device LLM chat harness into a robust mobile coding platform. Key additions include:

- **Workspace Management & Path Confinement**:
  - `WorkspacesRepository` with atomic JSON persistence supporting `TERMUX_POSIX` (`~/cinchrt-workspaces/<slug>`) and `SAF_TREE` (Storage Access Framework / Termux documents provider).
  - `WorkspacePathConfiner`: Strict lexical and canonical ancestry validation rejecting path traversal (`..`), NUL bytes, symlink escapes, and root escapes.
- **Termux Command Bridge & Security**:
  - `TermuxCommandBridge` integrating `com.termux.app.RunCommandService` via explicit intents, `FLAG_MUTABLE | FLAG_ONE_SHOT` pending intents, non-exported `TermuxResultReceiver` with one-time execution nonce validation, timeout handling, and `allow-external-apps=true` diagnostics.
  - Output capture with structured stdout/stderr, original/truncated length tracking, exit code, and execution duration.
- **Local Git Workflows & Secure PAT Storage**:
  - Direct argument vector invocation (`/data/data/com.termux/files/usr/bin/git`) rejecting option injection and flag-spoofing.
  - Porcelain v1 status parsing, unified diff viewing, local branch switching/creation, staging, and local committing.
  - `KeystoreGitTokenStore`: Android KeyStore AES-GCM encryption for HTTPS Personal Access Tokens, input validation against control characters, and strict header-only injection without echoing secrets in URLs, logs, or UI errors.
- **Core Coding Tools & Phase 3–Ready `ToolRegistry`**:
  - Pure-Kotlin implementations of `list_files`, `read_file` (1-based line ranges, binary detection, size caps), `search_files` (literal/regex search, skipping `.git`/`build`/binaries), `apply_patch` (pure-Kotlin unified diff applier with `dryRun` preview and atomic apply without partial corruption), `run_command`, `git_status`, and `git_diff`.
  - JSON argument deserialization matching Phase 1's `ToolCallProbeSuite` schemas.
- **Adaptive Workspace Tab & UI**:
  - 4th app destination (`CinchRtDestination.WORKSPACE`) supporting compact phones (`412dp`) and expanded Pixel Fold dual-pane layouts (`840dp`).
  - `WorkspaceScreen`: Termux health diagnostics, workspace switcher/clone/SAF picker, Git status/branch/commit controls, file explorer, search, patch review, and Termux command runner console.

## 2. Acceptance Criteria Traceability

| AC ID | Requirement | Verification Evidence (Test / Command) | Status |
| :--- | :--- | :--- | :--- |
| `AC-1` | Zero New Dependencies & Offline Build Health | Empty git diff on `gradle/libs.versions.toml` and `*.gradle.kts` files; typecheck, lintDebug, assembleDebug, `:shared:jvmTest` (87/87), and `:androidApp:testDebugUnitTest` (110/110) passed offline. | `PASS` |
| `AC-2` | Workspace Path Confinement & Persistence | `WorkspacePathConfinerTest` (3/3) and `WorkspacesRepositoryTest` (2/2) passed (traversal/NUL/absolute path rejection, slug normalization, atomic JSON persistence). | `PASS` |
| `AC-3` | File Reading & Bounded Workspace Search Tools | `JvmLocalWorkspaceFileSystemTest` (3/3), `SafWorkspaceFileSystemTest` (4/4), `TermuxBridgeWorkspaceFileSystemTest` (7/7), `WorkspaceSearchEngineTest` (2/2), and `WorkspaceToolsIntegrationJvmTest` (4/4) passed. | `PASS` |
| `AC-4` | Unified Diff `apply_patch` Dry-Run & Atomic Apply | `UnifiedDiffApplierTest` (4/4) and `WorkspaceToolsIntegrationJvmTest` passed (single/multi-hunk diffs, dryRun=true non-mutation, atomic apply, hunk mismatch rejection). | `PASS` |
| `AC-5` | Termux `RUN_COMMAND` Bridge & Receiver Security | `TermuxCommandBridgeTest` (9/9) passed under Robolectric `@Config(sdk=[34])` (Manifest queries/permissions, non-exported receiver, nonce validation, truncation parsing, diagnostics). | `PASS` |
| `AC-6` | Git Argument Safety, Porcelain Parsing & PAT Security | `GitPorcelainParserTest` (2/2), `GitWorkflowServiceTest` (7/7), and `KeystoreGitTokenStoreTest` (4/4) passed (direct git argv, option-injection rejection, porcelain parsing, Keystore AES-GCM PAT). | `PASS` |
| `AC-7` | ToolRegistry Schema Alignment with `ToolCallProbeSuite` | `ToolRegistryTest` (6/6) passed (all 7 core tools, JSON schema alignment, strict validation, structured `ToolExecutionResult`). | `PASS` |
| `AC-8` | Adaptive Workspace Tab & Interactive UI | `AdaptiveAppNavigationTest` (3/3), `WorkspaceScreenUiTest` (5/5), and `CommandHistoryStoreTest` (2/2) passed under Robolectric `@Config(sdk=[34])` (4 destinations, dual-pane layouts, UI tools). | `PASS` |

## 3. Automated Verification Receipts

- **Dependency Diff**: `git diff -- gradle/libs.versions.toml build.gradle.kts shared/build.gradle.kts androidApp/build.gradle.kts` — `PASS` (Empty diff: zero new Maven dependencies)
- **Typecheck**: `& $gradleBat :shared:jvmTestClasses :androidApp:compileDebugUnitTestKotlin "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline` — `PASS`
- **Test Suite**: `& $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline` — `PASS (197 passed, 0 failed, 0 skipped: 87 shared jvm tests, 110 android debug unit tests)`
- **Lint**: `& $gradleBat :androidApp:lintDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline` — `PASS` (0 errors)
- **Build**: `& $gradleBat :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline` — `PASS`
- **Receipt File**: `factory/runs/RUN-20261126-003/verification-passed.json`

## 4. Adversarial Review & Remediation Summary

- **Reviewer Verdict**: `APPROVED` (Rounds: `1`, Blocking Defects Remaining: `0`, All 4 initial defects BUG-001, BUG-002, SEC-001, SEC-002 fully resolved with zero regressions).
- **QA Verdict**: `APPROVED` (Rounds: `1`, Blocking Defects Remaining: `0`, 197/197 tests passing).

## 5. Physical Pixel Fold + Termux On-Device Verification Checklist

No live Termux instance is installed on the Windows host; validate these 4 on-device items after installing the debug APK:
- [ ] **Termux Health Check & Permission**: Verify Workspace tab detects `com.termux`, requests `com.termux.permission.RUN_COMMAND`, and shows the copyable `allow-external-apps=true` setup snippet if disabled.
- [ ] **Git Clone & Local Commit**: Clone a test repo into `~/cinchrt-workspaces/<slug>` (both public/SSH and optional Keystore HTTPS PAT), inspect porcelain status/diff, switch branches, and create a local commit.
- [ ] **SAF Folder Access (incl. Termux `DocumentsProvider`)**: Open a local folder via `OpenDocumentTree`, browse files, run `search_files`, and test `apply_patch` (`dryRun` preview + apply).
- [ ] **Termux Test Runner & Truncation**: Execute a real test/build command in Termux and verify `stdout`/`stderr`/exit code capture and truncation indicators for >100 KB outputs.

## 6. Kaizen Lessons & Promotion Proposal

- **Raw Lessons File**: `factory/lessons/raw/RUN-20261126-003.jsonl` (`16` raw lessons captured in this run; `23` total across raw ledger including pending `RUN-20261126-002.jsonl`).
- **Triggered Retro Proposal (Retro Gate — Pending Human Approval)**:
  - `factory/proposals/retro-RUN-20261126-003.md` (`5` qualifying patterns `P-01`–`P-05`: `ship_feature.py` `/**` glob normalization + `AGENTS.md` updates for Windows `KotlinCompileDaemon` `.tab` locks, NIO `walkFileTree` finite `maxDepth`, Termux POSIX symlink confinement, and SSH `userInfo` option-injection guard; combined rules budget with `002` is `2,770 / 20,000` tokens = `13.85%`, `PASS`).

## 7. Rollback Plan

If an issue surfaces post-merge:
1. Revert the merge commit or feature branch changes via `git revert`.
2. Clean build caches (`gradlew clean`) and re-run standard offline test verification from `AGENTS.md`.

## 8. Gate 2 Approval Checklist

- [x] Diff & changelog reviewed (zero new Maven dependencies; pure-Kotlin KMP workspace & tool implementation)
- [x] Acceptance criteria (`AC-1`–`AC-8`) & verification receipts verified (`197/197` tests passing, lint/build green)
- [x] Adversarial review & QA verdicts approved (`0` blocking defects)
- [ ] **Pending Human Gate 2 Approval**: Explicit human sign-off required to commit `factory/RUN-20261126-003`, push branch, and open PR (`gh pr create`).
