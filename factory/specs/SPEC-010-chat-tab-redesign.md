# SPEC-010: Chat Tab Redesign (Hybrid Thin Toolbar + Composer Model Dock + Collapsible Inspector)

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-12-19`
- **Track**: feature
- **Linked Design System**: [DESIGN.md](../../DESIGN.md)
- **Linked Technical Spec**: [SPEC-010-chat-tab-redesign-tech-spec.md](SPEC-010-chat-tab-redesign-tech-spec.md)

## 1. Problem Statement

Live inspection of the current CinchRT Chat tab on Desktop (`1280×840`) and Compact (`440×880`, matching Android phones) revealed four usability and visual-hierarchy defects:

1. **Compact expanded settings crush the composer:** Expanding the inline runtime config card (`heightIn(max = 360.dp)`) alongside the persistent `Windows GPU Ready` banner and `Backend: Idle` telemetry card squeezes `OutlinedTextField` down to a thin unusable sliver and clips the `Send` button blank.
2. **Desktop Chat wastes horizontal space:** The permanent left runtime sidebar (`weight(0.42f)`) consumes nearly half the viewport even when the user only wants to read and write messages.
3. **Stacked top chrome duplicates status:** The `CenterAlignedTopAppBar` (`CinchRT • Chat`), the permanent green `Windows GPU Ready` card (with a raw filesystem path wrapped mid-token), and the tall multi-row `LiveTelemetryBanner` consume excessive vertical height before the first message.
4. **Disconnected model context:** Users cannot see or switch their active model, backend, or key agent/thinking state directly from the composer where they write prompts.

## 2. Target Users & Context

- **Users:** CinchRT developers running local `.litertlm` coding chat and agentic tool loops on **Windows/macOS/Linux Desktop** (`>= 840dp` expanded layout) and **Android phones/tablets** (`< 840dp` compact and `>= 840dp` expanded layouts).
- **Constraints:**
  - All UI lives in `:composeApp` (`jvmAndAndroidMain`) using shared Material 3 `colorScheme` roles from `Theme.kt`.
  - Existing domain logic, `ChatViewModel` contracts, HITL safety overrides, secret redaction, and Android/Desktop platform hooks remain unchanged.
  - Existing `testTag` identifiers are preserved or mapped cleanly with targeted test updates for changed default visibility (e.g., inspector/sheet closed by default).

## 3. Scope

### In Scope
1. **Repo Design System Document (`DESIGN.md`):** Establish CinchRT's shared color, typography, spacing, breakpoint, slim-toolbar, composer-dock, and inspector/sheet conventions (already drafted at repo root).
2. **Slim Chat Toolbar (`48.dp`):**
   - Hide the redundant global `CenterAlignedTopAppBar` in `CinchRtApp` *only* when `currentDestination == CinchRtDestination.CHAT` (other tabs unchanged for this spec).
   - Render a single `48.dp` slim toolbar displaying: `CinchRT /` brand + active **Workspace** name + `Online`/`Offline` status badge/dot on the left; inline monospace telemetry (`GPU · 844ms · 44.2 t/s · 156 MB`, or `Idle` placeholder when unloaded/no telemetry), `Clear` chat icon action, and `Runtime Config` toggle button on the right.
   - Gracefully condense secondary segments (`CinchRT /`, `Online` text, extra telemetry tokens) below `640.dp` content width so the active Workspace name remains visible when the right inspector is open.
3. **Anchored Composer Dock with Model & Mode Pills:**
   - Replace the single bare `OutlinedTextField + Send` row with a clean rounded composer card containing:
     - Multi-line prompt input (`1..5` lines, placeholder `"Ask or run an agent task in <Workspace>…"`, or `"Ask a local coding question…"` when no workspace is selected).
     - Bottom action strip with leading **model pill** (`<ShortModelName> · <Backend> ▾` with status dot; tapping opens Runtime Config inspector/sheet), quick toggle/status pills (`Agent`, `Gate` / HITL mode indicator, `Think <budget>` when enabled), and trailing `Send` / `Stop` action button.
   - On compact widths, keep the chip strip horizontally scrollable on one line so `Send` / `Stop` never wraps or clips.
4. **Collapsible Right Inspector (Desktop Expanded) & Modal Bottom Sheet (Compact):**
   - **Desktop / Expanded (`>= 840.dp`):** Replace the permanent `weight(0.42f)` left card with a `300.dp` **right-side inspector drawer**, **closed by default** for maximum reading width, toggled by either the slim toolbar settings button or the composer model pill.
   - **Compact (`< 840.dp`):** Replace the inline expanding config card with a Material 3 `ModalBottomSheet` overlay so expanding settings **never** compresses or clips the composer or chat stream.
   - Group controls inside one shared `ChatRuntimeControlsBody` organized into three hairline-separated sections: `MODEL & BACKEND`, `AGENT & SAFETY`, and `REASONING & SAMPLING`. Keep compact inline sliders with right-aligned monospace values.
5. **Actionable-Only GPU Setup Banner on Chat:**
   - Show `GpuAcceleratorSetupBanner` in Chat **only** for actionable/in-progress states (`Missing`, `Downloading`, `Verifying`, `Extracting`, `Error`). Hide the redundant green `Ready` card on Chat (the `Ready` card stays visible on the `Models` tab).
6. **Cleaner Message Stream & Thinking Budget Persistence:**
   - Refine `ChatTurnBubble` and empty state visual hierarchy per `DESIGN.md`: compact right-aligned user bubble, unboxed clean left-aligned assistant stream (preserving `ThinkingTraceCard`, `ToolCallTimelineCard`, `InlineDiffCard`, `MarkdownMessageContent`, `Copy` action, and single-line monospace telemetry footer), centered empty state with direct `Load Model` button when a model is installed but unloaded, and instant `scrollToItem` + `scrollBy` jump-to-bottom on `"Streaming below"`.
   - Expand Thinking Budget slider to `0..8192` (step `512`, presets `0 / 1024 / 2048 / 4096 / 8192`, default `4096`) and persist user-selected thinking budget atomically per model via `InstalledModelRecord.preferredThinkingTokenBudget`.
7. **Automated Test Updates & New Regression Tests:**
   - Update existing Compose/Robolectric/Desktop UI tests to open the Runtime Config inspector/sheet where they interact with controls inside it.
   - Add dedicated tests covering: compact sheet open leaves composer bounds intact/unclipped; desktop inspector closed by default & toggles cleanly via both toolbar button and composer model pill; narrow-toolbar Workspace visibility; actionable-only GPU banner on Chat.

### Public Docs & Project Page Impact
- `DESIGN.md` (new repo-root design system document).
- No changes required to `README.md`, CLI help, or release workflows in this spec.

### Roadmap Alignment Check
- **Roadmap File**: `factory/knowledge/ROADMAP.md` *(does not currently exist in this repository)*
- **Matches Existing Roadmap Item?**: `No` *(post-SPEC-009 UI redesign series requested directly by user)*
- **Classification**: `roadmap_feature`
- **Roadmap Spec Number Adjustment**: `None` *(next sequential spec after `SPEC-009`)*

### Non-Goals (Explicitly Out of Scope)
- Redesigning the **Models**, **Benchmark**, or **Workspace** tabs (deferred to follow-up spec(s)).
- Redesigning `Theme.kt` color palette or introducing custom bundled webfonts.
- Altering inference engine behavior, `ChatViewModel` business logic, HITL approval policy semantics, or secret storage.
- Adding Figma/Canva assets or a desktop auto-updater.
- Changing Android/Desktop packaging or CI release workflows.

## 4. Functional Requirements & User Stories

1. As a **desktop user**, I want Chat to open with maximum conversation width, a slim single-line toolbar showing my Workspace and inline performance telemetry, and a collapsible right-side Runtime Config inspector so I can read code comfortably and tune parameters on demand.
2. As a **mobile/compact user**, I want tapping my model pill or the settings button to open a clean modal bottom sheet so my message composer and chat history are never squashed or clipped.
3. As a **user switching between models or agent modes**, I want my active model name, backend, Agent mode, HITL status, and thinking budget visible right in the composer dock so I never accidentally send a prompt with the wrong model or approval policy.
4. As a **Windows desktop user**, I want the DXC GPU setup banner to appear in Chat when action or recovery is needed (`Missing` / `Downloading` / `Error`), without cluttering Chat permanently once GPU acceleration is already `Ready`.
5. As a **user chatting with fallback or Session Trust active**, I want high-visibility warning banners (backend fallback indicator and `Session Trust` warning with `Revoke`) to remain immediately visible even when the Runtime Config inspector/sheet is closed.

## 5. Acceptance Criteria (Testable)

- **AC-1**: `DESIGN.md` exists at repository root defining semantic Material 3 color roles, typography/monospace rules, `< 840dp` / `>= 840dp` breakpoints, slim toolbar, composer dock, inspector/sheet patterns, and actionable-only Chat GPU banner rules.
- **AC-2**: On `CinchRtDestination.CHAT`, `CinchRtApp` hides the global `CenterAlignedTopAppBar` and `ChatScreen` renders a single slim toolbar (`testTag("chat_slim_toolbar")`) containing active Workspace context (`chat_workspace_badge`), connectivity badge/dot (`chat_connectivity_badge`), inline telemetry readout (`chat_telemetry_banner`), clear button (`chat_clear_button`), and runtime config toggle (`chat_toggle_config_button`). Other tabs (`Models`, `Benchmark`, `Workspace`) continue rendering `CenterAlignedTopAppBar`.
- **AC-3**: On **expanded** layouts (`>= 840.dp`), `chat_expanded_layout` displays the chat pane at full available width with the right-side Runtime Config inspector (`chat_runtime_inspector`) **collapsed by default**, and clicking either `chat_toggle_config_button` or the composer model pill (`chat_model_pill`) opens/closes the inspector cleanly.
- **AC-4**: On **compact** layouts (`< 840.dp`), clicking `chat_toggle_config_button` or `chat_model_pill` opens a `ModalBottomSheet` (`chat_runtime_sheet`) containing `ChatRuntimeControlsBody`; the underlying composer (`chat_composer_input` and `chat_send_button`/`chat_stop_button`) never gets clipped or reduced below normal single-line height before opening or after dismissing.
- **AC-5**: The composer dock renders `chat_composer_input`, `chat_model_pill` (showing short model display name, active/selected backend, and loaded status dot), compact quick-status chips (`Agent`, HITL mode, `Think` budget when enabled), and `chat_send_button` / `chat_stop_button` with non-zero readable bounds on both compact (`w412dp`) and expanded (`1280×840`) layouts.
- **AC-6**: Inside the shared `ChatRuntimeControlsBody`, all existing controls and `testTag`s remain functional and grouped under `MODEL & BACKEND`, `AGENT & SAFETY`, and `REASONING & SAMPLING` (`chat_load_model_button`, `chat_agent_mode_switch`, `chat_hitl_mode_*`, `chat_web_search_key_button`, `chat_open_tools_button`, `chat_thinking_toggle`, `chat_thinking_budget_slider`, `chat_thinking_budget_preset_*`, Temperature, Top-K, Max Output Tokens, Unload).
- **AC-7**: When `uiState.gpuSetupState` is `GpuAcceleratorSetupState.Ready` or `NotApplicable`, `gpu_dxc_setup_banner` is **not** rendered on `ChatScreen` (while remaining visible on `ModelsScreen` when `Ready`). When `gpuSetupState` is `Missing`, `Downloading`, `Verifying`, `Extracting`, or `Error`, `gpu_dxc_setup_banner` **is** rendered on `ChatScreen`.
- **AC-8**: Safety/status surfaces remain visible even when the inspector/sheet is closed: `chat_session_trust_banner` with `chat_session_trust_revoke_button`, backend fallback warning indicator inside the slim toolbar (or compact alert chip beneath it), `statusMessage`, and `errorMessage`.
- **AC-9**: When `uiState.messages` is empty and a model is installed but unloaded, the empty state renders a direct primary `Load Model` action (`chat_empty_load_model_button` or accessible action without forcing the user to open settings first).
- **AC-10**: Full offline verification suite passes across `:shared`, `:jvm-services`, `:composeApp`, `:desktopApp`, and `:androidApp` (`testDebugUnitTest`, `lintDebug`, `assembleDebug`), including updated UI tests and new regression tests covering AC-2 through AC-9.

## 6. Security, Privacy & Operational Requirements

- **HITL Safety Preserved:** Moving `Session Trust` / HITL controls into the collapsible inspector/sheet MUST NOT weaken `chat_session_trust_banner` visibility or the post-approval `dryRun` override boundary.
- **Secret Redaction Preserved:** `WebSearchApiKeyDialog` behavior and secret-redaction tests remain unchanged.
- **Performance & Memory:** No extra background coroutines or allocations in composition; `ModalBottomSheet` and right inspector only compose their full bodies while open.
- **Accessibility:** All icon-only toolbar buttons (`Clear`, `Runtime Config`, `Send` on narrow mobile) include clear `contentDescription` strings; `Model` pill and quick chips keep adequate contrast in both Light and Dark themes.

## 7. Open Questions & Decisions

- [x] **Which layout direction?** Resolved: Hybrid combining **B's** thin toolbar (Workspace + inline telemetry), **B's** composer-anchored model pill, and **A's** collapsible right-side inspector (desktop) / modal bottom sheet (compact).
- [x] **Default desktop inspector state?** Resolved: Collapsed by default for maximum reading width; toggled via toolbar sliders button or composer model pill.
- [x] **`Windows GPU Ready` banner on Chat?** Resolved: Hide `Ready` on Chat (keep on Models); keep actionable/error states (`Missing`, `Downloading`, `Verifying`, `Extracting`, `Error`) visible on Chat.
- [x] **Scope of other tabs?** Resolved: Models, Benchmark, and Workspace redesign deferred to subsequent spec(s); `CinchRtApp` keeps `CenterAlignedTopAppBar` on those three tabs for now.
- [x] **Color/typography overhaul?** Resolved: Reuse existing `Theme.kt` M3 roles documented in `DESIGN.md`; no bundled webfonts or palette rewrite in SPEC-010.

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-12-20T03:44:42Z`
- **Run ID**: `RUN-20261220-001`