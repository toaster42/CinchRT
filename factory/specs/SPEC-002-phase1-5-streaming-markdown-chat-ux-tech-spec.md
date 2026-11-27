# Technical Spec: SPEC-002 — Phase 1.5 Streaming Markdown Chat UX, Typing Indicators & Message Copy

- **Linked PRD**: [SPEC-002-phase1-5-streaming-markdown-chat-ux.md](factory/specs/SPEC-002-phase1-5-streaming-markdown-chat-ux.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Existing Kotlin Multiplatform (`:shared` JVM + Android) + Native Android Jetpack Compose Material 3 (`:androidApp`), Gradle 9.3.1, JDK 17, Android `compileSdk = 36.1`, Robolectric `@Config(sdk = [34])`. **Zero new Maven dependencies.**

## 1. Architecture Overview

```mermaid
flowchart LR
    ENG["InferenceEngine<br/>(TokenStreamEvent Flow)"] --> CTRL["ChatSessionController (:shared)<br/>First-Token Immediate Flush<br/>+ 50ms Token Batcher"]
    CTRL --> VM["ChatViewModel (:androidApp)<br/>ChatScreenUiState"]
    VM --> BUBBLE["ChatTurnBubble (:androidApp)"]
    BUBBLE -->|"isStreaming && text.isEmpty()"| TYPING["TypingIndicator<br/>(Pulsing 3-Dot + 'Thinking…')"]
    BUBBLE -->|"text.isNotEmpty() (ASSISTANT)"| PARSER["StreamingMarkdownParser (:shared)<br/>Prefix-Stable O(n) AST"]
    PARSER --> RENDER["MarkdownMessageContent (:androidApp)<br/>M3 Typography + Monospace Code Fence"]
    BUBBLE -->|"Copy Action (ASSISTANT)"| CLIP["Android ClipboardManager<br/>(Full raw turn.text + 'Copied' state)"]
```

### Key Architectural Choices
- **Linear-Time Hand-Written Scanner (`StreamingMarkdownParser`)**: Avoids complex nested regular expressions (preventing catastrophic backtracking on malformed LLM outputs) and handles unclosed fences/inline markers deterministically in a single pass.
- **Immediate First Token + Time-Window Batching**: `ChatSessionController` accepts `tokenBatchIntervalMs: Long = 50L` and uses its injected `clockMs: () -> Long` (plus a coroutine flush timer or elapsed-time threshold) so:
  - Token #1 flushes immediately (`uiState` updates right away -> typing indicator swaps to text with zero added TTFT lag).
  - Subsequent tokens accumulate in `StringBuilder` and flush every `tokenBatchIntervalMs` (or immediately when `tokenBatchIntervalMs <= 0L`).
  - `Completed`, `Failed`, `stopGeneration()`, and cancellation flush any pending buffer deterministically before publishing terminal state.
  - Strictly preserves `AGENTS.md` Section 3 (`NonCancellable` cleanup followed by `currentCoroutineContext().ensureActive()` where applicable).
- **Memoized Parsing in Compose**: `MarkdownMessageContent` wraps `StreamingMarkdownParser.parse(text)` in `remember(text)` so unrelated recompositions (e.g., typing in the composer or toggling copy feedback) never re-parse unchanged messages.

## 2. Interfaces, Data Models & Contracts

### 2.1 Shared Streaming Markdown AST (`com.cinchrt.shared.markdown`)

```kotlin
package com.cinchrt.shared.markdown

data class MarkdownDocument(
    val blocks: List<MarkdownBlock>
)

sealed interface MarkdownBlock {
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock
    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock
    data class CodeFence(
        val language: String?,
        val code: String,
        val isClosed: Boolean
    ) : MarkdownBlock
    data class BulletList(val items: List<List<MarkdownInline>>) : MarkdownBlock
    data class OrderedList(val startIndex: Int, val items: List<List<MarkdownInline>>) : MarkdownBlock
    data class BlockQuote(val inlines: List<MarkdownInline>) : MarkdownBlock
    data object HorizontalRule : MarkdownBlock
}

sealed interface MarkdownInline {
    data class Text(val value: String) : MarkdownInline
    data class Bold(val children: List<MarkdownInline>) : MarkdownInline
    data class Italic(val children: List<MarkdownInline>) : MarkdownInline
    data class Strikethrough(val children: List<MarkdownInline>) : MarkdownInline
    data class InlineCode(val code: String) : MarkdownInline
    data class Link(val label: String, val destination: String) : MarkdownInline
}

object StreamingMarkdownParser {
    /**
     * Parses [markdown] into a prefix-stable [MarkdownDocument].
     * Safe for arbitrary partial streaming prefixes (unclosed fences or inline delimiters).
     */
    fun parse(markdown: String): MarkdownDocument
}
```

### 2.2 `ChatSessionController` Token Batching Contract (`com.cinchrt.shared.chat`)

```kotlin
class ChatSessionController(
    private val engine: InferenceEngine,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val tokenBatchIntervalMs: Long = DEFAULT_TOKEN_BATCH_INTERVAL_MS
) {
    companion object {
        const val DEFAULT_TOKEN_BATCH_INTERVAL_MS: Long = 50L
    }
}
```

- Backward-compatible default parameter (`tokenBatchIntervalMs = 50L`) so all existing callers (`AppContainer`, `ChatSessionControllerTest`, `ChatAndBenchmarkUiTest`) compile without breaking changes.
- First token of a stream flushes immediately; subsequent tokens flush when `now - lastFlushMs >= tokenBatchIntervalMs` (or via a lightweight flush timer if the stream pauses mid-batch before the next token arrives, cancelled cleanly on completion/stop).
- Terminal events (`Completed`, `Failed`, `CancellationException`, `stopGeneration()`) always flush the full `StringBuilder` snapshot before closing the turn.

### 2.3 Android Chat UI Components (`com.cinchrt.app.ui.chat`)

- **`TypingIndicator.kt`**:
  - `@Composable fun PulsingTypingDots(dotColor: Color, modifier: Modifier = Modifier)`: Reusable 3-dot pulsing animation (`rememberInfiniteTransition`).
  - `@Composable fun TypingIndicator(modifier: Modifier = Modifier)`: Uses `PulsingTypingDots` + `"Thinking…"` label, `testTag("chat_typing_indicator")`, accessible semantics (`contentDescription = "Assistant is thinking"`).
  - `@Composable fun StreamingBelowIndicator(onClick: () -> Unit, modifier: Modifier = Modifier)`: Compact clickable Material 3 `Surface`/pill displaying `PulsingTypingDots` + `"Streaming below"` + `Icons.Outlined.KeyboardArrowDown`, `testTag("chat_streaming_below_indicator")`, accessible `contentDescription = "Output continuing below, tap to scroll to bottom"`.
- **`MarkdownMessageContent.kt`**:
  - `@Composable fun MarkdownMessageContent(markdown: String, textColor: Color, modifier: Modifier = Modifier)`: Renders `MarkdownDocument` blocks using Material 3 `Typography`, `AnnotatedString` for inline styles (bold, italic, strikethrough, monospace inline code chip styling, underlined link text without click-to-launch), indented bullet/numbered lists, left-bordered blockquotes, `HorizontalDivider`, and horizontally scrollable monospace `Surface` cards for `CodeFence` blocks (displaying `language` header tag when non-blank, with `testTag("markdown_code_fence")`).
- **`ChatScreen.kt` updates**:
  - In `ChatConversationPane`:
    - Attach `val listState = rememberLazyListState()` to the `LazyColumn` inside a `Box(modifier = Modifier.weight(1f).fillMaxWidth())`.
    - Compute `val hasOutputBelow by remember { derivedStateOf { listState.canScrollForward } }`.
    - When `uiState.isGenerating && hasOutputBelow`, overlay `StreamingBelowIndicator` aligned at `Alignment.BottomCenter` (with bottom padding above the composer). Tapping launches a coroutine on `rememberCoroutineScope()` that scrolls `listState` to the end of the last item (`animateScrollToItem(index = lastIndex, scrollOffset = Int.MAX_VALUE)` / `scrollBy` to bottom).
  - In `ChatTurnBubble`:
    - For `ChatRole.ASSISTANT`:
      - Show Copy `IconButton` in the bubble header row when `turn.text.isNotEmpty()` (`testTag("chat_copy_message_${turn.id}")`, `contentDescription = "Copy message"`), copying `turn.text` via `LocalClipboardManager` (or injectable `onCopyMessage: (String) -> Unit` callback defaulting to Android `ClipboardManager` so Robolectric tests can assert exact clipboard contents reliably!) and toggling a brief `"Copied"` / `Icons.Outlined.Check` state (`testTag("chat_copied_indicator_${turn.id}")`) that resets after ~2 seconds.
      - When `turn.isStreaming && turn.text.isEmpty()`, render `TypingIndicator()`.
      - Otherwise render `MarkdownMessageContent(markdown = turn.text, textColor = contentColor)`.
    - For `ChatRole.USER`: retain plain `Text(turn.text)`.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task within the same wave owns strictly disjoint file paths (`owned_paths`):

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Pure-Kotlin prefix-stable `StreamingMarkdownParser` & unit tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/markdown/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/markdown/**` | — |
| 1 | `T-02` | `ChatSessionController` ~50 ms token batching & regression tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/chat/ChatSessionController.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/chat/ChatSessionControllerTest.kt` | — |
| 2 | `T-03` | Compose `MarkdownMessageContent`, `TypingIndicator`, per-message Copy button in `ChatScreen` & Robolectric UI tests | `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/MarkdownMessageContent.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/TypingIndicator.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatScreen.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/chat/ChatMarkdownAndCopyUiTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/ChatAndBenchmarkUiTest.kt` | `T-01`, `T-02` |

## 4. Verification & Test Strategy

Use the verified offline Gradle invocation from `AGENTS.md`:

```powershell
$gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
$env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
$env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
$env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
$env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
& $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug --no-daemon --offline
```

### AC Traceability Matrix

| AC | Verification Method | Target Test Suite / Check |
| :--- | :--- | :--- |
| **AC-1** | Dependency diff + offline full Gradle build/lint/test | `git diff -- gradle/libs.versions.toml shared/build.gradle.kts androidApp/build.gradle.kts` (empty) + full offline Gradle command exit `0` |
| **AC-2** | Shared JVM unit tests | `shared/.../markdown/StreamingMarkdownParserTest.kt` (headings, lists, quotes, rules, code fences, inline styles, links) |
| **AC-3** | Shared JVM prefix-fuzz/streaming tests | `shared/.../markdown/StreamingMarkdownParserTest.kt` (character-by-character prefix loop over rich coding responses with unclosed fences/markers) |
| **AC-4** | Shared JVM coroutine tests | `shared/.../chat/ChatSessionControllerTest.kt` (immediate first token, 50 ms batching coalescing, flush on complete/fail/stop) |
| **AC-5** | Robolectric Compose UI tests (`@Config(sdk = [34])`) | `androidApp/.../ui/chat/ChatMarkdownAndCopyUiTest.kt` (assistant Markdown/code fence rendering vs plain user bubble) |
| **AC-6** | Robolectric Compose UI tests (`@Config(sdk = [34])`) | `androidApp/.../ui/chat/ChatMarkdownAndCopyUiTest.kt` (pre-TTFT typing indicator lifecycle + floating `"Streaming below"` indicator when active stream overflows viewport & hides after scroll/stop) |
| **AC-7** | Robolectric Compose UI tests (`@Config(sdk = [34])`) | `androidApp/.../ui/chat/ChatMarkdownAndCopyUiTest.kt` (Copy button copies raw `turn.text` to Android `ClipboardManager` and shows `"Copied"` feedback) |

## 5. Risks & Rollback Plan

### Technical Risks & Mitigations
1. **Batching Timer Race with `Completed`/`stopGeneration()`**: A background flush timer could overwrite a completed/cancelled turn with stale partial text if not cancelled atomically.
   - *Mitigation*: Run token collection and time-based flushing cooperatively inside the single generation coroutine (or serialize state updates via an explicit `flushIfNeeded()` check guarded by `terminalHandled` and `activeGenerationJob === currentJob`), plus dedicated unit tests for mid-batch stop and rapid completion.
2. **Compose `rememberInfiniteTransition` in Robolectric Tests**: Infinite animations can prevent `composeRule.waitForIdle()` from settling if not handled carefully.
   - *Mitigation*: In `ChatMarkdownAndCopyUiTest`, set `composeRule.mainClock.autoAdvance = false` and advance frames explicitly (`mainClock.advanceTimeBy(...)`) when asserting the animated `TypingIndicator` state.
3. **Edge-Case Markdown Nesting**: Nested bold/italic or code fences containing triple backticks inside indented text.
   - *Mitigation*: Keep parser single-pass, handle unclosed delimiters by falling back to literal text, and fuzz character-by-character prefixes in `StreamingMarkdownParserTest`.

### Rollback Plan
- All changes live on a dedicated `SPEC-002` feature branch (`factory/RUN-YYYYMMDD-NNN`) with zero dependency changes; reverting the branch or PR restores Phase 1 chat rendering cleanly.
