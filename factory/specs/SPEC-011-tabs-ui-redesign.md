# SPEC-011: Models, Benchmark, and Workspace Tabs Redesign

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-12-23`
- **Track**: feature
- **Linked Design System**: [DESIGN.md](../../DESIGN.md)
- **Linked Technical Spec**: [SPEC-011-tabs-ui-redesign-tech-spec.md](SPEC-011-tabs-ui-redesign-tech-spec.md)

## 1. Problem Statement

Following `SPEC-010` (which redesigned the **Chat** tab with a unified `48.dp` slim toolbar, collapsible right-side inspector on Desktop, modal bottom sheet on Compact, and calmer monospace telemetry), the remaining three tabs (**Models**, **Benchmark**, and **Workspace**) still carry the older shell chrome and layout defects noted in `DESIGN.md`:

1. **Inconsistent top chrome:** `CinchRtApp` still renders `CenterAlignedTopAppBar` (`CinchRT • Models/Benchmark/Workspace`) only on those three tabs, duplicating vertical chrome and diverging from Chat's `48.dp` slim toolbar.
2. **Models tab density & split sidebar:** On expanded Desktop (`>= 840.dp`), Models keeps a permanent `weight(0.42f)` left sidebar alongside the catalog. Cards stack multiple badges, crowding scannability.
3. **Benchmark tab wastes width & shows raw IDs:** Benchmark keeps a permanent `weight(0.42f)` left runner controls card even when comparing results, and displays raw `imported_1796...` model IDs instead of friendly model display names in key report/history views.
4. **Workspace compact layout pushes sub-tabs below the fold:** Workspace renders heavy stacked setup/switcher cards above its sub-tabs (`Files`, `Editor`, `Git`, `Terminal`), pushing primary editing and browsing controls down on compact (`< 840.dp`) viewports.

## 2. Target Users & Context

- **Users:** CinchRT developers managing local `.litertlm` models, running hardware benchmarks, and browsing/editing/committing in workspaces across **Windows/macOS/Linux Desktop** (`>= 840.dp` expanded) and **Android phones/tablets** (`< 840.dp` compact and `>= 840.dp` expanded).
- **Constraints:**
  - All UI lives in `:composeApp` (`jvmAndAndroidMain`) using shared Material 3 `colorScheme` roles from `Theme.kt` and tokens in `DESIGN.md`.
  - Existing domain logic, ViewModel contracts (`ModelsViewModel`, `BenchmarkViewModel`, `WorkspaceViewModel`), SAF/Desktop file pickers, HITL/Termux/Git security boundaries, and secret redaction remain unchanged.
  - Existing `testTag` identifiers are preserved or mapped cleanly with targeted test updates for changed default visibility (e.g., Benchmark runner drawer closed by default, Workspace setup/manage sheet closed by default).

## 3. Scope

### In Scope

1. **Unified `48.dp` Slim Toolbar Across All 4 Tabs (`CinchRtApp.kt`):**
   - Remove the global `CenterAlignedTopAppBar` from `CinchRtApp` entirely so all four destinations (`Models`, `Chat`, `Benchmark`, `Workspace`) own their own `48.dp` slim toolbar per `DESIGN.md` §5.1.
   - Use hairline `1.dp` `outlineVariant` dividers and quiet typography matching `ChatSlimToolbar`.
2. **Models Tab Redesign (`ModelsScreen.kt`):**
   - Add a `48.dp` slim toolbar (`models_slim_toolbar`) showing section breadcrumb (`CinchRT / Models`), inline RAM/storage summary in monospace, and compact icon/action buttons (`Import`, `HF Token`, `Clean Partials`).
   - Switch expanded Desktop (`>= 840.dp`) from the split `0.42f` left sidebar to a **single-column content-first layout** (max readable width centered or clean full-width catalog grid/sections: Windows DXC `GpuAcceleratorSetupBanner` kept visible here including `Ready` state, `Installed Models`, and `Catalog`).
   - Tighten catalog card density: single primary compatibility/status badge per card, clear metadata line (size + RAM estimate in monospace), and clean action alignment (`Download` / `Load` / `Open in Chat` / `Export` / `Delete`).
3. **Benchmark Tab Redesign (`BenchmarkScreen.kt`):**
   - Add a `48.dp` slim toolbar (`benchmark_slim_toolbar`) showing section breadcrumb (`CinchRT / Benchmark`), inline active/latest run summary in monospace (`Idle` or `<Backend> · <TTFT> · <t/s>`), and a runner controls toggle (`benchmark_toggle_controls_button`).
   - On expanded Desktop (`>= 840.dp`), replace the permanent `weight(0.42f)` left controls card with a **collapsible `300.dp` right-side controls drawer** (`benchmark_controls_drawer`), **closed by default** so results and comparison views get full width.
   - On compact (`< 840.dp`), open runner controls in a Material 3 `ModalBottomSheet` (`benchmark_controls_sheet`) so configuring a run never crushes results.
   - Resolve friendly model display names (falling back gracefully to `report.modelId` when a model is uninstalled) instead of showing raw `imported_1796...` IDs in report cards, history rows, and comparison headers.
   - Present benchmark metrics in a calm KPI grid hierarchy using `FontFamily.Monospace` numerals per `DESIGN.md` §3.
4. **Workspace Tab Redesign (`WorkspaceScreen.kt`):**
   - Add a `48.dp` slim toolbar (`workspace_slim_toolbar`) featuring an active **workspace dropdown pill** (`workspace_selector_pill`), quick `Manage / Setup` button (`workspace_manage_button`), and `Tools` / refresh icon actions.
   - Move Workspace Setup / Termux Readiness / Clone / Open Folder / Git PAT controls out of the permanent header stack into a **`ModalBottomSheet`** (compact) / **collapsible sheet or drawer** (expanded) triggered by `workspace_manage_button`, so inspector sub-tabs (`WorkspaceInspectorTab`: `FILES_AND_SEARCH`, `EDITOR`, `PATCH_TOOL`, `TERMUX_RUNNER`) always sit immediately below the slim toolbar above the fold.
   - Preserve the clean `New File` button label (icon + single `"New File"` text, never duplicate `+ + New File`).
5. **Automated Test Updates & New Regression Tests:**
   - Update affected Android Robolectric and Compose Desktop / Desktop App UI tests to interact with the new slim toolbars, Benchmark collapsible drawer / bottom sheet, and Workspace manage sheet.
   - Add regression tests verifying: global `CenterAlignedTopAppBar` absent on all 4 tabs; Benchmark drawer closed by default on expanded and friendly model display names rendered; Workspace sub-tabs sit directly below slim toolbar and manage sheet opens cleanly without clipping.

### Public Docs & Project Page Impact
- `None — internal UI alignment to existing DESIGN.md` (no changes required to `README.md`, `DESIGN.md`, CLI help, or release workflows).

### Roadmap Alignment Check
- **Roadmap File**: `factory/knowledge/ROADMAP.md` *(does not currently exist in this repository)*
- **Matches Existing Roadmap Item?**: `Yes` *(directly implements `DESIGN.md` §6 "Future Tab Alignment Roadmap" items 1–3 following `SPEC-010`)*
- **Classification**: `roadmap_feature`
- **Roadmap Spec Number Adjustment**: `None` *(next sequential spec after `SPEC-010`)*

### Non-Goals (Explicitly Out of Scope)
- Re-designing `ChatScreen` (completed in `SPEC-010`).
- Changing `Theme.kt` color palette or bundling custom webfonts.
- Altering inference engine, download manager, benchmark runner, Termux bridge, Git, or editor business logic / ViewModel schemas.
- Changing Android/Desktop packaging or CI release workflows.

## 4. Functional Requirements & User Stories

1. As a **CinchRT user switching tabs**, I want every tab (`Models`, `Chat`, `Benchmark`, `Workspace`) to share the exact same `48.dp` slim toolbar aesthetic so navigation feels cohesive without stacked top bars.
2. As a **desktop user on Models**, I want a clean single-column catalog with dense, scannable cards (one primary badge per card) and Windows DXC GPU setup status right at home on the Models tab.
3. As a **user reviewing Benchmark results**, I want full viewport width for KPI grids and comparison charts with a collapsible runner controls drawer (desktop) / modal bottom sheet (compact), and friendly model names instead of raw `imported_...` IDs.
4. As a **mobile/compact user on Workspace**, I want my workspace selector in the slim toolbar and my sub-tabs (`Files`, `Editor`, `Git`, `Terminal`) immediately visible above the fold, with setup/manage controls tucked cleanly into a sheet.

## 5. Acceptance Criteria (Testable)

- **AC-1**: `CinchRtApp` removes `CenterAlignedTopAppBar` on all 4 destinations (`Models`, `Chat`, `Benchmark`, `Workspace`), and each redesigned screen renders its own `48.dp` slim toolbar (`models_slim_toolbar`, `benchmark_slim_toolbar`, `workspace_slim_toolbar`) using `DESIGN.md` semantic M3 roles and `1.dp` hairline dividers.
- **AC-2**: On **Models**, expanded Desktop (`>= 840.dp`) renders a single-column content-first layout (no permanent `weight(0.42f)` left sidebar); `models_slim_toolbar` surfaces RAM/storage summary and actions (`Import`, `HF Token`, `Clean Partials`); `gpu_dxc_setup_banner` remains visible on Models including in `Ready` state; catalog cards render at most one primary compatibility/status badge per card with monospace size/RAM metadata.
- **AC-3**: On **Benchmark**, expanded Desktop (`>= 840.dp`) renders results at full width with the runner controls drawer (`benchmark_controls_drawer`) **closed by default**, toggled by `benchmark_toggle_controls_button`; compact (`< 840.dp`) opens runner controls in a `ModalBottomSheet` (`benchmark_controls_sheet`) without compressing results.
- **AC-4**: On **Benchmark**, report cards, history rows, and comparison headers display friendly model names (via lookup against `uiState.installedModels`) rather than raw `imported_<timestamp>...` IDs whenever the model is known, falling back cleanly to `report.modelId` if uninstalled.
- **AC-5**: On **Benchmark**, primary run metrics (`TTFT`, `Prefill`, `Decode`, `RAM`) are rendered in a structured KPI grid using `FontFamily.Monospace`.
- **AC-6**: On **Workspace**, `workspace_slim_toolbar` renders the active workspace dropdown pill (`workspace_selector_pill`) and `workspace_manage_button`; clicking `workspace_manage_button` opens workspace setup/manage controls (Termux readiness, Clone, Open Folder, Git PAT, Link Folder) inside a modal bottom sheet (`workspace_manage_sheet`) so sub-tabs (`Files`, `Editor`, `Git`, `Terminal`) stay immediately below the toolbar above the fold on compact screens.
- **AC-7**: On **Workspace**, the file creation button displays a single icon + `"New File"` label (no duplicate `"+ + New File"`).
- **AC-8**: All existing ViewModel contracts, safety dialogs (`HighRamConfirmationDialog`, `HfTokenModalDialog`, `GitPatModalDialog`, `CloneRepositoryDialog`), SAF/Desktop file pickers, and secret redaction boundaries remain intact.
- **AC-9**: Full offline verification suite passes across `:shared`, `:jvm-services`, `:composeApp`, `:desktopApp`, and `:androidApp` (`testDebugUnitTest`, `lintDebug`, `assembleDebug`), including updated UI tests and new regression tests covering AC-1 through AC-7.

## 6. Security, Privacy & Operational Requirements

- **Secret Redaction Preserved:** `HfTokenModalDialog` and `GitPatModalDialog` masking and validation rules remain untouched.
- **Path & Git Confinement Preserved:** Moving workspace setup controls into a sheet must not alter `WorkspaceViewModel` confinement or Termux/Git validation.
- **Accessibility:** All icon-only slim toolbar buttons include descriptive `contentDescription` strings; pills and status dots maintain readable contrast in both Light and Dark themes.
- **Performance:** Collapsible drawer and modal bottom sheets only compose their full control bodies when open.

## 7. Open Questions & Decisions

- [x] **Remove `CenterAlignedTopAppBar` on all 4 tabs?** Resolved: Yes — every tab owns a unified `48.dp` slim toolbar.
- [x] **Expanded Desktop layout for Models & Benchmark?** Resolved: Single-column Models catalog + collapsible right controls drawer on Benchmark (closed by default).
- [x] **Compact Workspace layout?** Resolved: Slim toolbar with active workspace dropdown pill + modal bottom sheet for Workspace Setup/Manage (and keep clean `"New File"` label).

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-12-24T08:10:32Z`
- **Run ID**: `RUN-20261224-001`
