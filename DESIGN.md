# CinchRT Design System (`DESIGN.md`)

> Single source of truth for CinchRT UI/UX across **Compose Desktop** (`:desktopApp`) and **Android** (`:androidApp`) via shared Compose Multiplatform UI in `:composeApp`.

---

## 1. Design Principles

1. **Content before chrome:** The primary task surface (conversation, model catalog, benchmark comparison, code editor) gets maximum viewport area. Persistent configuration sidebars and permanent "everything is OK" banners stay hidden until needed.
2. **Progressive disclosure without layout crush:** Controls that don't need constant visibility live in a collapsible right-side inspector drawer (desktop expanded, `>= 840dp`) or a `ModalBottomSheet` (compact, `< 840dp`)—never inline panels that compress the message composer or primary list.
3. **Dense, calm telemetry:** Performance metrics (`TTFT`, `prefill`, `decode`, `RAM`) use tabular monospace numerals (`FontFamily.Monospace`) in quiet single-line readouts rather than multi-chip cards.
4. **Honest platform language:** Use `PlatformUiActions` so Desktop and Android show native copy (`Local File Import` / `Local Folder` on Desktop vs `Local SAF Import` / `TERMUX_POSIX` on Android).
5. **Accessible by default:** Preserve Material 3 contrast ratios (`>= 4.5:1` for body text), minimum `48.dp` interactive touch targets on compact/touch layouts (or `>= 36.dp` compact desktop icon buttons where density demands), and descriptive `contentDescription` / semantic roles.

---

## 2. Color System (Material 3 Semantic Roles)

Never hardcode raw hex colors inside feature screens (`ChatScreen`, `ModelsScreen`, etc.). Always consume `MaterialTheme.colorScheme.*` backed by [Theme.kt](composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/theme/Theme.kt).

| Role | Light | Dark | Intended Usage |
| :--- | :--- | :--- | :--- |
| `primary` | `#0369A1` | `#7DD3FC` | Primary CTAs (`Send`, `Load`), active switches, user message bubbles |
| `primaryContainer` | `#E0F2FE` | `#0C4A6E` | Subtle active highlights, user bubble alternative |
| `secondary` | `#047857` | `#6EE7B7` | Online / Loaded / GPU-Ready positive status accents |
| `secondaryContainer` | `#D1FAE5` | `#065F46` | Active nav indicator, ready/online pill backgrounds |
| `tertiaryContainer` | `#FEF3C7` | `#78350F` | Warnings (`Session Trust` active banner, backend fallback pills) |
| `errorContainer` | `#FEE2E2` | `#7F1D1D` | Actionable errors, download failures, destructive alerts |
| `background` | `#F8FAFC` | `#0B1120` | Scrolling content canvas (chat stream, lists) |
| `surface` | `#FFFFFF` | `#0F172A` | Toolbars, inspector drawer, bottom sheet, composer card |
| `surfaceVariant` | `#E2E8F0` | `#1E293B` | Quiet chips, code blocks, thinking trace cards |
| `outline` / `outlineVariant` | `#94A3B8` / M3 | `#475569` / M3 | `1.dp` hairline dividers separating toolbar, inspector, composer |

**Status Dot Semantics** (`6.dp`–`8.dp` filled circle):
- **Ready / Loaded / Online:** `secondary` (emerald)
- **Idle / Unloaded / Offline:** `onSurfaceVariant` at `0.5f` alpha
- **Fallback / Session Trust Warning:** `tertiary` (amber)
- **Error / Missing Required Action:** `error` (red)

---

## 3. Typography & Monospace Rules

Uses Material 3 `Typography()` roles with strict visual hierarchy:

| Element | Style | Notes |
| :--- | :--- | :--- |
| Toolbar breadcrumb | `titleSmall` (`Bold` for brand, `SemiBold` for workspace) | Single line, `TextOverflow.Ellipsis` |
| Inspector section header | `labelSmall`, uppercase, `letterSpacing = 0.6.sp`, `onSurfaceVariant` | Quiet grouping (`MODEL & BACKEND`, `AGENT & SAFETY`, `REASONING & SAMPLING`) |
| Message body | `bodyMedium` | Generous line height; max reading width `<= 780.dp` on wide desktop |
| Inline telemetry & KPIs | `labelSmall` + `fontFamily = FontFamily.Monospace` | Tabular feel; example: `GPU · 844ms · 44.2 t/s · 156 MB` |
| Code blocks & diffs | `bodySmall` + `fontFamily = FontFamily.Monospace` | Horizontal scroll container, `surfaceVariant` background |
| Compact pills & chips | `labelSmall` (`Medium`/`SemiBold`) | Single line, `maxLines = 1` |

---

## 4. Layout, Breakpoints & Spacing

Matches `WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND` (`840.dp`):

| Breakpoint | Shell Navigation | Chat Toolbar | Runtime Settings Container | Composer Width |
| :--- | :--- | :--- | :--- | :--- |
| **Compact** (`< 840.dp`) | Bottom navigation bar | `48.dp` slim bar (workspace, compact perf pill, clear, settings trigger) | `ModalBottomSheet` (overlay, **never** resizes/crushes composer) | Full width minus `12.dp` horizontal padding |
| **Expanded** (`>= 840.dp`) | Left navigation rail | `48.dp` slim bar (breadcrumb, online badge, inline telemetry, clear, inspector toggle) | Collapsible right inspector drawer (`300.dp` fixed width, **closed by default**) | Full chat column width (centered reading column `<= 780.dp`) |

**Spacing & Shape Scale**:
- Base unit: `4.dp` (`4`, `8`, `12`, `16`, `24`).
- Hairline separators: `1.dp` `outlineVariant` between shell chrome (toolbar, inspector, nav rail) instead of heavy drop shadows or nested cards.
- Corner radii:
  - Composer dock card: `16.dp`
  - Message bubbles: `16.dp` (`4.dp` tail corner on sender side)
  - Status pills / toggle chips: `999.dp` (full capsule)
  - Code blocks / trace cards / inspector selects: `8.dp`–`10.dp`

---

## 5. Core Reusable Patterns (Chat First; Shared Across Tabs Later)

### 5.1 Slim Context Toolbar (`48.dp`)
Replaces both `CenterAlignedTopAppBar` and standalone stacked telemetry banners on redesigned tabs:
- **Left slot:** Brand / section breadcrumb + active context icon & name (e.g., `CinchRT / Workspace`) + compact `Online` badge/dot.
- **Right slot:** Inline monospace telemetry summary + quiet icon actions (`Clear`, `Runtime Config` toggle).
- **Narrow-column fallback:** When the right inspector opens and narrows the chat pane (`< 640.dp` content width), gracefully hide `CinchRT /` prefix, `Online` pill text, and secondary telemetry tokens (`GPU ·`, `· 156 MB`) so the active **Workspace** name never truncates to empty.

### 5.2 Composer Dock
Floating rounded card anchored at the bottom of the chat column with two rows:
1. **Input row:** Borderless/minimal multi-line text field (`1..5` lines), placeholder `"Ask or run an agent task in <Workspace>…"`.
2. **Action chip row:**
   - **Model pill (leading):** Shows `<ShortModelName> · <Backend> ▾` with status dot (`Loaded` = emerald, `Not loaded` = muted). Clicking opens the Runtime Config inspector (desktop) or modal bottom sheet (compact).
   - **Quick toggles (middle):** `Agent` (active when Agent Mode is on), `Gate` / HITL badge (or amber when `Session Trust`), optional `Think <budget>` pill when Thinking is enabled. On compact widths, horizontal scroll avoids wrapping into multiple rows.
   - **Primary action (trailing):** Compact rounded `Send` / `Stop` button that stays legible and never clips.

### 5.3 Collapsible Right Inspector / Modal Bottom Sheet
- **Same body composable** rendered inside a `300.dp` right-side surface (expanded desktop) or `ModalBottomSheet` (compact).
- Grouped into 3 concise hairline-separated sections:
  1. `MODEL & BACKEND`: Model dropdown, `Auto / NPU / GPU / CPU` chips, `Load` / `Reload` / `Unload` buttons, inline loading progress bar.
  2. `AGENT & SAFETY`: `Agent Mode` switch, `HITL Approval Policy` selector, `Brave Search Key` + `Tools & MCP` buttons (Web Tools connectivity badge lives in the always-visible slim toolbar).
  3. `REASONING & SAMPLING`: `Thinking Traces` switch, `Thinking Budget` slider + presets, `Temperature`, `Top-K`, `Max Output Tokens` compact sliders with right-aligned monospace values.
- **No permanent `Windows GPU Ready` banner inside Chat:** When `GpuAcceleratorSetupState` is `Ready`, show only the emerald status indicator (details remain in the **Models** tab). Surface `GpuAcceleratorSetupBanner` inside Chat **only** when state is `Missing`, `Downloading`, `Verifying`, `Extracting`, or `Error` (actionable states).

### 5.4 Conversation Stream
- **User turn:** Right-aligned compact rounded bubble (`primaryContainer` / `onPrimaryContainer` or `primary` / `onPrimary` with strong contrast).
- **Assistant turn:** Clean left-aligned column without heavy outer card nesting; renders collapsible `ThinkingTraceCard`, `ToolCallTimelineCard` / `InlineDiffCard`, `MarkdownMessageContent`, subtle `Copy` action, and single-line monospace footer telemetry (`GPU · 844ms · 44.2 tok/s · 156 MB`).
- **Empty state:** Clean centered prompt state with active model status and a direct `Load Model` button if a model is installed but unloaded.

---

## 6. Future Tab Alignment Roadmap
Subsequent specs apply this same token & layout language to:
1. **Models** (next): Slim toolbar, cleaner catalog density, single badge per card, Windows DXC status home.
2. **Benchmark**: Friendly model display names instead of raw `imported_1796...` IDs, KPI grid hierarchy.
3. **Workspace**: Collapsible/tabbed context switcher on compact so sub-tabs stay above the fold; fix `+ + New File` button label.
