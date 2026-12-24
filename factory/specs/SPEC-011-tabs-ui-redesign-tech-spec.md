# Technical Spec: SPEC-011 — Models, Benchmark, and Workspace Tabs Redesign

- **Linked PRD**: [SPEC-011-tabs-ui-redesign.md](SPEC-011-tabs-ui-redesign.md)
- **Design System**: [DESIGN.md](../../DESIGN.md)
- **Target Project**: `.`
- **Stack Profile**: Kotlin Multiplatform (`:shared`, `:jvm-services`, `:composeApp`, `:androidApp`, `:desktopApp`), Gradle 9.3.1, Compose Multiplatform 1.10.3, Material 3, JDK 17 (shared/compose/android) & JDK 21 (desktop), Robolectric 4.16 (`@Config(sdk = [34])`)

## 1. Architecture Overview

```mermaid
flowchart TD
    App["CinchRtApp.kt (no global CenterAlignedTopAppBar)"] --> Models["ModelsScreen.kt"]
    App --> Bench["BenchmarkScreen.kt"]
    App --> Ws["WorkspaceScreen.kt"]

    Models --> MBar["ModelsSlimToolbar (48.dp)"]
    Models --> MSingle["Single-column LazyColumn (GPU Banner + Installed + Catalog)"]

    Bench --> BBar["BenchmarkSlimToolbar (48.dp + Controls toggle)"]
    Bench --> BResults["Full-width Results & KPI Grid (friendly model names)"]
    Bench -->|"isExpanded && controlsOpen"| BDrawer["Right Controls Drawer (300.dp, closed by default)"]
    Bench -->|"!isExpanded && controlsOpen"| BSheet["ModalBottomSheet (overlay)"]

    Ws --> WBar["WorkspaceSlimToolbar (48.dp + Workspace Pill + Manage button)"]
    Ws --> WTabs["Sub-tabs (Files / Editor / Git / Terminal) directly below toolbar"]
    Ws -->|"manageOpen"| WSheet["ModalBottomSheet (Setup / Termux / Clone / Folder / Git PAT)"]
```

## 2. Interfaces, Data Models & Contracts

### 2.1 Zero ViewModel/Shared Module Breaking Changes
All three ViewModels (`ModelsViewModel`, `BenchmarkViewModel`, `WorkspaceViewModel`) remain source- and binary-compatible. Small UI-local helpers handle formatting:
- `BenchmarkScreen`: `private fun resolveModelDisplayName(modelId: String, installedModels: List<InstalledModelRecord>): String` — returns `installedModels.firstOrNull { it.id == modelId }?.displayName ?: modelId`.
- `ModelsScreen`: concise monospace formatter for RAM/storage readout in `models_slim_toolbar`.

### 2.2 Component & `testTag` Contracts

| Screen | Component | Key `testTag`s | Notes |
| :--- | :--- | :--- | :--- |
| Shell | `CinchRtApp.kt` | `shell_expanded`, `shell_compact` | Remove `Scaffold.topBar` `CenterAlignedTopAppBar` on all 4 destinations |
| Models | `ModelsSlimToolbar` | `models_slim_toolbar` | `48.dp` height, breadcrumb + monospace RAM/storage + `Import`, `HF Token`, `Clean Partials` icon/compact actions |
| Models | Single-column body | `models_expanded_layout`, `gpu_dxc_setup_banner` | Centered readable width or clean full-width `LazyColumn`; keeps `gpu_dxc_setup_banner` visible including `Ready` state; single compatibility/status badge per catalog card |
| Benchmark | `BenchmarkSlimToolbar` | `benchmark_slim_toolbar`, `benchmark_toggle_controls_button` | `48.dp` height, breadcrumb + monospace run summary + controls toggle |
| Benchmark | Controls drawer / sheet | `benchmark_controls_drawer`, `benchmark_controls_sheet` | `300.dp` right drawer on `isExpanded` (**closed by default**); `ModalBottomSheet` on `!isExpanded`; reuses existing runner control composables |
| Benchmark | KPI grid & friendly names | `benchmark_expanded_layout`, `benchmark_kpi_grid` | Resolves `displayName` via `uiState.installedModels`; `FontFamily.Monospace` numerals for TTFT/Prefill/Decode/RAM |
| Workspace | `WorkspaceSlimToolbar` | `workspace_slim_toolbar`, `workspace_selector_pill`, `workspace_manage_button` | `48.dp` height, active workspace dropdown pill + manage button + refresh/tools actions |
| Workspace | Manage sheet | `workspace_manage_sheet` | `ModalBottomSheet` housing Termux setup, Clone, Open Folder, Link Folder, Git PAT controls; keeps sub-tabs immediately below toolbar |

### 2.3 Maintainability
To keep diffs clean and avoid bloating large files (especially `WorkspaceScreen.kt` at 2,073 lines), new slim toolbar and drawer/sheet composables may be placed alongside their screen files in `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/{models,benchmark,workspace}/` while keeping the public screen entry points in the exact same packages.

### 2.4 Robolectric & Compose Desktop Guardrails (from `AGENTS.md`)
- Pin all Robolectric tests to `@Config(sdk = [34])`.
- Never open `AlertDialog` with `OutlinedTextField` under `w412dp-h915dp` (OOM); keep dialog tests under `w840dp-h900dp`.
- Drain `shadowOf(Looper.getMainLooper()).idle()` after toggling `ModalBottomSheet` before asserting on sheet controls.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Remove global `CenterAlignedTopAppBar` & redesign `ModelsScreen` (slim toolbar, single-column layout, card density) | `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/navigation/CinchRtApp.kt`, `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/models/ModelsScreen.kt` | — |
| 1 | `T-02` | Redesign `BenchmarkScreen` (slim toolbar, collapsible right controls drawer / compact modal bottom sheet, friendly model names, KPI grid) | `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/benchmark/BenchmarkScreen.kt` | — |
| 1 | `T-03` | Redesign `WorkspaceScreen` (slim toolbar w/ workspace pill, manage modal bottom sheet, clean `"New File"` label) | `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/workspace/WorkspaceScreen.kt` | — |
| 2 | `T-04` | Update Android Robolectric UI tests & add regression tests for AC-1..AC-7 | `androidApp/src/test/kotlin/com/cinchrt/app/ui/AdaptiveAppNavigationTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/ChatAndBenchmarkUiTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/benchmark/BenchmarkHighRamTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/benchmark/BenchmarkScreenSafRecreationTest.kt` | `T-01`, `T-02`, `T-03` |
| 2 | `T-05` | Update Compose Desktop & Desktop App UI tests + add expanded/compact regression checks | `composeApp/src/desktopTest/kotlin/com/cinchrt/app/ui/ComposeAppDesktopUiTest.kt`, `desktopApp/src/test/kotlin/com/cinchrt/desktop/ui/DesktopAppUiTest.kt` | `T-01`, `T-02`, `T-03` |

*Note: All Wave 1 tasks (`T-01`, `T-02`, `T-03`) and Wave 2 tasks (`T-04`, `T-05`) have strictly disjoint `owned_paths`.*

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

## 5. Risks & Rollback Plan

- **Risk 1 — Existing UI tests expecting `CenterAlignedTopAppBar` title `"CinchRT • Models"` or always-visible Benchmark controls:** *Mitigation:* `T-04` and `T-05` update those assertions to target the new slim toolbars and open `benchmark_toggle_controls_button` / `workspace_manage_button`.
- **Risk 2 — Robolectric `ModalBottomSheet` timing:** *Mitigation:* Drain `shadowOf(Looper.getMainLooper()).idle()` before querying nodes inside `benchmark_controls_sheet` or `workspace_manage_sheet`.
- **Rollback Plan:** All changes are isolated to `:composeApp` UI screens, `CinchRtApp.kt`, and UI tests with zero persistence, network, or ViewModel schema changes.
