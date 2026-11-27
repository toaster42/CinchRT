# Gate 2 Release Packet: RUN-20261126-002

- **Spec**: `factory/specs/SPEC-002-phase1-5-streaming-markdown-chat-ux.md`
- **Linked Tech Spec**: `factory/specs/SPEC-002-phase1-5-streaming-markdown-chat-ux-tech-spec.md`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Branch / Base**: `factory/RUN-20261126-002` (branched from `kaizen/retro-RUN-20261126-001`, uncommitted working tree awaiting Gate 2 approval)
- **Prepared At**: `2026-11-27T04:45:00Z`
- **Overall Readiness**: `READY_FOR_GATE_2`

## 1. Summary of Changes

Phase 1.5 (`SPEC-002`) upgrades the CinchRT chat presentation and streaming layers with **zero new external dependencies**, keeping the project 100% compatible with JDK 17, Android `compileSdk 36.1`, and offline sandbox verification:

- **Prefix-Stable Streaming Markdown Parser (`:shared`)**: Added `MarkdownAst.kt` and `StreamingMarkdownParser.kt` (`O(n)` hand-written scanner) supporting headings (`#`–`######`), paragraphs, unordered/ordered lists, blockquotes, horizontal rules, fenced code blocks (with optional language tags), bold, italic, strikethrough, inline code, and safe non-clickable links. Handles unclosed fences and delimiters prefix-safely mid-stream.
- **~50 ms Token Batching (`ChatSessionController.kt`)**: Flushes the first streamed token immediately (zero added TTFT visual latency), batches subsequent tokens in a configurable `50 ms` window (~20 Hz recomposition cadence), and flushes buffered text synchronously on `Completed`, `Failed`, and `stopGeneration()` with zero dropped characters.
- **Native Material 3 Chat Rendering (`:androidApp`)**: Added `MarkdownMessageContent.kt` (Material 3 typography + horizontally scrollable monospace code fence surfaces with language labels) and updated `ChatScreen.kt` so assistant bubbles render Markdown while user bubbles remain plain text.
- **Animated Typing & Off-Screen Streaming Indicators (`TypingIndicator.kt`, `ChatScreen.kt`)**:
  - Pre-TTFT assistant turns (`isStreaming && text.isEmpty()`) render a pulsing 3-dot `TypingIndicator` (`"Thinking…"`, `chat_typing_indicator`).
  - Active streams extending below the viewport (`isGenerating && listState.canScrollForward`) display a floating `"Streaming below"` pill (`chat_streaming_below_indicator`) above the composer that scrolls to the bottom on tap and hides automatically when at the bottom or when generation stops/completes.
- **Per-Message Copy Action (`ChatScreen.kt`)**: Every non-empty assistant bubble includes an accessible Copy button (`chat_copy_message_<turnId>`) copying full raw `turn.text` to Android `ClipboardManager` with `"Copied"` feedback (`chat_copied_indicator_<turnId>`) resetting after ~2 s.

## 2. Acceptance Criteria Traceability

| AC ID | Requirement | Verification Evidence (Test / Command) | Status |
| :--- | :--- | :--- | :--- |
| `AC-1` | Zero-Dependency Build & Verification Health | `git diff -- gradle/libs.versions.toml shared/build.gradle.kts androidApp/build.gradle.kts` empty; offline typecheck, lint, `assembleDebug` (71.8 MB APK), and `131/131` tests exit `0` | `PASS` |
| `AC-2` | Markdown Block & Inline Parser Coverage | `StreamingMarkdownParserTest` (`8/8` passed in `:shared:jvmTest`) | `PASS` |
| `AC-3` | Prefix-Stable Streaming Safety | `StreamingMarkdownParserTest` unclosed delimiter, character-by-character prefix fuzz, and linear-time tests (`:shared:jvmTest`) | `PASS` |
| `AC-4` | Token Batching & Zero Token Loss | `ChatSessionControllerTest` (`9/9` passed in `:shared:jvmTest`) | `PASS` |
| `AC-5` | Markdown & Monospace Code Rendering in Chat UI | `MarkdownMessageContentTest` (`4/4`) + `ChatMarkdownAndCopyUiTest` (`@Config(sdk = [34])`) | `PASS` |
| `AC-6` | Animated Typing & Off-Screen Streaming Indicators | `TypingIndicatorTest` (`3/3`) + `ChatMarkdownAndCopyUiTest` pre-TTFT & off-screen pill tests | `PASS` |
| `AC-7` | Per-Message Copy Button & Clipboard Integration | `ChatMarkdownAndCopyUiTest` clipboard copy, `"Copied"` feedback, and empty/user exclusion tests | `PASS` |

## 3. Automated Verification Receipts

- **Dependency Diff**: `git diff -- gradle/libs.versions.toml shared/build.gradle.kts androidApp/build.gradle.kts` — `PASS` (empty; zero new dependencies)
- **Typecheck**: `gradle.bat :shared:jvmTestClasses :androidApp:compileDebugUnitTestKotlin --no-daemon --offline` — `PASS` (exit 0)
- **Build**: `gradle.bat :androidApp:assembleDebug --no-daemon --offline` — `PASS` (exit 0; APK: `androidApp/build/outputs/apk/debug/androidApp-debug.apk`, 71,765,404 bytes)
- **Lint**: `gradle.bat :androidApp:lintDebug --no-daemon --offline` — `PASS` (exit 0)
- **Test Suite**: `gradle.bat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun --no-daemon --offline` — `PASS` (`131/131` passed: 54 `:shared` JVM + 77 `:androidApp` debug unit/Robolectric tests, 0 failed, 0 skipped)
- **Receipt File**: `factory/runs/RUN-20261126-002/verification-passed.json` (`verifiedAtUtc: 2026-11-27T04:40:15Z`)

## 4. Adversarial Review & Remediation Summary

- **Reviewer Verdict**: `APPROVED` (Remediation Rounds Used: `1/3`, Blocking Defects Remaining: `0`; non-blocking advisory note: `ChatScreen.kt:646` retains an unused optional `onCopyMessage` parameter kept for testing ergonomics).
- **QA Verdict**: `APPROVED` (Remediation Rounds Used: `1/3`, Blocking Defects Remaining: `0`; `131/131` tests passed).

## 5. Kaizen Lessons & Promotion Proposal

- **Raw Lessons File**: `factory/lessons/raw/RUN-20261126-002.jsonl` (`7` raw records / `6` unique IDs).
- **Triggered Retro Proposal (Retro Gate — Pending Human Approval)**:
  - `factory/proposals/retro-RUN-20261126-002.md` (`2` qualifying project patterns `P-01`–`P-02` for Robolectric `ShadowPaint` `1px/char` horizontal scroll sizing and Compose infinite-animation `mainClock` idling in `AGENTS.md`; proposed aggregate rules budget `2,281 / 20,000` tokens = `11.41%`, `PASS`).

## 6. Rollback Plan

Revert the `factory/RUN-20261126-002` branch/PR (`git revert`) and re-run the offline Gradle verification suite from `AGENTS.md`. Zero dependencies or schema migrations were modified.

## 7. Gate 2 Approval Checklist

- [x] Diff & changelog reviewed (zero new dependencies)
- [x] Acceptance criteria (`AC-1`–`AC-7`) & verification receipts verified (`131/131` tests passed)
- [x] Adversarial review & QA verdicts approved (`0` blocking defects)
- [ ] **Pending Human Gate 2 Approval**: Explicit human sign-off required to commit `factory/RUN-20261126-002`, push branch, and open PR (`gh pr create`).
