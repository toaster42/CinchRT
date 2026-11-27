# SPEC-002: Phase 1.5 — Streaming Markdown Chat UX, Typing Indicators & Message Copy

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-11-26`
- **Linked Technical Spec**: [SPEC-002-phase1-5-streaming-markdown-chat-ux-tech-spec.md](factory/specs/SPEC-002-phase1-5-streaming-markdown-chat-ux-tech-spec.md)

## 1. Problem Statement

Phase 1 (`SPEC-001`) delivered a working LiteRT-LM runtime, Model Manager, and streaming Chat harness, but assistant replies currently render as raw unformatted text (`Text(turn.text)`), emit UI state updates on every individual token without batching, display only a static `"…"` while waiting for the first token, and provide no quick way to copy an LLM response. Before moving to Phase 2 (Workspace & Termux bridge), Phase 1.5 upgrades the chat presentation layer with zero additional external dependencies so CinchRT stays 100% compatible with JDK 17 / `compileSdk 36` and ready for Phase 3 inline diff rendering.

## 2. Target Users & Context

- **Primary Users**: Developers chatting offline with quantized 2B–9B (and experimental 26B) coding models on Android phones and foldables (e.g., Google Pixel Fold).
- **Platform & Toolchain Constraints**:
  - **Zero New Dependencies**: Pure-Kotlin incremental Markdown parser in `:shared` (`commonMain`) + native Material 3 Jetpack Compose rendering in `:androidApp` (avoids Java 21 / `compileSdk 37` incompatibilities found in `adamglin0/compose-markdown:2.1.0` and `mikepenz:multiplatform-markdown-renderer:0.40+`).
  - **Toolchain**: JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric pinned to `@Config(sdk = [34])`, offline Gradle verification per `AGENTS.md`.

## 3. Scope

### In Scope
1. **Pure-Kotlin Prefix-Stable Streaming Markdown Parser (`:shared`)**:
   - Block-level parsing: headings (`#`–`######`), paragraphs, unordered lists (`-`, `*`), ordered lists (`1.`), blockquotes (`>`), horizontal rules (`---`, `***`), and fenced code blocks (```` ```lang ```` with optional language label).
   - Inline formatting: bold (`**text**`), italic (`*text*` / `_text_`), strikethrough (`~~text~~`), inline code (`` `code` ``), and Markdown links (`[label](url)` rendered safely as styled text without auto-launching untrusted URLs).
   - **Prefix-stable streaming behavior**: Unclosed fenced code blocks and unclosed inline delimiters (`**`, `*`, `` ` ``, `~~`) mid-stream render cleanly without throwing exceptions, losing text, or flashing raw control artifacts.
2. **Token Batching in `ChatSessionController` (`:shared`)**:
   - Batch rapid `TokenStreamEvent.Token` emissions into a configurable flush window (default `50 ms`) to keep Compose recompositions smooth (~20 Hz) during high-speed NPU/GPU decoding (20–40+ tok/s).
   - Flush the **first token immediately** (zero added TTFT visual latency so the typing indicator transitions to text immediately) and flush any buffered tail immediately on `Completed`, `Failed`, or `stopGeneration()` so zero streamed tokens are ever dropped.
3. **Native Material 3 Streaming Markdown & Monospace Code Block Renderer (`:androidApp`)**:
   - Render parsed `MarkdownBlock`s inside assistant `ChatTurnBubble`s using Material 3 typography and color tokens.
   - Render fenced code blocks in distinct monospace `Surface` containers with horizontal scrolling and an optional language tag header (when a language is specified on the fence).
   - Keep user (`ChatRole.USER`) bubbles as plain text so pasted code snippets or prompts are never altered.
4. **Animated Typing & Off-Screen Streaming Indicators (`:androidApp`)**:
   - **Pre-TTFT Typing Indicator**: Display an animated 3-dot pulsing typing indicator with accessible `"Thinking…"` semantics inside an assistant bubble while `turn.isStreaming && turn.text.isEmpty()` (pre-TTFT), smoothly replacing it with streaming Markdown as soon as the first token arrives.
   - **Off-Screen Streaming Indicator ("Streaming below")**: When generation is active (`isGenerating == true`) and the latest streaming output extends below the bottom of the visible `LazyColumn` viewport (`canScrollForward == true`), display a compact floating pill anchored above the composer combining the pulsing dots, a `"Streaming below"` label, and a downward arrow; tapping it scrolls down to the bottom of the live output, and it hides automatically once the bottom is visible or generation finishes/stops.
5. **Copy Button on Every Assistant Message (`:androidApp`)**:
   - Add an accessible Copy `IconButton` on every assistant (`ChatRole.ASSISTANT`) bubble that copies the full raw Markdown text (`turn.text`) to the Android system clipboard (`ClipboardManager` / `LocalClipboardManager`) and displays brief visual confirmation (`"Copied"` / check icon).
   - Disable or hide the Copy action while an assistant turn has empty text (pre-TTFT).

### Non-Goals (Explicitly Out of Scope)
- Adding third-party Markdown or syntax-highlighting Maven libraries (strictly zero new external dependencies).
- Full multi-language AST syntax highlighting or per-code-block copy buttons (deferred to Phase 3 / Mini-IDE polish).
- Automatic forced-scroll locking or selectable-text cross-block selection containers (the off-screen `"Streaming below"` pill handles user-controlled jump-to-bottom cleanly).
- LaTeX / KaTeX math rendering, remote image loading, clickable external link navigation, or inline diff apply/reject actions (Phase 3).

## 4. Functional Requirements & User Stories

1. As a developer reading local coding responses, I want assistant replies to render Markdown headings, lists, bold/italic/inline code, and horizontally scrollable monospace code fences smoothly as tokens stream in, without visual jitter on unclosed fences or markers.
2. As a user running fast GPU/NPU models, I want rapid token emissions batched (~50 ms) after an instantaneous first-token flush so the UI stays responsive without dropping any tokens on completion or manual stop.
3. As a user waiting for prefill/TTFT on a mobile device, I want an animated typing indicator in the assistant bubble so I can immediately tell the model is working before the first token appears.
4. As a user reading a long streaming response on a phone screen, I want a visible floating indicator at the bottom of the chat list whenever output is still streaming below the viewport—and the ability to tap it to jump to the bottom—so I never wonder whether generation stalled.
5. As a developer wanting to paste an LLM answer elsewhere, I want a one-tap Copy button on every assistant message that copies the full raw Markdown response to the clipboard and confirms the copy visually.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated unit or Robolectric Compose UI tests verified offline via `AGENTS.md`:

- **AC-1 (Zero-Dependency Build & Verification Health)**: Zero new Maven/Gradle dependencies are added to `gradle/libs.versions.toml`, `shared/build.gradle.kts`, or `androidApp/build.gradle.kts`; full offline verification (`:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug --no-daemon --offline`) exits `0`.
- **AC-2 (Markdown Block & Inline Parser Coverage)**: `StreamingMarkdownParser` in `:shared` deterministically parses headings (`#`–`######`), paragraphs, unordered/ordered lists, blockquotes, horizontal rules, fenced code blocks (with and without language tags), and inline spans (`bold`, `italic`, `strikethrough`, `inlineCode`, `link`), verified by `:shared:jvmTest` unit tests.
- **AC-3 (Prefix-Stable Streaming Safety)**: Feeding partial/incremental Markdown prefixes token-by-token (including unclosed ```` ```kotlin\nfun main() ````, unclosed `**bold`, unclosed `` `code ``, and nested markers) never throws, preserves all non-delimiter content, and produces valid `MarkdownDocument` trees at every prefix step, verified by `:shared:jvmTest` unit tests.
- **AC-4 (Token Batching & Zero Token Loss)**: `ChatSessionController` flushes the first streamed token immediately, batches subsequent tokens within the configured flush interval (default `50 ms`) to reduce redundant `StateFlow` updates during rapid bursts, and flushes all buffered text on `Completed`, `Failed`, and `stopGeneration()` with zero dropped characters and accurate TTFT/decode telemetry, verified by `:shared:jvmTest` unit tests.
- **AC-5 (Markdown & Monospace Code Rendering in Chat UI)**: Assistant turns render parsed Markdown elements (headings, list items, inline styling, and monospace fenced code blocks with optional language label) inside `ChatScreen` while user turns remain plain text, verified by Robolectric Compose UI tests (`@Config(sdk = [34])`).
- **AC-6 (Animated Typing & Off-Screen Streaming Indicators)**:
  - While an assistant turn has `isStreaming == true && text.isEmpty()`, `ChatScreen` renders the inline typing indicator (`testTag = "chat_typing_indicator"`, accessible `"Thinking"` description) and removes it once streamed tokens arrive or generation stops/completes.
  - While `isGenerating == true` and the chat list has additional content below the bottom of the viewport (`listState.canScrollForward == true`), `ChatScreen` renders the floating `"Streaming below"` indicator (`testTag = "chat_streaming_below_indicator"`) above the composer; tapping it scrolls toward the bottom of the latest message, and the indicator hides once the bottom is reached or generation stops/completes. Verified by Robolectric Compose UI tests.
- **AC-7 (Per-Message Copy Button & Clipboard Integration)**: Every non-empty assistant bubble exposes an accessible Copy button (`testTag = "chat_copy_message_<turnId>"`); tapping it writes the turn's full raw Markdown text (`turn.text`) to the Android clipboard and updates feedback state (`"Copied"`), while empty pre-TTFT assistant turns and user turns do not trigger empty copies, verified by Robolectric Compose UI tests.

## 6. Security, Privacy & Operational Requirements

- **No Untrusted Link Execution**: Markdown links (`[label](url)`) render as styled text only in Phase 1.5; no `Intent.ACTION_VIEW` or WebView navigation is triggered from model output.
- **Input Size & Parser Safety**: Parser runs in linear/bounded time (`O(n)`) with zero catastrophic regex backtracking so malformed or repetitive LLM outputs cannot freeze the UI thread.
- **Clipboard Hygiene**: Copy button copies only `turn.text` (never telemetry internals, file paths, or stored credentials).
- **Zero Regression**: All existing 108 tests from `SPEC-001` continue passing alongside new Phase 1.5 unit and Compose UI tests.

## 7. Open Questions & Decisions

- [x] **Q1 — Markdown Rendering Engine**: Resolved -> **Zero new dependencies** (pure-Kotlin prefix-stable streaming Markdown parser in `:shared` + native Compose Material 3 renderer in `:androidApp`), avoiding JDK 21 / `compileSdk 37` incompatibilities.
- [x] **Q2 — Chat UX Polish Scope**: Resolved -> **Minimal Essentials Only** (animated pre-TTFT typing indicator + floating `"Streaming below"` indicator when active stream extends past the bottom of the viewport, full-message Copy button on each assistant message, streaming Markdown & monospace code blocks, and ~50 ms token batching).

*(All blocking questions resolved.)*

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-11-27T03:56:18Z`
- **Run ID**: `RUN-20261126-002`
