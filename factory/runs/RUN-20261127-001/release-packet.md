# Gate 2 Release Packet: RUN-20261127-001

- **Spec**: `factory/specs/SPEC-004-phase3a-agentic-chat-hitl-traces-web.md` (Closes GitHub Issues `#10` and `#11`)
- **Tech Spec**: `factory/specs/SPEC-004-phase3a-agentic-chat-hitl-traces-web-tech-spec.md`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Branch**: `factory/RUN-20261127-001` (uncommitted working tree, ready for Gate 2 commit/push/PR)
- **Prepared At**: `2026-11-27T23:25:00Z`
- **Overall Readiness**: `READY_FOR_GATE_2`

## 1. Summary of Changes

Phase 3A (`SPEC-004`) turns CinchRT's Chat tab into an on-device agentic coding assistant with human-in-the-loop (HITL) approval gates, inline dry-run unified diff previews, live collapsible thinking & tool-call traces (`#11`), and connectivity-aware web search/fetch retrieval (`#10`):

- **Runtime & Thinking SDK Isolation (`AC-1`)**:
  - Extended pure-Kotlin contracts (`GenerationConfig.enableThinking`, `GenerationConfig.thinkingTokenBudget`, `TokenStreamEvent.ThoughtDelta`, `TokenStreamEvent.ToolCallRequested`) while keeping all Java-21 `com.google.ai.edge.litertlm.*` SDK calls isolated inside `SdkLiteRtLmClient` (`LiteRtLmClient.kt`).
  - Wired `ThinkingConfig(enableThinking, thinkingTokenBudget)`, `automaticToolCalling = false`, `Message.channels["thought"]`, and `Message.toolCalls` extraction inside `SdkLiteRtLmClient`, with zero new Maven dependencies.
- **Bounded Agentic Chat Loop & Dual-Mode Tool Protocol (`AC-2`)**:
  - Added `AgentLoopController` (max 6 tool steps, stoppable anytime with `NonCancellable` cleanup + `ensureActive()`, 4,000-char tool output truncation), `AgentPromptBuilder` (12,000-char sliding history trim + connectivity-aware tool schema injection), and `ToolCallExtractor` (native `Message.toolCalls` + strict JSON `{"tool":"...","arguments":{...}}` fallback + `stripToolEnvelopes`).
  - Wired `ChatSessionController` to support both standard chat and agentic multi-step turns over all 9 tools (7 Phase 2 workspace/Git/Termux tools + `web_search` + `fetch_url`).
- **Configurable HITL Approval Gates & Dry-Run Diff Previews (`AC-3`)**:
  - Added `HitlPolicy` (`STRICT_ASK_ALL`, `AUTO_READ_GATE_MUTATING` default, and opt-in `SESSION_TRUST` with warning banner + 1-tap Revoke).
  - For pending `apply_patch` calls, `AgentLoopController` forces `dryRun = true` to generate an `InlineDiffPreview` before awaiting user approval, forces `dryRun = false` on approval to apply atomically, and leaves disk untouched with a `USER_REJECTED` observation on rejection.
- **Thinking Traces & Tool Timeline UI (`AC-4`, closes `#11`)**:
  - Added `ThinkingStreamSplitter` for `<think>` / `<|thought|>` fallback tags across arbitrary token chunk boundaries.
  - Built `ThinkingTraceCard` (live auto-expand while thinking, auto-collapse on answer start, `Modifier.graphicsLayer {}` pulsing dots), `ToolCallTimelineCard` (ordered per-call status/args/output + Approve/Reject controls), and `InlineDiffCard` (syntax-colored diff lines).
  - Updated per-message Copy in `ChatScreen` to copy strictly `turn.text` (excluding thinking traces and tool traces).
- **Connectivity-Aware Web Retrieval & SSRF/Keystore Security (`AC-5`, closes `#10`)**:
  - Added `AndroidConnectivityProvider` (`NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED`) gating `web_search` and `fetch_url` dynamically.
  - Implemented `OkHttpWebSearchProvider` (keyless DuckDuckGo HTML Lite + optional Keystore-encrypted Brave Search API key via `KeystoreWebSearchTokenStore` with non-echoing validation & secret redaction).
  - Implemented `OkHttpWebPageFetcher` + `UrlSafetyValidator` + `HtmlTextExtractor`: HTTPS-only, `followRedirects(false)` with per-hop `Location` re-validation (up to 3 hops), custom `SsrfSafeDns` blocking loopback/private/link-local/CGNAT/ULA/IPv4-mapped IPv6 addresses, 512 KB byte cap, MIME filtering, and `O(n)` HTML-to-text extraction.
- **Adaptive Compact & Expanded Chat UI (`AC-6`)**:
  - Updated `ChatScreen`, `ChatViewModel`, and `AppContainer` with Agent Mode switch, workspace & connectivity badges, HITL policy chips, Thinking toggle/budget slider/presets, and Brave Search Key dialog across compact (`412dp`, bounded scrollable config panel) and expanded (`840dp` Pixel Fold dual-pane) layouts.

## 2. Acceptance Criteria Traceability

| AC ID | Requirement | Verification Evidence (Test / Command) | Status |
| :--- | :--- | :--- | :--- |
| `AC-1` | Zero New Dependencies & `litertlm-android:0.19.1` SDK Isolation | Empty `git diff` on `gradle/libs.versions.toml` and `*.gradle.kts`; `SdkLiteRtLmSessionAdapterTest` (`5/5`), `LiteRtLmInferenceEngineTest` (`11/11`); offline `:shared:jvmTest` (`131/131`), `:androidApp:testDebugUnitTest` (`146/146`), `:androidApp:lintDebug`, `:androidApp:assembleDebug` exit `0`. | `PASS` |
| `AC-2` | Bounded Agentic Loop & Dual-Mode Tool Protocol | `AgentLoopControllerTest` (`5/5`), `AgentPromptBuilderTest` (`3/3`), `ToolCallExtractorTest` (`5/5`), `ChatSessionControllerTest` (`12/12`), `FakeInferenceEngineTest` (`6/6`). | `PASS` |
| `AC-3` | Configurable HITL Policies & Dry-Run `apply_patch` Preview | `HitlPolicyTest` (`4/4`), `AgentLoopControllerTest` (`5/5`), `AgenticChatFlowUiTest` (`5/5`) — verify approve/reject, dry-run diff preview, disk non-mutation on reject, and Session Trust revoke. | `PASS` |
| `AC-4` | Thinking Traces, Tool Timeline & Answer-Only Copy (`#11`) | `ThinkingStreamSplitterTest` (`5/5`), `AgentTraceCardsTest` (`7/7`), `AgenticChatFlowUiTest` (`5/5`) — live thinking expand/auto-collapse, ordered tool trace cards, and `turn.text`-only clipboard copy. | `PASS` |
| `AC-5` | Connectivity-Aware `web_search` / `fetch_url`, SSRF & Keystore (`#10`) | `AndroidConnectivityProviderTest` (`6/6`), `UrlSafetyValidatorTest` (`7/7`), `HtmlTextExtractorTest` (`5/5`), `WebToolsTest` (`4/4`), `OkHttpWebSearchProviderTest` (`5/5`), `OkHttpWebPageFetcherTest` (`6/6`), `KeystoreWebSearchTokenStoreTest` (`4/4`). | `PASS` |
| `AC-6` | Adaptive Compact/Expanded Chat Controls & UI Tests | `AgenticChatFlowUiTest` (`5/5`) and `AgentTraceCardsTest` (`7/7`) under Robolectric `@Config(sdk=[34])` across `w412dp-h915dp` and `w840dp-h900dp`. | `PASS` |

## 3. Automated Verification Receipts

- **Dependency Diff**: `git diff -- gradle/libs.versions.toml build.gradle.kts shared/build.gradle.kts androidApp/build.gradle.kts` — `PASS` (Empty diff: zero new Maven dependencies)
- **Full Offline Verification Suite**: `& $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline` — `PASS`
  - `:shared:jvmTest`: `131` passed, `0` failed, `0` skipped (`28` suites)
  - `:androidApp:testDebugUnitTest`: `146` passed, `0` failed, `0` skipped (`30` suites)
  - **Total**: `277` passed, `0` failed, `0` skipped
  - `:androidApp:lintDebug`: `PASS` (`0` errors)
  - `:androidApp:assembleDebug`: `PASS` (`androidApp/build/outputs/apk/debug/androidApp-debug.apk`, `72,462,361` bytes)
- **Receipt File**: `factory/runs/RUN-20261127-001/verification-passed.json`

## 4. Adversarial Review Summary

- **Reviewer Verdict**: `APPROVED` (`0` blocking defects, `3` non-blocking notes logged for future follow-ups: optional sliding truncation of older `stepObservations` beyond 12K chars, auto-refreshing `uiState.isOnline` inside `ChatViewModel.sendMessage()`, and fenced-block fallback edge case when Markdown triple backticks appear inside JSON strings).

## 5. Physical Pixel Fold On-Device Verification Checklist

Host-JVM/Robolectric tests run offline with `FakeInferenceEngine` and `MockWebServer`; verify these 4 items on a physical Pixel Fold after installing `androidApp-debug.apk`:

- [ ] **Live Gemma 4 Thinking Traces (`#11`)**: Load a thinking-capable `.litertlm` model, toggle Thinking Traces on/off with budget presets, and confirm live `channels["thought"]` (or `<think>`) tokens stream into `ThinkingTraceCard` and auto-collapse when the answer begins.
- [ ] **Live `web_search` & `fetch_url` Online/Offline Toggling (`#10`)**: With Wi-Fi/cellular on, run a query triggering DuckDuckGo Lite (and optionally a Keystore Brave API key) plus `fetch_url` HITL approval; toggle Airplane Mode on and verify the badge flips to `Web Tools: Offline` and web tools fail gracefully with `OFFLINE`.
- [ ] **Real Workspace + Termux HITL Diff Approval**: Enable Agent Mode with an active workspace, prompt a multi-step file read + edit, inspect the inline diff preview, test both Reject (file unchanged) and Approve (patch applied), and verify Copy copies only the final answer text.
- [ ] **Compact Outer Screen & Folded/Unfolded Transitions**: Expand Runtime & Agent controls on the outer compact display (`~412dp`), verify the config panel scrolls within bounds without hiding the composer, open the Brave Search Key dialog on the compact screen, and unfold to verify the dual-pane layout.

## 6. Kaizen Lessons & Promotion Proposal

- **Raw Lessons**: `factory/lessons/raw/RUN-20261127-001.jsonl` (`6`), `factory/lessons/raw/20261127-230525-244eb7-testing-6-6.json` (`1`), `factory/lessons/raw/20261127-231450-39dde4-testing-robolectric.json` (`1`), plus `1` inline reviewer security lesson (`9` total).
- **Retro Proposal (Retro Gate — Pending Human Approval)**:
  - `factory/proposals/retro-RUN-20261127-001.md` (`2` qualifying project promotions to `AGENTS.md`: `P-01` MockWebServer Windows `https://localhost:<port>` SSRF test pattern, `P-02` enforcing `dryRun` flag override at HITL boundaries; aggregate rules budget `3,046 / 20,000` tokens = `15.23%`, `PASS`).

## 7. Rollback Plan

1. Revert the PR merge commit via `git revert <merge-sha>` (or close/delete `factory/RUN-20261127-001` before merge).
2. Re-run the standard offline Gradle verification suite from `AGENTS.md`.

## 8. Gate 2 Approval Checklist

- [x] Diff & changelog reviewed (zero new Maven dependencies; strict `litertlm-android:0.19.1` Java-21 SDK isolation)
- [x] Acceptance criteria (`AC-1`–`AC-6`) & verification receipts verified (`277/277` tests passing, lint/build green)
- [x] Adversarial security & code review approved (`0` blocking defects)
- [ ] **Pending Human Gate 2 Approval**: Explicit human sign-off required to commit `factory/RUN-20261127-001`, push branch, and open PR (`gh pr create`) closing `#10` and `#11`.
