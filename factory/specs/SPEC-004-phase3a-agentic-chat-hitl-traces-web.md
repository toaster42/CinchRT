# SPEC-004: Phase 3A — Agentic Chat Loop, HITL Gates, Inline Diffs, Thinking/Tool Traces & Web Retrieval

- **Status**: `gate2_approved`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-11-27`
- **Linked Technical Spec**: [SPEC-004-phase3a-agentic-chat-hitl-traces-web-tech-spec.md](factory/specs/SPEC-004-phase3a-agentic-chat-hitl-traces-web-tech-spec.md)
- **Tracked GitHub Issues**: Closes `#10` (Web Search & URL Retrieval) and `#11` (Thinking Traces & Tool Call Timeline)

## 1. Problem Statement

Phases 1, 1.5, and 2 built the LiteRT-LM runtime, streaming Markdown chat UI, and workspace/Termux/Git coding tools (`ToolRegistry`), but Chat currently executes only single-turn text completions without invoking workspace tools, surfacing model reasoning traces, or accessing up-to-date online documentation when connected. Phase 3A turns CinchRT's Chat tab into an interactive, safe, on-device agentic coding harness with bounded multi-step tool execution, configurable Human-in-the-Loop (HITL) approval gates with inline unified-diff previews, collapsible thinking/tool-call timelines, and connectivity-aware web search/fetch tools.

## 2. Target Users & Context

- **Primary Users**: Mobile developers using CinchRT on Android phones and foldables (e.g., Google Pixel Fold) to inspect codebases, review and approve AI-proposed patches inline, run local Termux tests, inspect model reasoning traces, and look up documentation online when a network connection is available.
- **Platform & Toolchain Constraints**:
  - **Zero New Maven Dependencies**: Built entirely on existing KMP `:shared`, `litertlm-android:0.19.1` (which natively includes `ThinkingConfig`, `Message.channels`, and `Message.toolCalls`), OkHttp, and Jetpack Compose Material 3 Adaptive.
  - **Toolchain & Safety Invariants**: JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`, `SdkLiteRtLmClient` Java-21 isolation, and offline Gradle verification per `AGENTS.md`.

## 3. Scope

### In Scope
1. **Bounded Multi-Step Agent Loop (`AgentLoopController` in `:shared`)**:
   - Connects Chat to our Phase 2 `ToolRegistry` (`list_files`, `read_file`, `search_files`, `apply_patch`, `run_command`, `git_status`, `git_diff`) plus the new Phase 3A web tools (`web_search`, `fetch_url`).
   - **Dual-Mode Tool Protocol**: Consumes native `litertlm-android` `ToolCall` events when emitted by the runtime and falls back seamlessly to a strict JSON tool envelope parser (`{"tool": "...", "arguments": {...}}` / fenced `json` block) so every 2B–9B catalog model works reliably.
   - **Bounded Execution & Context Budget**: Caps autonomous tool iterations per user turn (default `6` steps, user-stoppable at any time including mid-HITL wait), truncates oversized tool outputs cleanly with `[truncated]` markers before returning them to the model, and maintains a sliding multi-turn context window within mobile token limits.
2. **Configurable HITL Approval Gates & Inline Diff Previews**:
   - Three selectable HITL policies in Chat:
     - **`STRICT_ASK_ALL`**: Pause for explicit user Approve / Reject before every tool invocation.
     - **`AUTO_READ_GATE_MUTATING` (Default)**: Auto-execute local read-only tools (`list_files`, `read_file`, `search_files`, `git_status`, `git_diff`) and read-only search (`web_search`), while always pausing for explicit Approve / Reject on `apply_patch`, `run_command`, and `fetch_url`.
     - **`SESSION_TRUST` (Opt-in Power User Mode)**: Auto-approve all tool calls for the current session, accompanied by a visible warning banner and 1-tap revoke back to `AUTO_READ_GATE_MUTATING`.
   - **Inline Unified-Diff Preview**: Before pausing for approval on `apply_patch`, automatically run `apply_patch(..., dryRun = true)` to generate a color-coded `+`/`-` unified diff preview with file path and line addition/deletion counts inside the chat bubble. Tapping **Approve** applies the patch atomically (`dryRun = false`); tapping **Reject** leaves disk untouched and feeds a structured `USER_REJECTED` tool response back to the model.
3. **Thinking Traces & Tool Call Timeline (`#11`)**:
   - **LiteRT-LM Thought Channel & Controls**: Pass `ThinkingConfig(enableThinking, thinkingTokenBudget)` and `automaticToolCalling = false` into `ConversationConfig`, stream native `message.channels["thought"]` chunks across the isolated `LiteRtLmClient` boundary, and provide a fallback `<think>...</think>` / `<|thought|>...<|/thought|>` stream splitter for models emitting inline thinking tags.
   - Expose a **Thinking toggle** and **Token Budget slider** (`0`, `256`, `512`, `1024`, `2048`) in Chat runtime controls.
   - **Collapsible Chat Accordions**:
     - **Thinking Trace Accordion**: Live-updates while reasoning (`isThinking == true`), auto-collapses once the final Markdown answer starts streaming, shows duration/summary, and remains expandable on tap. Per-message Copy continues copying only the final user-facing Markdown answer (`turn.text`).
     - **Inline Tool Call Timeline Cards**: Render each tool step in order with tool name, risk badge, approval state (`Pending`, `Auto`, `Approved`, `Rejected`, `Cancelled`), execution duration, and expandable arguments + output/diff preview.
4. **Connectivity-Aware Web Search & URL Retrieval Tools (`#10`)**:
   - **Connectivity Gating**: Check Android `ConnectivityManager` (`NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED`) before advertising or executing web tools. When offline, omit `web_search` and `fetch_url` from the agent system prompt and return structured `errorCode = "OFFLINE"` if invoked directly.
   - **`web_search(query, maxResults)`**: Keyless DuckDuckGo HTML Lite search out-of-the-box, plus optional Keystore AES-GCM encrypted Brave Search API key (configurable in Chat settings, never logged or leaked) returning concise `title`, `url`, and `snippet` entries sized for local context windows.
   - **`fetch_url(url, maxChars)`**: HTTPS-only OkHttp fetch with strict SSRF protection (blocking `http://`, non-HTTPS schemes, URL credentials, loopback/RFC 1918/link-local/unspecified IPs across both initial URL and every redirect hop), download size & timeout caps, and `O(n)` HTML-to-clean-text extraction (`HtmlTextExtractor`).

### Non-Goals (Explicitly Out of Scope — Deferred to `SPEC-005` / Phase 3B)
- Backing Mini-IDE code editor (syntax-highlighted multi-tab file editor with manual save).
- Model Context Protocol (MCP) client transport (`stdio`/`SSE`/`Streamable HTTP`) and custom user-defined tool schema editor.
- Issues `#6` (GFM Markdown tables) and `#7` (SAF `.litertlm` model export), tracked separately.
- Phase 4 cloud/hybrid LLM fallbacks or remote orchestrator hooks.

## 4. Functional Requirements & User Stories

1. As a mobile developer, I want to toggle **Agent Mode** in Chat against my active Workspace so the local model can autonomously list, read, and search files, propose unified diff patches, and run Termux tests across up to 6 bounded steps.
2. As a safety-conscious developer, I want mutating actions (`apply_patch`, `run_command`, `fetch_url`) to pause with an inline **Approve / Reject** card (including a live color-coded unified diff preview for patches) while letting me choose between `Ask All`, `Auto-Read`, and opt-in `Session Trust`.
3. As a user running Gemma 4 locally, I want to toggle thinking on/off with a token budget and inspect collapsible **Thinking** accordions and **Tool Call** cards inline without cluttering the final Markdown answer or polluting copied text.
4. As a developer connected to Wi-Fi/cellular, I want the local model to search documentation (`web_search`) and read web pages (`fetch_url`) safely without SSRF risks or HTML bloat, and seamlessly disable web tools when I go offline.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated `:shared:jvmTest` or `:androidApp:testDebugUnitTest` (Robolectric `@Config(sdk = [34])`) checks verified offline per `AGENTS.md`:

- **AC-1 (Zero New Dependencies & Full Offline Verification)**: Zero new Maven/Gradle dependencies added to `gradle/libs.versions.toml` or `*.gradle.kts`; full offline verification (`:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline`) exits `0` with all existing 197 tests plus new Phase 3A tests passing.
- **AC-2 (Dual-Mode Tool Extraction & Bounded Multi-Step Loop)**: `AgentLoopController` extracts tool calls from both native `TokenStreamEvent.ToolCallEvent` and JSON envelope fallbacks (raw and fenced), executes multi-step read → patch → answer loops up to `maxToolSteps` (default `6`), stops cleanly at the step cap or on user `stopGeneration()`, truncates oversized tool outputs cleanly, and trims sliding context history within budget, verified by `:shared:jvmTest`.
- **AC-3 (HITL Policy Enforcement & Inline Dry-Run Diff Gate)**:
  - `STRICT_ASK_ALL` pauses before every tool; `AUTO_READ_GATE_MUTATING` auto-runs read-only local tools + `web_search` and pauses on `apply_patch`, `run_command`, and `fetch_url`; `SESSION_TRUST` auto-runs all tools until revoked.
  - Pending `apply_patch` approvals compute and attach an `InlineDiffPreview` via `dryRun = true` without modifying disk; approving applies the patch atomically (`dryRun = false`), while rejecting leaves disk untouched and returns `USER_REJECTED` to the loop. Verified by `:shared:jvmTest`.
- **AC-4 (LiteRT-LM Thought Channel, ThinkingConfig & Fallback Splitter)**:
  - `SdkLiteRtLmClient` passes `ThinkingConfig(enableThinking, thinkingTokenBudget)` and `automaticToolCalling = false` to `ConversationConfig`, extracts `message.channels["thought"]` and `message.toolCalls` behind pure-Kotlin DTOs (zero Java-21 SDK leaks into JDK 17 tests), verified by `assembleDebug` + `LiteRtLmInferenceEngineTest` / `SdkLiteRtLmSessionAdapterTest`.
  - `ThinkingStreamSplitter` cleanly separates `<think>...</think>` and `<|thought|>...<|/thought|>` blocks across arbitrary character-by-character streaming chunk boundaries without dropping text, verified by `:shared:jvmTest`.
- **AC-5 (Connectivity-Aware `web_search` & `fetch_url` with SSRF Hardening)**:
  - When offline, `AgentPromptBuilder` omits web tools and invoking `web_search` / `fetch_url` returns `errorCode = "OFFLINE"` with zero network requests.
  - `UrlSafetyValidator` and `OkHttpWebPageFetcher` enforce HTTPS-only, reject loopback (`127.0.0.1`, `::1`, `localhost`), RFC 1918 (`10.x`, `172.16.x`, `192.168.x`), link-local (`169.254.x`, `fe80::`), and credentialed URLs across initial URLs and redirect hops, cap raw bytes, and strip scripts/styles/HTML via `HtmlTextExtractor`.
  - `OkHttpWebSearchProvider` parses Brave Search JSON (when Keystore API key is saved, redacting keys from all errors/outputs) and keyless DuckDuckGo HTML Lite fallback cleanly, verified by unit + MockWebServer tests.
- **AC-6 (Adaptive Chat UI: Thinking Accordion, Tool Timeline & Inline HITL Diff Cards)**:
  - `ChatScreen` exposes Agent Mode toggle, HITL policy selector (with `Session Trust` warning/revoke banner), Thinking toggle + budget slider, and optional Web Search API key dialog.
  - Assistant bubbles render collapsible `ThinkingTraceCard` (`chat_thinking_accordion_<turnId>`), ordered `ToolCallTimelineCard` entries (`chat_tool_call_<callId>`), and interactive `InlineDiffCard` Approve/Reject controls (`chat_hitl_approve_<callId>`, `chat_hitl_reject_<callId>`), while per-message Copy copies only `turn.text` (excluding thinking traces and tool outputs). Verified by Robolectric Compose UI tests (`@Config(sdk = [34])`) across compact (`412dp`) and expanded (`840dp`) layouts.

## 6. Security, Privacy & Operational Requirements

- **No Autonomous SDK Tool Execution**: `ConversationConfig.automaticToolCalling` MUST be set to `false` so every tool execution passes through CinchRT's `HitlPolicy` and `WorkspacePathConfiner`.
- **SSRF & Redirect Defense**: `OkHttpWebPageFetcher` disables automatic redirects (`followRedirects(false)`) and validates both lexical URL safety (`UrlSafetyValidator`) and resolved DNS `InetAddress` (`isLoopbackAddress`, `isSiteLocalAddress`, `isLinkLocalAddress`, `isAnyLocalAddress`, `isMulticastAddress`, IPv6 ULA `fc00::/7`) on every hop (max 3 redirects).
- **Secret Handling**: Optional Brave Search API key is stored via Android Keystore AES-GCM (`KeystoreWebSearchTokenStore`), validated against control chars/whitespace without echoing secrets, caught safely in `ChatViewModel` (`IllegalArgumentException` + Keystore exceptions per `AGENTS.md` Section 3), sent only to `https://api.search.brave.com`, and redacted from all tool outputs/errors.
- **Cancellation & `NonCancellable` Hygiene**: Stopping generation while awaiting a HITL `CompletableDeferred` cancels and resolves pending approvals cleanly as `CANCELLED` without leaking coroutines, calling `currentCoroutineContext().ensureActive()` after any `withContext(NonCancellable)` cleanup.

## 7. Open Questions & Decisions

- [x] **Q1 — Phase 3 Scope Split**: Resolved -> **Phase 3A + Web Search/Fetch (`#10` & `#11`)** in `SPEC-004`; Mini-IDE code editor and MCP client deferred to `SPEC-005` (Phase 3B).
- [x] **Q2 — HITL Policy**: Resolved -> **Configurable Modes** (`STRICT_ASK_ALL`, `AUTO_READ_GATE_MUTATING` default, opt-in `SESSION_TRUST` with warning banner & 1-tap revoke).
- [x] **Q3 — Tool-Calling Protocol**: Resolved -> **Dual-Mode** (Native LiteRT-LM `ToolCall` events + strict JSON envelope fallback parser).
- [x] **Q4 — Multi-Step Loop & Context Limits**: Resolved -> **Bounded Multi-Step Loop** (max 6 steps, stoppable anytime) + tool output truncation + sliding context window.
- [x] **Default Web Search Backend**: Keyless DuckDuckGo HTML Lite out-of-the-box + optional Keystore-encrypted Brave Search API key (adjustable at Gate 1 review if another provider is preferred).

*(All blocking questions resolved.)*

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-11-27T18:23:44Z`
- **Run ID**: `RUN-20261127-001`
