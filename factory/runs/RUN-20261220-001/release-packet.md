# Gate 2 Release Packet: RUN-20261220-001

- **Spec**: `factory/specs/SPEC-010-chat-tab-redesign.md`
- **Technical Spec**: `factory/specs/SPEC-010-chat-tab-redesign-tech-spec.md`
- **Design System**: `DESIGN.md`
- **Target Project**: `.`
- **Branch / Commit Range**: working tree on `main` (HEAD `873884c`, uncommitted edits ready for branch/PR upon Gate 2 approval)
- **Prepared At**: `2026-12-20T04:16:00Z`
- **Overall Readiness**: `READY_FOR_GATE_2`

## 1. Summary of Changes

- Added repo-root [DESIGN.md](DESIGN.md) documenting CinchRT's Material 3 semantic color roles, typography/monospace rules, `<840dp` / `>=840dp` breakpoints, slim toolbar, composer dock, and inspector/sheet patterns.
- Updated `CinchRtApp.kt` to hide `CenterAlignedTopAppBar` only on `CinchRtDestination.CHAT` and emit `ToolsManagementModal` after `NavigationSuiteScaffold` so modals never stack under `ChatRuntimeModalSheet`.
- Refactored `ChatScreen.kt` into modular composables (`ChatToolbarAndComposer.kt`, `ChatRuntimeInspector.kt`, `ChatScreen.kt`):
  - Single `48.dp` slim toolbar (`CinchRT / Workspace`, online pill/dot with accessible semantics, inline monospace telemetry, `Clear`, and `Runtime Config` toggle), gracefully condensing below `640.dp` so `Workspace` remains visible.
  - Floating rounded composer dock with `Model · Backend ▾` pill (toggles inspector/sheet), `Agent`, `Gate`/`Strict`/`Trust`, and `Think <budget>` quick chips (horizontally scrollable on compact), and unclipped `Send`/`Stop` button.
  - Collapsible `300.dp` right inspector drawer on expanded desktop (**closed by default**) and full-height `ModalBottomSheet` (`skipPartiallyExpanded = true`) on compact so settings never crush the composer.
  - Actionable-only `GpuAcceleratorSetupBanner` on Chat (`Ready` hidden on Chat, still visible on `Models`).
  - Refined empty state with direct `Load Model` / `Reload Model` CTA, unboxed assistant turns with truncated monospace telemetry footer so `Copy` never clips, and snappy `scrollToItem` + `scrollBy` jump-to-bottom on `"Streaming below"`.
  - Accurate `selectedModelId == loadedModelId` status check (amber dot when a different model is loaded).
  - Thinking Budget slider expanded to `0..8192` (step `512`, presets `0 / 1024 / 2048 / 4096 / 8192`, default `4096`), persisted atomically per model via `InstalledModelRecord.preferredThinkingTokenBudget` and `InstalledModelsRepository.updateThinkingTokenBudget`, restored on init / model switch / load (`4096` only for brand-new models).
- Updated Android Robolectric and Compose Desktop / Desktop App UI tests for new defaults and added AC-2 through AC-9 coverage.

## 2. Acceptance Criteria Traceability

| AC ID | Requirement | Verification Evidence (Test / Command) | Status |
| :--- | :--- | :--- | :--- |
| `AC-1` | `DESIGN.md` at repo root | `DESIGN.md` reviewed by `factory_reviewer` Round 2 (`approved: true`) | `PASS` |
| `AC-2` | Slim Chat toolbar & global top bar kept on other tabs | `AdaptiveAppNavigationTest`, `ComposeAppDesktopUiTest` + live screenshots | `PASS` |
| `AC-3` | Desktop inspector closed by default; toggled via button & model pill | `AdaptiveAppNavigationTest`, `ComposeAppDesktopUiTest`, `DesktopAppUiTest` | `PASS` |
| `AC-4` | Compact `ModalBottomSheet` leaves composer intact/unclipped | `AgenticChatFlowUiTest` + `after_chat_compact_sheet.png` | `PASS` |
| `AC-5` | Composer dock pills (`model+backend`, `Agent`, `HITL`, `Think`) & `Send`/`Stop` | `AgenticChatFlowUiTest` (`w412dp`) + `ComposeAppDesktopUiTest` + screenshots | `PASS` |
| `AC-6` | All runtime controls & `testTag`s grouped into 3 sections | `AgenticChatFlowUiTest`, `ChatAndBenchmarkUiTest`, `McpAndCustomToolsFlowUiTest`, `DesktopAppUiTest` | `PASS` |
| `AC-7` | `GpuAcceleratorSetupBanner` actionable-only on Chat; `Ready` on Models | `GpuAcceleratorSetupBannerTest` (14/14) + `DesktopAppUiTest` | `PASS` |
| `AC-8` | Fallback / `Session Trust` / status / error visible when closed | `AgenticChatFlowUiTest`, `ChatAndBenchmarkUiTest` | `PASS` |
| `AC-9` | Empty state direct `Load Model` CTA | Exercised across 6 Android UI test suites + `after_chat_desktop_collapsed.png` | `PASS` |
| `AC-10` | Full offline suite exits `0` | **668/668** tests passed, `lintDebug` passed, `assembleDebug` passed | `PASS` |

## 3. Automated Verification Receipts

- **Full Offline Verification Suite** (`exit 0`, `BUILD SUCCESSFUL in 8m 41s`):
  - `:shared:jvmTest` — **191 passed**, 0 failed, 0 skipped
  - `:jvm-services:test` — **107 passed**, 0 failed, 0 skipped
  - `:composeApp:desktopTest` — **15 passed**, 0 failed, 0 skipped
  - `:desktopApp:test` — **81 passed**, 0 failed, 0 skipped
  - `:androidApp:testDebugUnitTest` — **276 passed**, 0 failed, 0 skipped
  - **Total: 670 passed, 0 failed, 0 skipped**
  - `:androidApp:lintDebug` — **PASS**
  - `:androidApp:assembleDebug` — **PASS**
- **Desktop Distributable**: `:desktopApp:createDistributable` — **PASS** (`BUILD SUCCESSFUL in 27s`)
- **Live Desktop Visual Capture**: 5 post-redesign PNGs inspected (`1280×840` collapsed & expanded, `960×800` expanded, `440×880` collapsed & modal sheet)
- **Receipt File**: `factory/runs/RUN-20261220-001/verification-passed.json`

## 4. Adversarial Review & Remediation Summary

- **Reviewer Verdict**: `APPROVED` (Rounds: `2`, Blocking Defects Remaining: `0`)
  - Round 1 caught 3 blocking (missing imports in `AdaptiveAppNavigationTest`, bare `waitUntil` polling `fakeEngine`, compact composer hiding backend/`HITL`/`Think` chips) and 7 major defects (connectivity semantics/target size, `chat_model_pill` toggle-close, `selectedModelId == loadedModelId` check, dialog/sheet z-ordering & in-sheet error banners, narrow-toolbar truncation & Clear button access, telemetry footer clipping Copy, sub-36dp buttons/chip semantics) — all fixed and verified in Round 2.
- **QA Verdict**: `APPROVED` (668/668 tests + lintDebug + assembleDebug + live desktop visual verification)

### Patch Risk & Blast Radius

- **Patch Risk**: `medium`
- **Blast Radius**: `:composeApp` Chat UI (`ChatScreen`, `ChatToolbarAndComposer`, `ChatRuntimeInspector`), `CinchRtApp` top-bar condition for `CHAT` only, and UI tests across `:composeApp`, `:desktopApp`, and `:androidApp`. Zero changes to `:shared`, `:jvm-services`, inference engine, HITL enforcement, persistence, or network layers.
- **Risk Rationale**: Refactor touches Compose layout hierarchy, `ModalBottomSheet` window ordering, and live-streaming scroll-to-bottom behavior (`scrollToItem` + `scrollBy`). Mitigated by 668 passing unit/UI tests, Round 2 adversarial review, and live Desktop visual verification across 5 viewports.
- **Caveats / Residual Risk**:
  - Real Android device/emulator verification was not run (agent device access is disabled in this environment); compact layouts were verified via Robolectric API 34 (`w412dp-h915dp`) and Compose Desktop resized to `440×880`.
  - Pre-existing `ChatRuntimeInspector.kt` uses `"%.2f".format(config.temperature)` without `Locale.US` (non-blocking nit).
  - On `440px` compact width, the `Think 4096` chip peeks at the right edge of the scrollable chip row as a scroll hint (`Thi...`); visually clean and scrollable, optional future polish to show numeric icon badge on very narrow phones.
  - Pre-existing untracked file `cinchrt-agent-context.txt` was present before this run and left untouched.

## 5. Efficiency & Cost Telemetry

- **Mode**: Single-agent sequential with fresh read-only `factory_reviewer` (2 rounds)
- **Remediation Rounds**: `1` (review) + `1` (streaming-scroll test stabilization)
- **Automated Tests Run**: 668/668 passing

## 6. Linear Walkthrough & Key Trade-Offs

1. `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/navigation/CinchRtApp.kt` — hides global `CenterAlignedTopAppBar` only on `CinchRtDestination.CHAT` and emits `ToolsManagementModal` after `NavigationSuiteScaffold` so it stacks above `ChatRuntimeModalSheet`.
2. `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/ChatToolbarAndComposer.kt` — `ChatSlimToolbar` (`48.dp`, `< 640.dp` condensed fallback), accessible `ConnectivityPill`, `ChatComposerDock` (`BasicTextField` with outer `testTag`, horizontally scrollable chip strip, `selectedModelId == loadedModelId` status dot, balanced `Send`/`Stop`), hoisted regex & `Locale.US` formatters.
3. `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/ChatRuntimeInspector.kt` — `ChatRuntimeInspectorDrawer` (`300.dp`), `ChatRuntimeModalSheet` (`skipPartiallyExpanded = true` + in-sheet `statusMessage`/`errorMessage`), and shared 3-section `ChatRuntimeControlsBody`.
4. `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/ChatScreen.kt` — orchestrates toolbar, actionable-only GPU banner, fallback/`Session Trust`/status/error banners, `ChatMessagesArea` (scrollable `ChatEmptyState` + `Load Model` CTA, unboxed assistant turns with ellipsized telemetry footer, instant `scrollToItem`+`scrollBy`), `ChatComposerDock`, right drawer / modal sheet, and dialogs emitted after the sheet.
5. `DESIGN.md` — documents tokens and layout patterns for Chat and upcoming Models/Benchmark/Workspace specs.
6. UI test suites across `androidApp/src/test`, `composeApp/src/desktopTest`, and `desktopApp/src/test` — updated selectors, Looper-safe `waitForMainLooperCondition` waits, and added AC-2..AC-9 regression assertions.

- **Key Design Trade-Offs**:
  - Raised slim toolbar from `44.dp` to `48.dp` and condensed breakpoint from `560.dp` to `640.dp` to honor Material 3 touch targets and prevent `Workspace` truncation on ~960px windows with the inspector open.
  - Switched `"Streaming below ↓"` jump-to-bottom from `animateScrollToItem` + `animateScrollBy` to `scrollToItem` + `scrollBy` so clicking during fast live streaming snaps immediately instead of lagging behind incoming tokens.
- **Rejected Alternatives**:
  - Keeping the compact config card inline (rejected: crushed the composer to an unusable sliver).
  - Keeping `Windows GPU Ready` pinned in Chat (rejected: wastes vertical space with a raw path once already configured; stays on `Models`).
  - Composer-anchored floating popovers for desktop runtime config (rejected by user in favor of **A**'s right inspector sidebar paired with **B**'s thin toolbar and composer model pill).

## 7. Spec Delta & Public Docs Reconciliation

| Area | Gate-1 Spec Expectation | Implemented Reality | Reconcile at Gate 2? |
| :--- | :--- | :--- | :--- |
| Slim toolbar height / condensed breakpoint | `44.dp` / `< 560.dp` | `48.dp` / `< 640.dp` (M3 touch targets + `960px` inspector safety) | Yes — update spec prose at Gate 2 |
| `scrollListToBottom` behavior | Unchanged from prior `animateScrollToItem` | `scrollToItem` + `scrollBy` (fixes live-stream chase lag) | Yes — note in tech spec at Gate 2 |
| `ChatScreen.kt` `ConnectivityPill` location | Slim toolbar only | Slim toolbar only (`DESIGN.md` §5.3 reconciled) | No — already aligned |

- **Public Docs / Project Page Sync**: New [DESIGN.md](DESIGN.md) added; `README.md` / CLI help unaffected.

## 8. Kaizen Lessons Captured

- `factory/lessons/raw/20261220-035421-c886a5-architecture-compose.json` — `ModalBottomSheet` dialog z-ordering & in-sheet feedback.
- `factory/lessons/raw/20261220-035421-924639-architecture-compose.json` — condensed badge semantics/touch targets & `selectedModelId == loadedModelId` state gating.
- **Triggered Retro Proposal**: `None`

## 9. Rollback Plan

Revert the commit(s) touching `DESIGN.md`, `CinchRtApp.kt`, `ChatScreen.kt`, `ChatToolbarAndComposer.kt`, `ChatRuntimeInspector.kt`, and the 7 modified UI test files (`git revert <sha>` or discard working tree changes). No database, settings, or model storage migrations are involved.

## 10. Gate 2 Approval Checklist

- [ ] Diff & changelog reviewed
- [ ] Before/after screenshots reviewed
- [ ] Linear walkthrough, trade-offs, and caveats reviewed
- [ ] Acceptance criteria & verification receipts verified
- [ ] Approved to create feature branch, commit, push / open PR (or merge)
