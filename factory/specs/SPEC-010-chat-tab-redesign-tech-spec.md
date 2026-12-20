# Technical Spec: SPEC-010 — Chat Tab Redesign

- **Linked PRD**: [SPEC-010-chat-tab-redesign.md](SPEC-010-chat-tab-redesign.md)
- **Design System**: [DESIGN.md](../../DESIGN.md)
- **Target Project**: `.`
- **Stack Profile**: Kotlin Multiplatform (`:shared`, `:jvm-services`, `:composeApp`, `:androidApp`, `:desktopApp`), Gradle 9.3.1, Compose Multiplatform 1.10.3, Material 3, JDK 17 (shared/compose/android) & JDK 21 (desktop), Robolectric 4.16 (`@Config(sdk = [34])`)

## 1. Architecture Overview

```mermaid
flowchart TD
    App["CinchRtApp.kt (hides global top bar only for CHAT)"] --> Chat["ChatScreen.kt"]
    Chat --> Toolbar["ChatSlimToolbar (44.dp: Workspace + Online + Telemetry + Clear + Settings)"]
    Chat --> Gpu["GpuAcceleratorSetupBanner (actionable states only: !Ready && !NotApplicable)"]
    Chat --> Banners["Fallback / SessionTrust / Status / Error banners"]
    Chat --> Stream["ChatMessagesPane (EmptyState w/ Load CTA + ChatTurnBubble)"]
    Chat --> Dock["ChatComposerDock (Input + Model Pill + Quick Chips + Send/Stop)"]
    Chat -->|"isExpanded && inspectorOpen"| Drawer["Right Inspector Drawer (300.dp)"]
    Chat -->|"!isExpanded && sheetOpen"| Sheet["ModalBottomSheet (overlay)"]
    Drawer --> Controls["ChatRuntimeControlsBody (3 grouped sections)"]
    Sheet --> Controls
```

## 2. Interfaces, Data Models & Contracts

### 2.1 Zero ViewModel/Shared Module Breaking Changes
`ChatViewModel` and `ChatScreenUiState` remain binary- and source-compatible with existing callers. One small UI-local helper is sufficient:
- `private fun formatShortModelName(displayName: String, maxLength: Int = 20): String` — trims long filenames/hashes cleanly for the compact composer pill without mutating `InstalledModelRecord`.
- `private fun formatCompactTelemetry(telemetry: GenerationTelemetry?, activeBackend: HardwareBackend?, isExpandedToolbar: Boolean): String` — formats `GPU · 844ms · 44.2 t/s · 156 MB` (full) or `844ms · 44 t/s` (condensed when inspector narrows toolbar) or `Idle` placeholder.

### 2.2 Component & `testTag` Contracts

| Component | File | Key `testTag`s | Notes |
| :--- | :--- | :--- | :--- |
| Shell top-bar guard | `composeApp/.../navigation/CinchRtApp.kt` | `shell_expanded`, `shell_compact` | Omit `Scaffold.topBar` when `currentDestination == CinchRtDestination.CHAT`; keep unchanged for Models/Benchmark/Workspace |
| Slim toolbar | `composeApp/.../chat/ChatScreen.kt` | `chat_slim_toolbar`, `chat_workspace_badge`, `chat_connectivity_badge`, `chat_telemetry_banner`, `chat_clear_button`, `chat_toggle_config_button` | `BoxWithConstraints` hides brand prefix / `Online` text / extra telemetry when width `< 640.dp` so Workspace name stays visible; `48.dp` height matches M3 touch targets |
| Right inspector (`isExpanded`) | `composeApp/.../chat/ChatScreen.kt` | `chat_runtime_inspector` | `300.dp` fixed width, `verticalScroll`, `1.dp` left `HorizontalDivider` / `VerticalDivider`, closed by default (`rememberSaveable { mutableStateOf(false) }`) |
| Modal bottom sheet (`!isExpanded`) | `composeApp/.../chat/ChatScreen.kt` | `chat_runtime_sheet` | Material 3 `ModalBottomSheet(onDismissRequest = { configOpen = false })` with `rememberModalBottomSheetState(skipPartiallyExpanded = false)` and scrollable content; **never** compresses underlying `Column` |
| Composer dock | `composeApp/.../chat/ChatScreen.kt` | `chat_composer_input`, `chat_model_pill`, `chat_agent_chip`, `chat_hitl_chip`, `chat_think_chip`, `chat_send_button`, `chat_stop_button` | Outer `Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 2.dp, border = ...)`; chip row uses `horizontalScroll` on compact so `Send`/`Stop` stays anchored and unclipped |
| Empty state CTA | `composeApp/.../chat/ChatScreen.kt` | `chat_empty_load_model_button` | Shown when `messages.isEmpty() && loadedModelId == null && selectedModel != null` |
| Runtime controls body | `composeApp/.../chat/ChatScreen.kt` | `chat_load_model_button`, `chat_agent_mode_switch`, `chat_hitl_mode_*`, `chat_web_search_key_button`, `chat_open_tools_button`, `chat_thinking_toggle`, `chat_thinking_budget_slider`, `chat_thinking_budget_preset_*` | Reuses existing `ChatRuntimeCallbacks` unchanged; grouped into `MODEL & BACKEND`, `AGENT & SAFETY`, `REASONING & SAMPLING` |
| Actionable GPU banner | `composeApp/.../chat/ChatScreen.kt` | `gpu_dxc_setup_banner` | Guard: `uiState.gpuSetupState !is GpuAcceleratorSetupState.NotApplicable && uiState.gpuSetupState !is GpuAcceleratorSetupState.Ready` |

### 2.3 `ChatScreen.kt` Refactoring Note (Maintainability)
To keep diffs focused and avoid a single bloated file, builders may split new pure UI composables cleanly into `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/` (e.g., `ChatToolbarAndComposer.kt`, `ChatRuntimeInspector.kt`) while keeping `ChatScreen` as the public entry point in the exact same package (`com.cinchrt.app.ui.chat`).

### 2.4 Robolectric & Compose Desktop Guardrails (from `AGENTS.md`)
- Use `@Config(sdk = [34])` for all Robolectric tests.
- Do **not** test `AlertDialog` with `OutlinedTextField` under `w412dp-h915dp` (OOM); keep dialog tests under `w840dp-h900dp`.
- For `ModalBottomSheet` in Robolectric tests, drain `shadowOf(Looper.getMainLooper()).idle()` after clicking `chat_toggle_config_button` / `chat_model_pill` before asserting on `chat_runtime_sheet` controls.
- Keep `.testTag(...)` on `OutlinedTextField` / `BasicTextField` outer modifiers and verify `chat_send_button` / `chat_composer_input` bounds remain intact (`height >= 36.dp`, `width > 0.dp`).

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Chat shell top-bar toggle & redesigned `ChatScreen` components (slim toolbar, composer dock, right inspector, modal bottom sheet, actionable GPU banner, refined message stream) | `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/navigation/CinchRtApp.kt`, `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/ChatScreen.kt`, `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/ChatToolbarAndComposer.kt`, `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/ChatRuntimeInspector.kt` | — |
| 2 | `T-02` | Update Android Robolectric UI tests & add compact sheet / inspector / GPU-ready-hidden regression tests | `androidApp/src/test/kotlin/com/cinchrt/app/ui/AdaptiveAppNavigationTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/ChatAndBenchmarkUiTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/chat/AgenticChatFlowUiTest.kt` | `T-01` |
| 2 | `T-03` | Update Compose Desktop & Desktop App UI tests + add expanded inspector toggle & actionable GPU banner tests | `composeApp/src/desktopTest/kotlin/com/cinchrt/app/ui/ComposeAppDesktopUiTest.kt`, `desktopApp/src/test/kotlin/com/cinchrt/desktop/ui/DesktopAppUiTest.kt` | `T-01` |

*Note: `T-02` and `T-03` own completely disjoint test files and can run in parallel after `T-01`.*

## 4. Verification & Test Strategy

- **Offline full verification suite (Windows, from `AGENTS.md`)**:
  ```powershell
  $gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
  $env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
  $env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
  $env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
  $skikoDir = (Join-Path $env:TEMP "cinchrt-skiko") -replace "\\", "/"
  New-Item -ItemType Directory -Force -Path $skikoDir | Out-Null
  $env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7 -Dskiko.data.path=$skikoDir"
  & $gradleBat :shared:jvmTest --rerun :jvm-services:test --rerun :composeApp:desktopTest --rerun :desktopApp:test --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --max-workers=1 --no-daemon --offline
  ```
- **Visual verification (post-build):** Launch rebuilt `:desktopApp:run` (or packaged app) at `1280×840` and `440×880`, capture collapsed + expanded screenshots, and verify composer stays unclipped and `Workspace` breadcrumb remains visible with inspector open.
- **AC Traceability**:
  - `AC-1` → File existence & lint review of `DESIGN.md`.
  - `AC-2` → `AdaptiveAppNavigationTest` + `ComposeAppDesktopUiTest` verifying `chat_slim_toolbar`, `chat_workspace_badge`, `chat_connectivity_badge`, `chat_telemetry_banner`, and top bar still shown on Models/Benchmark/Workspace.
  - `AC-3` → `DesktopAppUiTest` & `ComposeAppDesktopUiTest` verifying inspector closed by default and toggled by both `chat_toggle_config_button` and `chat_model_pill`.
  - `AC-4` → `AgenticChatFlowUiTest` (compact) opening `chat_runtime_sheet`, toggling Agent/HITL/Thinking controls, dismissing, and asserting `chat_composer_input` / `chat_send_button` remain displayed and unclipped.
  - `AC-5` → Compact + expanded bounds assertions for `chat_model_pill`, quick chips, `chat_composer_input`, `chat_send_button` / `chat_stop_button`.
  - `AC-6` → `AgenticChatFlowUiTest` & `ChatAndBenchmarkUiTest` exercising all runtime controls through the inspector/sheet.
  - `AC-7` → `DesktopAppUiTest` asserting `gpu_dxc_setup_banner` shown on `Missing`/`Downloading`/`Error` on Chat and absent on `Ready` on Chat (still present on `Models`).
  - `AC-8` → `AgenticChatFlowUiTest` verifying `chat_session_trust_banner` + `Revoke` visible while inspector/sheet is closed.
  - `AC-9` → New test in `ChatAndBenchmarkUiTest` or `DesktopAppUiTest` clicking `chat_empty_load_model_button` without opening settings.
  - `AC-10` → Full offline Gradle command above exits `0` + `verification-passed.json`.

## 5. Risks & Rollback Plan

- **Risk 1 — Robolectric `ModalBottomSheet` focus/window timing:** Material 3 `ModalBottomSheet` opens a separate dialog window in Robolectric, which can require explicit `mainClock` / Looper draining before querying sheet nodes. *Mitigation:* Use `onNodeWithTag(..., useUnmergedTree = false)` after `idle()` and avoid `w412dp` + `AlertDialog(OutlinedTextField)` combinations.
- **Risk 2 — Narrow desktop toolbar crowding:** When `1280×840` shrinks toward `840dp` with the `300dp` inspector open, remaining chat width is `~460dp`. *Mitigation:* `BoxWithConstraints` threshold (`< 640.dp`) switches breadcrumb and telemetry into condensed mode automatically.
- **Risk 3 — Broken existing tests expecting always-open sidebar:** *Mitigation:* `T-02` and `T-03` explicitly update tests to open `chat_toggle_config_button` / `chat_model_pill` (or use `chat_empty_load_model_button`) rather than bypassing real UX.
- **Rollback Plan:** All changes are isolated to `:composeApp` Chat/shell UI and corresponding UI tests with zero persistence, network, or ViewModel schema changes; reverting the PR restores the prior layout cleanly.
