# Technical Spec: SPEC-004 — Phase 3A Agentic Chat Loop, HITL Gates, Inline Diffs, Thinking/Tool Traces & Web Retrieval

- **Linked PRD**: [SPEC-004-phase3a-agentic-chat-hitl-traces-web.md](factory/specs/SPEC-004-phase3a-agentic-chat-hitl-traces-web.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Existing Kotlin Multiplatform (`:shared` JVM + Android) + Native Android Jetpack Compose Material 3 Adaptive (`:androidApp`), `litertlm-android:0.19.1`, OkHttp 4.12.0, Gradle 9.3.1, JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`. **Zero new Maven dependencies.**

## 1. Architecture Overview

```mermaid
flowchart TB
    subgraph AndroidApp[":androidApp (Native Android + Compose)"]
        CHATUI["ChatScreen & ChatViewModel<br/>(Agent Toggle | HITL Mode | Thinking Budget<br/>ThinkingTraceCard | ToolCallTimelineCard | InlineDiffCard)"]
        SDK["SdkLiteRtLmClient (Java-21 Isolated)<br/>ConversationConfig(ThinkingConfig, automaticToolCalling=false)<br/>Streams text + channels['thought'] + toolCalls"]
        WEBDRV["Android Web Drivers<br/>AndroidConnectivityProvider + KeystoreWebSearchTokenStore<br/>OkHttpWebSearchProvider (Brave/DDG) + OkHttpWebPageFetcher (SSRF)"]
    end

    subgraph SharedKMP[":shared (KMP commonMain: JVM + Android)"]
        ENG["EngineContracts & FakeInferenceEngine<br/>(ThinkingToken, Token, ToolCallEvent)"]
        AGENT["AgentLoopController<br/>(Dual-Mode ToolCallExtractor + ThinkingStreamSplitter<br/>HitlPolicy + DryRun Diff Preview + Sliding Context)"]
        CHAT["ChatSessionController<br/>(ChatTurn with thinkingText & toolCalls)"]
        TOOLS["ToolRegistry (9 Tools)<br/>7 Phase 2 Workspace/Git/Termux Tools + web_search + fetch_url"]
        WEB["UrlSafetyValidator + HtmlTextExtractor<br/>WebSearchTool + FetchUrlTool"]
    end

    CHATUI --> CHAT
    CHAT --> AGENT
    AGENT --> ENG
    AGENT --> TOOLS
    ENG --> SDK
    TOOLS --> WEB
    WEB --> WEBDRV
```

### Verified `litertlm-android:0.19.1` Bytecode Contracts (Isolated Inside `SdkLiteRtLmClient`)
Inspected directly from cached `litertlm-android-0.19.1.aar`:
- `ThinkingConfig(enableThinking: Boolean, thinkingTokenBudget: Int)`
- `ConversationConfig(samplerConfig = ..., automaticToolCalling = false, maxOutputToken = ..., thinkingConfig = ...)`
- `Message.contents: Contents` (`Content.Text`), `Message.channels: Map<String, String>` (`"thought"`), `Message.toolCalls: List<ToolCall>` where `ToolCall(name: String, arguments: Map<String, Any?>)`.
- All SDK types remain strictly inside `SdkLiteRtLmClient` / `LiteRtLmClient.kt` behind pure-Kotlin DTOs (`LiteRtLmStreamChunk`, `LiteRtLmToolCallDto`) per `AGENTS.md` Section 2.

## 2. Interfaces, Data Models & Contracts

### 2.1 Extended Engine Contracts (`com.cinchrt.shared.engine`)

```kotlin
data class GenerationConfig(
    val maxOutputTokens: Int = 512,
    val temperature: Float = 0.2f,
    val topK: Int = 40,
    val enableThinking: Boolean = true,
    val thinkingTokenBudget: Int = 512
)

sealed interface TokenStreamEvent {
    data class ThinkingToken(val text: String, val elapsedMs: Long) : TokenStreamEvent
    data class Token(val text: String, val elapsedMs: Long) : TokenStreamEvent
    data class ToolCallEvent(val toolName: String, val arguments: JsonObject) : TokenStreamEvent
    data class Completed(val fullText: String, val telemetry: GenerationTelemetry) : TokenStreamEvent
    data class Failed(val errorCode: String, val message: String) : TokenStreamEvent
}
```

### 2.2 Agent Loop, HITL & Trace Contracts (`com.cinchrt.shared.agent`)

```kotlin
enum class HitlApprovalMode {
    STRICT_ASK_ALL,
    AUTO_READ_GATE_MUTATING,
    SESSION_TRUST
}

enum class ToolRiskTier {
    READ_ONLY,      // list_files, read_file, search_files, git_status, git_diff
    NETWORK_READ,   // web_search
    NETWORK_FETCH,  // fetch_url
    MUTATING_FILE,  // apply_patch
    SHELL_EXEC      // run_command
}

enum class ToolApprovalState {
    PENDING, AUTO_APPROVED, APPROVED, REJECTED, CANCELLED
}

enum class ToolCallStatus {
    PENDING_APPROVAL, RUNNING, SUCCEEDED, FAILED, REJECTED, CANCELLED
}

@Serializable
data class InlineDiffPreview(
    val path: String,
    val linesAdded: Int,
    val linesRemoved: Int,
    val hunksCount: Int,
    val unifiedDiffText: String,
    val dryRunError: String? = null
)

@Serializable
data class ToolCallTrace(
    val id: String,
    val stepIndex: Int,
    val toolName: String,
    val argumentsJson: String,
    val riskTier: ToolRiskTier,
    val approvalState: ToolApprovalState,
    val status: ToolCallStatus,
    val output: String = "",
    val errorCode: String? = null,
    val durationMs: Long = 0L,
    val diffPreview: InlineDiffPreview? = null
)
```

- **`HitlPolicy`**:
  - `requiresApproval(toolName: String, mode: HitlApprovalMode): Boolean`:
    - `STRICT_ASK_ALL` -> `true` for all tools
    - `AUTO_READ_GATE_MUTATING` -> `false` for `READ_ONLY` & `NETWORK_READ` (`web_search`), `true` for `MUTATING_FILE` (`apply_patch`), `SHELL_EXEC` (`run_command`), `NETWORK_FETCH` (`fetch_url`), and unknown tools
    - `SESSION_TRUST` -> `false` for all tools
- **`ThinkingStreamSplitter`**:
  - Stateful streaming splitter handling `<think>...</think>` and `<|thought|>...<|/thought|>` across arbitrary chunk splits, emitting `Pair<String /*thought*/, String /*answer*/>` without losing characters or flashing partial open/close tags.
- **`ToolCallExtractor`**:
  - Extracts ordered `ParsedToolCall(toolName, arguments: JsonObject)` from either native `ToolCallEvent`s collected during a step OR a JSON tool call object (`{"tool":"...","arguments":{...}}`, raw or inside a ` ```json ` fence) in the step's answer text.
- **`AgentLoopController`**:
  - Runs up to `maxToolSteps = 6` iterations per user turn.
  - On pending HITL gate: suspends on a `CompletableDeferred<Boolean>` keyed by `callId`; exposed via `approveToolCall(callId)` / `rejectToolCall(callId)` on `ChatSessionController`.
  - On `apply_patch` pending approval: executes `toolRegistry.invoke("apply_patch", args + ("dryRun" to true))` first to populate `InlineDiffPreview` before surfacing the approval prompt.
  - Truncates tool outputs fed back into the next step's prompt at `maxToolOutputChars = 4_000` and trims oldest conversation turns to stay within `maxContextChars = 12_000`.

### 2.3 Web Search & Retrieval Contracts (`com.cinchrt.shared.web`)

```kotlin
interface NetworkConnectivityProvider {
    fun isOnline(): Boolean
}

@Serializable
data class WebSearchResult(
    val title: String,
    val url: String,
    val snippet: String
)

interface WebSearchProvider {
    suspend fun search(query: String, maxResults: Int): Result<List<WebSearchResult>>
}

@Serializable
data class WebPageResult(
    val url: String,
    val finalUrl: String,
    val title: String?,
    val textContent: String,
    val truncated: Boolean,
    val originalLength: Int
)

interface WebPageFetcher {
    suspend fun fetch(url: String, maxChars: Int): Result<WebPageResult>
}
```

- **`UrlSafetyValidator`**: HTTPS-only, rejects empty/non-HTTPS schemes, embedded `userInfo` (`user:pass@`), `localhost`, `.local`, `.internal`, IPv4 `127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `0.0.0.0/8`, `100.64.0.0/10` (CGNAT), IPv6 `::1`, `::`, `fc00::/7`, `fe80::/10`, and IPv4-mapped IPv6 (`::ffff:127.0.0.1`).
- **`HtmlTextExtractor`**: Linear-time `O(n)` stripper removing `<script>`, `<style>`, `<noscript>`, `<svg>`, HTML comments, tags, decoding common entities (`&amp;`, `&lt;`, `&gt;`, `&quot;`, `&#39;`, `&nbsp;`, numeric refs), extracting `<title>`, and collapsing excess whitespace.
- **`WebSearchTool`** (`name = "web_search"`, args: `query: String`, `maxResults: Int = 5` [1..10]) & **`FetchUrlTool`** (`name = "fetch_url"`, args: `url: String`, `maxChars: Int = 4000` [200..12000]): return `errorCode = "OFFLINE"` immediately when `!connectivityProvider.isOnline()`.

### 2.4 Extended `ChatTurn` & `ChatSessionController` (`com.cinchrt.shared.chat`)

- `ChatTurn` gains backward-compatible default fields:
  - `val thinkingText: String = ""`
  - `val thinkingDurationMs: Long = 0L`
  - `val isThinking: Boolean = false`
  - `val toolCalls: List<ToolCallTrace> = emptyList()`
- `ChatUiState` gains backward-compatible default fields:
  - `val agentModeEnabled: Boolean = false`
  - `val hitlApprovalMode: HitlApprovalMode = HitlApprovalMode.AUTO_READ_GATE_MUTATING`
  - `val pendingApprovalCallId: String? = null`
- `ChatSessionController` gains:
  - Optional constructor params `toolRegistryProvider: () -> ToolRegistry? = { null }`, `connectivityProvider: NetworkConnectivityProvider? = null`, `workspaceContextProvider: () -> String? = { null }`, `maxToolSteps: Int = 6` (100% backward-compatible with all existing tests!).
  - Methods: `setAgentMode(enabled: Boolean)`, `setHitlApprovalMode(mode: HitlApprovalMode)`, `approveToolCall(callId: String)`, `rejectToolCall(callId: String)`.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task within the same wave owns strictly disjoint concrete paths (no trailing `/**` globs):

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Shared `EngineContracts` thinking/tool events & `FakeInferenceEngine` scripting + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/engine/EngineContracts.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/engine/FakeInferenceEngine.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/engine/FakeInferenceEngineTest.kt` | — |
| 1 | `T-02` | Shared web retrieval contracts, `UrlSafetyValidator`, `HtmlTextExtractor`, `WebSearchTool`, `FetchUrlTool` + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/web`, `shared/src/commonTest/kotlin/com/cinchrt/shared/web` | — |
| 2 | `T-03` | Shared `AgentLoopController`, `ThinkingStreamSplitter`, `ToolCallExtractor`, `HitlPolicy`, `AgentPromptBuilder` & `ChatSessionController` agent integration + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/agent`, `shared/src/commonMain/kotlin/com/cinchrt/shared/chat/ChatSessionController.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/agent`, `shared/src/commonTest/kotlin/com/cinchrt/shared/chat/ChatSessionControllerTest.kt` | `T-01`, `T-02` |
| 2 | `T-04` | Android LiteRT-LM `ThinkingConfig`, thought channel & native `ToolCall` streaming adapter + tests | `androidApp/src/main/kotlin/com/cinchrt/app/runtime/LiteRtLmClient.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/runtime/LiteRtLmBackendEngineFactory.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/runtime/LiteRtLmInferenceEngineTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/runtime/SdkLiteRtLmSessionAdapterTest.kt` | `T-01` |
| 2 | `T-05` | Android web drivers (`AndroidConnectivityProvider`, `KeystoreWebSearchTokenStore`, `OkHttpWebSearchProvider`, `OkHttpWebPageFetcher`) + MockWebServer tests | `androidApp/src/main/kotlin/com/cinchrt/app/web`, `androidApp/src/test/kotlin/com/cinchrt/app/web` | `T-02` |
| 3 | `T-06` | Android standalone Compose cards (`ThinkingTraceCard`, `ToolCallTimelineCard`, `InlineDiffCard`) + Robolectric Compose tests | `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ThinkingTraceCard.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ToolCallTimelineCard.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/InlineDiffCard.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/chat/AgentTraceCardsTest.kt` | `T-03` |
| 4 | `T-07` | Android wiring (`AppContainer`, `ChatViewModel`, `ChatScreen`) & end-to-end agentic/HITL/thinking/web Robolectric Compose UI tests | `androidApp/src/main/kotlin/com/cinchrt/app/AppContainer.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatViewModel.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatScreen.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/chat/AgenticChatFlowUiTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/ChatAndBenchmarkUiTest.kt` | `T-03`, `T-04`, `T-05`, `T-06` |

## 4. Verification & Test Strategy

Use the verified offline Gradle command from `AGENTS.md` Section 1 (including `"-Pkotlin.compiler.execution.strategy=in-process"`):

```powershell
$gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
$env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
$env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
$env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
$env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
& $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline
```

### AC Traceability Matrix

| AC | Verification Method | Target Test Suite / Check |
| :--- | :--- | :--- |
| **AC-1** | Dependency diff + full offline Gradle build/lint/test | `git diff -- gradle/libs.versions.toml build.gradle.kts shared/build.gradle.kts androidApp/build.gradle.kts` (empty) + full offline Gradle command exit `0` |
| **AC-2** | Agent loop, tool extractor & context trimming unit tests | `ToolCallExtractorTest`, `AgentLoopControllerTest`, `ChatSessionControllerTest` |
| **AC-3** | HITL policy & inline dry-run diff apply/reject tests | `HitlPolicyTest`, `AgentLoopControllerTest` (all 3 HITL modes, dryRun preview, approve/reject/cancel) |
| **AC-4** | LiteRT-LM thinking/tool adapter & fallback splitter tests | `assembleDebug` (`litertlm-android:0.19.1`), `LiteRtLmInferenceEngineTest`, `SdkLiteRtLmSessionAdapterTest`, `ThinkingStreamSplitterTest` |
| **AC-5** | Offline gating, SSRF, HTML extraction & MockWebServer tests | `UrlSafetyValidatorTest`, `HtmlTextExtractorTest`, `WebToolsTest`, `KeystoreWebSearchTokenStoreTest`, `OkHttpWebSearchProviderTest`, `OkHttpWebPageFetcherTest` |
| **AC-6** | Robolectric Compose UI tests (`@Config(sdk = [34])`) | `AgentTraceCardsTest`, `AgenticChatFlowUiTest` (412dp & 840dp layouts, thinking accordion, tool timeline, inline diff approve/reject, Session Trust banner, clean Copy) |

## 5. Risks & Rollback Plan

### Technical Risks & Mitigations
1. **Java-21 Bytecode Leak From `ThinkingConfig` / `ToolCall`**: Importing `com.google.ai.edge.litertlm.ThinkingConfig` or `ToolCall` outside `SdkLiteRtLmClient` breaks JDK 17 JVM/Robolectric tests.
   - *Mitigation*: Enforce `AGENTS.md` Section 2 strictly — map `ThinkingConfig`, `Message.channels["thought"]`, and `Message.toolCalls` to pure-Kotlin DTOs inside `SdkLiteRtLmClient` (`LiteRtLmClient.kt`) and verify via `:androidApp:testDebugUnitTest`.
2. **Robolectric Infinite Animation Hang on Pulsing Thinking Accordion**: Per `AGENTS.md` Section 2, `rememberInfiniteTransition` must only be read inside `Modifier.graphicsLayer {}`, and tests using `mainClock.autoAdvance = false` must avoid `performScrollTo()`.
   - *Mitigation*: Reuse `PulsingTypingDots` (graphicsLayer-based) and advance frames explicitly in `AgentTraceCardsTest` / `AgenticChatFlowUiTest`.
3. **DNS Rebinding / Redirect SSRF in `fetch_url`**: Checking only the initial URL hostname can be bypassed via `302` redirects to `http://127.0.0.1/` or DNS resolving to private IPs.
   - *Mitigation*: Disable OkHttp automatic redirects, run `UrlSafetyValidator` + custom `Dns` check verifying every resolved `InetAddress` is public/unicast on every hop (injectable in MockWebServer unit tests via an explicit test-only `allowLoopbackForTesting` constructor flag).

### Rollback Plan
- All Phase 3A work lands on `factory/RUN-YYYYMMDD-NNN` with zero dependency or storage schema breaking changes (`ChatTurn` and `GenerationConfig` additions are backward-compatible defaults); reverting the PR cleanly restores Phase 2.
