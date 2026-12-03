# Technical Spec: SPEC-005 — Phase 3B-1 MCP Client & Custom User-Defined Tools

- **Linked PRD**: [SPEC-005-phase3b1-mcp-client-custom-tools.md](factory/specs/SPEC-005-phase3b1-mcp-client-custom-tools.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Existing Kotlin Multiplatform (`:shared` JVM + Android) + Native Android Jetpack Compose Material 3 Adaptive (`:androidApp`), `kotlinx-serialization-json:1.8.1`, `okhttp:4.12.0`, `TermuxCommandBridge`, Android Keystore AES-GCM, Gradle 9.3.1, JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`. **Zero new Maven dependencies.**

## 1. Architecture Overview

```mermaid
flowchart TB
    subgraph AndroidApp[":androidApp (Native Android + Compose)"]
        UI["ToolsManagementModal & ToolsManagementViewModel<br/>(Launched from ChatScreen & WorkspaceScreen)<br/>Tabs: Built-in | MCP Servers | Custom Tools"]
        CHATUI["ChatScreen & ToolCallTimelineCard<br/>(MCP / Custom Risk Badges + HITL Approve/Reject)"]
        REPO["AtomicJsonStore Repositories + KeystoreToolSecretStore<br/>McpServersRepository | CustomToolsRepository | AES-GCM Secrets"]
        DYN["DynamicToolRegistryManager<br/>(Built-in 9 + Enabled MCP + Enabled Custom Snapshots)"]
        MCPDRV["Android MCP Transports<br/>OkHttpMcpHttpTransport (Streamable HTTP + Legacy SSE)<br/>TermuxStdioMcpTransport (Stateless TermuxCommandBridge)"]
        CUSTDRV["Android Custom Tool Executors<br/>OkHttpCustomWebhookExecutor (SSRF + Keystore Auth)<br/>TermuxCustomShellExecutor (Safe POSIX argv/env)"]
    end

    subgraph SharedKMP[":shared (KMP commonMain: JVM + Android)"]
        TOOLS["ToolContracts & ToolRegistry<br/>(AgentTool metadata: source, schemaSummary, requiresNetwork, riskTierOverride)"]
        AGENT["HitlPolicy + AgentPromptBuilder + JsonSchemaPromptFormatter<br/>AgentLoopController (Tool-aware HITL & Connectivity Gating)"]
        MCP["com.cinchrt.shared.mcp<br/>McpContracts | McpJsonRpcCodec | McpSseParser<br/>McpEndpointValidator | McpToolAdapter"]
        CUST["com.cinchrt.shared.customtools<br/>CustomToolContracts | ParameterValidator | Renderers<br/>CustomToolAdapter | CustomToolBundleCodec"]
    end

    UI --> REPO
    UI --> DYN
    UI --> MCPDRV
    UI --> CUSTDRV
    CHATUI --> AGENT
    DYN --> TOOLS
    DYN --> MCP
    DYN --> CUST
    AGENT --> TOOLS
    MCP --> MCPDRV
    CUST --> CUSTDRV
    MCPDRV --> REPO
    CUSTDRV --> REPO
```

## 2. Interfaces, Data Models & Contracts

### 2.1 Extended Tool, HITL & Prompt Contracts (`com.cinchrt.shared.tools`, `com.cinchrt.shared.agent`)

```kotlin
// com.cinchrt.shared.tools
@Serializable
enum class ToolSource {
    BUILT_IN,
    MCP,
    CUSTOM
}

@Serializable
data class McpToolDisplayMetadata(
    val serverId: String,
    val serverName: String,
    val remoteToolName: String,
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false
)

interface AgentTool {
    val name: String
    val description: String
    val parameterSchemaSummary: String? get() = null
    val source: ToolSource get() = ToolSource.BUILT_IN
    val requiresNetwork: Boolean get() = false
    val riskTierOverride: ToolRiskTier? get() = null
    val mcpMetadata: McpToolDisplayMetadata? get() = null
    suspend fun execute(arguments: JsonObject): ToolExecutionResult
}
```

- **`ToolRiskTier`** (`com.cinchrt.shared.agent`) adds `MCP_EXTERNAL` and `CUSTOM_TOOL` alongside existing tiers (`READ_ONLY`, `NETWORK_READ`, `NETWORK_FETCH`, `MUTATING_FILE`, `SHELL_EXEC`).
- **`HitlPolicy`**:
  - Keeps existing `riskTierFor(toolName: String)` and `requiresApproval(toolName: String, mode: HitlApprovalMode)` for full backward compatibility.
  - Adds `riskTierFor(tool: AgentTool?, toolName: String): ToolRiskTier`:
    1. If `tool?.riskTierOverride != null`, return it (e.g., `ToolRiskTier.READ_ONLY` when user explicitly sets `trustedReadOnly = true`, or `MCP_EXTERNAL` / `CUSTOM_TOOL` by default).
    2. Else if `tool?.source == ToolSource.MCP`, return `ToolRiskTier.MCP_EXTERNAL`.
    3. Else if `tool?.source == ToolSource.CUSTOM`, return `ToolRiskTier.CUSTOM_TOOL`.
    4. Else delegate to `riskTierFor(toolName)`.
  - Adds `requiresApproval(tool: AgentTool?, toolName: String, mode: HitlApprovalMode): Boolean`:
    - `STRICT_ASK_ALL` -> `true`
    - `AUTO_READ_GATE_MUTATING` -> `riskTierFor(tool, toolName) !in setOf(READ_ONLY, NETWORK_READ)` (therefore `MCP_EXTERNAL` and `CUSTOM_TOOL` ALWAYS pause for approval unless explicitly overridden to `READ_ONLY` by user opt-in!)
    - `SESSION_TRUST` -> `false`
- **`AgentLoopController`**:
  - Looks up `val resolvedTool = toolRegistry.getTool(call.toolName)` before HITL evaluation and calls `HitlPolicy.riskTierFor(resolvedTool, call.toolName)` and `HitlPolicy.requiresApproval(resolvedTool, call.toolName, hitlModeProvider())`.
  - Preserves existing uncommitted `Gemma4ToolCallParser` / envelope streaming behavior untouched.
- **`JsonSchemaPromptFormatter` & `AgentPromptBuilder`**:
  - `JsonSchemaPromptFormatter.summarizeJsonSchema(schema: JsonObject?, maxChars: Int = 240): String` converts JSON Schema `properties` + `required` + `enum` into a compact single-line format like `{"query": string (required), "limit": integer (optional)}` truncated cleanly at `maxChars`.
  - `AgentPromptBuilder.buildPrompt(...)` filters out tools where `!isOnline && (tool.name in WEB_TOOL_NAMES || tool.requiresNetwork)` and renders `tool.parameterSchemaSummary ?: TOOL_SCHEMAS[tool.name] ?: "{}"`.

### 2.2 MCP Protocol Contracts (`com.cinchrt.shared.mcp`)

```kotlin
@Serializable
enum class McpTransportType {
    STREAMABLE_HTTP,
    LEGACY_SSE,
    TERMUX_STDIO
}

@Serializable
data class McpToolAnnotations(
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false,
    val idempotentHint: Boolean = false,
    val openWorldHint: Boolean = false
)

@Serializable
data class McpDiscoveredTool(
    val remoteName: String,
    val description: String = "",
    val inputSchemaJson: String = "{}",
    val annotations: McpToolAnnotations = McpToolAnnotations()
)

@Serializable
data class McpToolPolicy(
    val enabled: Boolean = true,
    val trustedReadOnly: Boolean = false
)

@Serializable
data class McpServerConfig(
    val id: String,
    val name: String,
    val slug: String,
    val transportType: McpTransportType,
    val enabled: Boolean = true,
    val endpointUrl: String? = null,
    val allowLocalhostHttp: Boolean = false,
    val authHeaderName: String? = null,
    val authHeaderPrefix: String = "Bearer ",
    val stdioCommand: String? = null,
    val stdioArgs: List<String> = emptyList(),
    val stdioWorkingDir: String = ".",
    val timeoutSec: Int = 30,
    val toolPolicies: Map<String, McpToolPolicy> = emptyMap(),
    val cachedTools: List<McpDiscoveredTool> = emptyList(),
    val lastSyncEpochMs: Long? = null,
    val lastError: String? = null
)

interface McpClientTransport {
    suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>>
    suspend fun callTool(
        server: McpServerConfig,
        remoteToolName: String,
        arguments: JsonObject
    ): Result<McpToolCallOutput>
}
```

- **Namespacing (`McpToolNaming`)**:
  - `serverSlug` sanitized to `^[a-z0-9][a-z0-9_-]{0,31}$`; `toolSlug` sanitized to `^[a-z0-9][a-z0-9_-]{0,47}$`.
  - Full registry tool name: `mcp__<serverSlug>__<toolSlug>` (with deterministic `_2`, `_3` suffix if two remote tools sanitize to the same slug on the same server).
- **`McpEndpointValidator`**:
  - Remote mode (`allowLocalhostHttp = false`): delegates to `UrlSafetyValidator.validateHttpsUrl(rawUrl)`.
  - Localhost opt-in mode (`allowLocalhostHttp = true`): accepts either valid external HTTPS via `UrlSafetyValidator` OR `http://(127.0.0.1|localhost|[::1]):<1..65535>/...` (explicit port required, no credentials, no backslashes, no control chars, no zone IDs). Returns `ValidatedMcpEndpoint(normalizedUrl, host, port, isLocalhost)`.
- **`McpJsonRpcCodec` & `McpSseParser`**:
  - Builds JSON-RPC 2.0 `initialize` (`protocolVersion = "2025-03-26"`), `notifications/initialized`, `tools/list` (with optional `cursor`, capped at `MAX_LIST_PAGES = 10` / `MAX_TOOLS = 200`), and `tools/call`.
  - Parses JSON-RPC responses (error code + message, `result.tools`, `result.nextCursor`, `result.content` blocks + `result.isError`).
  - `McpSseParser` parses incremental `event:`, `data:`, `id:` lines and flushes frames on blank lines, handling both LF and CRLF.
- **`McpToolAdapter`**:
  - Wraps `(server: McpServerConfig, tool: McpDiscoveredTool, policy: McpToolPolicy, transport: McpClientTransport, connectivityProvider: NetworkConnectivityProvider?)` as an `AgentTool`.
  - Sets `requiresNetwork = (server.transportType != TERMUX_STDIO) && !isLocalhostEndpoint`.
  - When `requiresNetwork && connectivityProvider?.isOnline() == false`, returns `errorCode = "OFFLINE"` immediately.

### 2.3 Custom Tool Contracts (`com.cinchrt.shared.customtools`)

```kotlin
@Serializable
enum class CustomToolParamType { STRING, INTEGER, NUMBER, BOOLEAN }

@Serializable
data class CustomToolParameter(
    val name: String,
    val type: CustomToolParamType = CustomToolParamType.STRING,
    val description: String = "",
    val required: Boolean = true,
    val defaultValue: String? = null,
    val enumValues: List<String> = emptyList()
)

@Serializable
enum class CustomHttpMethod { GET, POST, PUT, DELETE }

@Serializable
sealed interface CustomToolBackend {
    @Serializable
    @SerialName("termux_shell")
    data class TermuxShell(
        val executable: String,
        val argsTemplate: List<String> = emptyList(),
        val workingDir: String = ".",
        val timeoutSec: Int = 30
    ) : CustomToolBackend

    @Serializable
    @SerialName("https_webhook")
    data class HttpsWebhook(
        val urlTemplate: String,
        val method: CustomHttpMethod = CustomHttpMethod.GET,
        val headers: Map<String, String> = emptyMap(),
        val authHeaderName: String? = null,
        val authHeaderPrefix: String = "Bearer ",
        val bodyTemplateJson: String? = null,
        val timeoutSec: Int = 20,
        val maxResponseChars: Int = 4000
    ) : CustomToolBackend
}

@Serializable
data class CustomToolDefinition(
    val id: String,
    val name: String,
    val description: String,
    val enabled: Boolean = true,
    val trustedReadOnly: Boolean = false,
    val parameters: List<CustomToolParameter> = emptyList(),
    val backend: CustomToolBackend
)
```

- **Strict Validation & Safe Rendering (`:shared`)**:
  - `CustomToolParameterValidator`: validates argument types strictly (no string-to-int/bool coercion), checks `required`, applies `defaultValue`, enforces `enumValues`, and rejects NUL bytes.
  - `TermuxShellCommandRenderer`: validates `executable` (non-blank, no NUL/newlines/shell metacharacters), confines `workingDir` via `WorkspacePathConfiner`, substitutes `{{param}}` per argv element, POSIX single-quotes every argv token and `CINCHRT_ARG_<UPPER_NAME>` env assignment, and emits a safe `exec` command line.
  - `HttpsWebhookRequestRenderer`: verifies static `https://` scheme + host BEFORE substitution via `UrlSafetyValidator` (forbidding `{{...}}` inside scheme or authority/host!), URL-percent-encodes `{{param}}` values in path/query segments, validates the final URL again via `UrlSafetyValidator`, and substitutes `{{param}}` in `bodyTemplateJson` using proper JSON literal escaping (`JsonPrimitive`) so parameter values cannot break JSON structure.
  - `CustomToolBundleCodec`: serializes/deserializes `CustomToolExportBundle(schemaVersion = 1, tools: List<CustomToolDefinition>)`, strips any secret references on export, validates all tool names/parameters/backends on import, and forces `trustedReadOnly = false` on every imported tool.

### 2.4 Android Drivers, Secret Store & UI (`com.cinchrt.app.*`)

- **`KeystoreToolSecretStore`** (`com.cinchrt.app.tools`):
  - Implements `ToolSecretStore` (`saveSecret(secretId, value)`, `getSecret(secretId)`, `clearSecret(secretId)`, `hasSecret(secretId)`, `maskedSecret(secretId)`, `redactSecrets(text)`).
  - Uses `AesGcmKeyProvider` (`keyAlias = "cinchrt_tool_secrets_key"`), `MODE_PRIVATE` SharedPreferences (`cinchrt_tool_secrets`), fresh 12-byte IV per entry, strict printable non-whitespace ASCII validation (`\u0021..\u007e`) without echoing secrets, and redacts all active stored secrets plus `Authorization`/`X-API-Key` header values.
  - Wired into `AppContainer`'s `combinedRedactor`.
- **`OkHttpMcpHttpTransport`** (`com.cinchrt.app.mcp`):
  - `followRedirects(false)`, custom DNS validation on every hop using `UrlSafetyValidator.isPublicIpv4/isPublicIpv6` (or strictly loopback `InetAddress.isLoopbackAddress` when `allowLocalhostHttp = true` and `endpoint.isLocalhost`).
  - Supports `STREAMABLE_HTTP` (JSON & SSE responses, `Mcp-Session-Id` header) and `LEGACY_SSE` (bounded SSE handshake for `event: endpoint`, verified same-origin + `McpEndpointValidator`, correlated POST + SSE response reading, clean `call.cancel()` on completion/cancellation).
  - Caps all response bodies at `512 KB` via `readBoundedBodyText`.
- **`TermuxStdioMcpTransport`** (`com.cinchrt.app.mcp`):
  - Encodes JSON-RPC frames (`initialize` + `notifications/initialized` + request) as UTF-8 Base64, runs `printf '%s' '<b64>' | base64 -d | '<exec>' '<arg1>' ...` inside confined workspace via `CommandExecutor`, scans stdout line-by-line for JSON-RPC response matching request `id`, and respects `timeoutSec`.
- **`ToolsManagementModal` & `ToolsManagementViewModel`** (`com.cinchrt.app.ui.tools`):
  - Exposed from `ChatScreen` (runtime controls chip `chat_open_tools_button` showing active MCP/Custom count) and `WorkspaceScreen` (header action `workspace_open_tools_button`).
  - Catches `IllegalArgumentException`, `GeneralSecurityException`, `ProviderException`, and `IOException` cleanly into `uiState.errorMessage` without echoing secrets.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task within the same wave owns strictly disjoint concrete paths (no trailing `/**` globs):

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Shared `ToolContracts`, `HitlPolicy`, `JsonSchemaPromptFormatter`, `AgentPromptBuilder` & `AgentLoopController` dynamic tool wiring + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/tools/ToolContracts.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentContracts.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/agent/JsonSchemaPromptFormatter.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentPromptBuilder.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/agent/HitlPolicyTest.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/agent/AgentPromptBuilderTest.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/agent/AgentLoopControllerTest.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/agent/JsonSchemaPromptFormatterTest.kt` | — |
| 2 | `T-02` | Shared MCP protocol package (`McpContracts`, `McpJsonRpcCodec`, `McpSseParser`, `McpEndpointValidator`, `McpToolAdapter`) + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/mcp`, `shared/src/commonTest/kotlin/com/cinchrt/shared/mcp` | `T-01` |
| 2 | `T-03` | Shared Custom Tools package (`CustomToolContracts`, validator, safe Termux/HTTPS renderers, `CustomToolAdapter`, `CustomToolBundleCodec`) + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/customtools`, `shared/src/commonTest/kotlin/com/cinchrt/shared/customtools` | `T-01` |
| 2 | `T-04` | Android `KeystoreToolSecretStore` (multi-entry AES-GCM secrets & redaction) + tests | `androidApp/src/main/kotlin/com/cinchrt/app/tools/KeystoreToolSecretStore.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/tools/KeystoreToolSecretStoreTest.kt` | `T-01` |
| 3 | `T-05` | Android MCP transports (`OkHttpMcpHttpTransport`, `TermuxStdioMcpTransport`) & `McpServersRepository` + MockWebServer/fake-executor tests | `androidApp/src/main/kotlin/com/cinchrt/app/mcp`, `androidApp/src/test/kotlin/com/cinchrt/app/mcp` | `T-02`, `T-04` |
| 3 | `T-06` | Android Custom Tool executors (`OkHttpCustomWebhookExecutor`, `TermuxCustomShellExecutor`), `CustomToolsRepository` & `DynamicToolRegistryManager` + tests | `androidApp/src/main/kotlin/com/cinchrt/app/tools/CustomToolExecutors.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/tools/CustomToolsRepository.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/tools/DynamicToolRegistryManager.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/tools/CustomToolExecutorsTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/tools/DynamicToolRegistryManagerTest.kt` | `T-02`, `T-03`, `T-04` |
| 3 | `T-07` | Android `ToolCallTimelineCard` MCP/Custom risk badges + `AgentTraceCardsTest` updates | `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ToolCallTimelineCard.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/chat/AgentTraceCardsTest.kt` | `T-01` |
| 4 | `T-08` | Android `ToolsManagementViewModel` & `ToolsManagementModal` (Built-in / MCP Servers / Custom Tools + JSON Import/Export) + Robolectric Compose UI tests | `androidApp/src/main/kotlin/com/cinchrt/app/ui/tools`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/tools` | `T-05`, `T-06` |
| 5 | `T-09` | Android `AppContainer`, `CinchRtApp`, `ChatViewModel`, `ChatScreen`, `WorkspaceScreen` wiring & end-to-end Robolectric Compose flow tests | `androidApp/src/main/kotlin/com/cinchrt/app/AppContainer.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/navigation/CinchRtApp.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatViewModel.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatScreen.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/workspace/WorkspaceScreen.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/tools/McpAndCustomToolsFlowUiTest.kt` | `T-07`, `T-08` |

## 4. Verification & Test Strategy

Run the verified offline Gradle command from `AGENTS.md` Section 1:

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
| **AC-2** | Dynamic registry, namespacing, schema summary & HITL tests | `HitlPolicyTest`, `JsonSchemaPromptFormatterTest`, `AgentPromptBuilderTest`, `AgentLoopControllerTest`, `DynamicToolRegistryManagerTest` |
| **AC-3** | MCP JSON-RPC, SSE parser & endpoint validator tests | `McpJsonRpcCodecTest`, `McpSseParserTest`, `McpEndpointValidatorTest`, `McpToolAdapterTest` |
| **AC-4** | Streamable HTTP, Legacy SSE & Termux `stdio` transport tests | `OkHttpMcpHttpTransportTest` (MockWebServer), `TermuxStdioMcpTransportTest` (fake `CommandExecutor`) |
| **AC-5** | Custom tool validation, rendering, execution & import/export tests | `CustomToolValidatorAndRendererTest`, `CustomToolBundleCodecTest`, `CustomToolExecutorsTest` (MockWebServer + fake `CommandExecutor`) |
| **AC-6** | Encrypted secret store & atomic repository persistence tests | `KeystoreToolSecretStoreTest`, `McpServersRepositoryTest`, `CustomToolsRepositoryTest` |
| **AC-7** | Robolectric Compose UI tests (`@Config(sdk = [34])`) | `AgentTraceCardsTest`, `ToolsManagementUiTest`, `McpAndCustomToolsFlowUiTest` (412dp & 840dp layouts, MCP/Custom management, JSON import/export, HITL timeline badges & Approve/Reject) |

## 5. Risks & Rollback Plan

- **Risk 1 — Prompt Bloat on Small Local Models (2B–9B)**: Connecting an MCP server with dozens of tools could bloat the system prompt. *Mitigation*: Per-server and per-tool enable toggles, `JsonSchemaPromptFormatter` (`<= 240` chars/tool cap), and bounded `tools/list` pagination (max 200 tools).
- **Risk 2 — Legacy SSE Stream Leaks / Hanging Calls**: Long-lived SSE streams could block coroutines on cancellation or server stalls. *Mitigation*: Bind OkHttp `Call` cancellation to `suspendCancellableCoroutine`, enforce explicit connect/read timeouts, and close response bodies in `finally`.
- **Risk 3 — Localhost Opt-In SSRF Abuse or Shell Injection**: Malicious server redirects or user-imported tool bundles could attempt LAN SSRF or command injection. *Mitigation*: Enforce `followRedirects(false)`, same-origin checks on Legacy SSE endpoints, strict loopback DNS verification for `allowLocalhostHttp`, POSIX single-quoting + base64 stdin for Termux commands, static-host verification before/after webhook substitution, and forced `trustedReadOnly = false` on imported bundles.
- **Risk 4 — Uncommitted Working-Tree Edits**: Current repo has uncommitted local changes in `AgentLoopController.kt`, `Gemma4ToolCallParser.kt`, `ToolCallExtractor.kt`, and `EngineContracts.kt`. *Mitigation*: `T-01` preserves those changes carefully; before launching autonomous build waves, confirm with the user whether those local changes should remain in base or be committed first.
- **Rollback Plan**: All MCP/Custom Tool layers are additive behind `DynamicToolRegistryManager` and backward-compatible `AgentTool` / `HitlPolicy` defaults. Reverting the PR cleanly restores the Phase 3A 9-tool `ToolRegistry` and 4-tab UI without migrating or breaking existing model/workspace/chat data files.
