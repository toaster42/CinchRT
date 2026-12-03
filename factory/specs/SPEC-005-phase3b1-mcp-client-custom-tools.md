# SPEC-005: Phase 3B-1 — MCP Client & Custom User-Defined Tools

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-12-02`
- **Linked Technical Spec**: [SPEC-005-phase3b1-mcp-client-custom-tools-tech-spec.md](factory/specs/SPEC-005-phase3b1-mcp-client-custom-tools-tech-spec.md)

## 1. Problem Statement

Phase 3A (`SPEC-004`) turned CinchRT's Chat tab into a bounded multi-step agentic coding harness backed by 9 hardcoded built-in tools (`list_files`, `read_file`, `search_files`, `apply_patch`, `run_command`, `git_status`, `git_diff`, `web_search`, `fetch_url`). Developers cannot yet connect external **Model Context Protocol (MCP)** servers (remote HTTPS services or local Termux MCP servers) or define their own reusable **Custom Tools** (parameterized Termux scripts or HTTPS REST/webhook endpoints) without recompiling the app. Phase 3B-1 introduces a zero-dependency, security-hardened MCP client and Custom Tool framework integrated directly into `ToolRegistry`, `AgentPromptBuilder`, `HitlPolicy`, and Chat/Workspace UI.

## 2. Target Users & Context

- **Primary Users**: Mobile developers running CinchRT on Android phones and foldables (e.g., Google Pixel Fold) who want their local coding agent to invoke MCP servers (GitHub/Linear/docs/database/Termux MCP tools) and reusable workspace/API shortcuts with strict HITL safety controls and mobile-friendly context budgets.
- **Platform & Toolchain Constraints**:
  - **Zero New Maven Dependencies**: Built entirely on existing KMP `:shared`, `kotlinx-serialization-json:1.8.1`, `okhttp:4.12.0`, `TermuxCommandBridge`, Android Keystore AES-GCM, `AtomicJsonStore`, and Jetpack Compose Material 3 Adaptive.
  - **Toolchain & Safety Invariants**: JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`, `SdkLiteRtLmClient` Java-21 isolation, and offline Gradle verification per `AGENTS.md`.
  - **Local-First Offline Support**: Local Termux `stdio` MCP servers, explicit-opt-in `localhost`/`127.0.0.1` Termux HTTP MCP daemons, and Termux Shell Custom Tools remain usable while offline; remote HTTPS MCP servers and HTTPS Webhook Custom Tools are connectivity-gated via `NetworkConnectivityProvider`.

## 3. Scope

### In Scope
1. **Dynamic Extensible `ToolRegistry`, Prompt Schema Advertising & HITL Governance (`:shared`)**:
   - Extend `AgentTool` (with 100% backward-compatible defaults) with concise `parameterSchemaSummary`, `ToolSource` (`BUILT_IN`, `MCP`, `CUSTOM`), `requiresNetwork`, optional `riskTierOverride`, and MCP display metadata (`readOnlyHint`, `destructiveHint`, server identity).
   - Add `DynamicToolRegistryManager` to compose immutable `ToolRegistry` snapshots combining the 9 built-in tools (which can never be shadowed or overwritten) with enabled MCP tools (`mcp__<serverSlug>__<toolSlug>`) and enabled Custom Tools (`custom__<toolSlug>`).
   - Add `JsonSchemaPromptFormatter` to summarize MCP JSON Schemas and Custom Tool parameter definitions into compact single-line descriptions (capped at `240` chars per tool) for small on-device model context windows.
   - Extend `HitlPolicy` with `ToolRiskTier.MCP_EXTERNAL` and `ToolRiskTier.CUSTOM_TOOL`:
     - Under `AUTO_READ_GATE_MUTATING` (default), **all MCP and Custom tools pause for explicit Approve / Reject by default**.
     - MCP `annotations.readOnlyHint` is surfaced as informational UI metadata only (never auto-trusted). Users may explicitly toggle **"Trust as Read-Only"** per individual MCP or Custom tool, which maps that tool to `ToolRiskTier.READ_ONLY`.
     - `STRICT_ASK_ALL` continues gating every tool; `SESSION_TRUST` continues auto-approving with the existing warning banner and 1-tap revoke.
2. **MCP Client Protocol & Transports (`:shared` + `:androidApp`)**:
   - JSON-RPC 2.0 MCP client supporting `initialize` (`2025-03-26`), `notifications/initialized`, paginated `tools/list` (bounded to max 10 pages / 200 tools), and `tools/call` (normalizing text/resource/image content blocks and `isError` flags).
   - **Three Transports**:
     - **Streamable HTTP (`STREAMABLE_HTTP`)**: JSON-RPC POST over OkHttp supporting both immediate `application/json` responses and `text/event-stream` SSE responses, `Mcp-Session-Id` header lifecycle, and bounded response reading (`512 KB`).
     - **Legacy HTTP + SSE (`LEGACY_SSE`)**: GET SSE stream discovery of same-origin `event: endpoint` + correlated JSON-RPC POST requests with clean stream cancellation/teardown.
     - **Stateless Termux `stdio` Bridge (`TERMUX_STDIO`)**: Executes one-shot JSON-RPC batches (`initialize` + `notifications/initialized` + `tools/list` or `tools/call`) over `CommandExecutor` (`TermuxCommandBridge`) by piping base64-decoded stdin into the configured executable with individually POSIX-single-quoted argv tokens and workspace-confined working directory.
   - **Endpoint & SSRF Validation (`McpEndpointValidator`)**: Remote HTTP/SSE servers require `https://` with full `UrlSafetyValidator` SSRF + per-hop DNS/redirect blocking (`followRedirects(false)`). Only when a server has explicit `allowLocalhostHttp = true` are `http://127.0.0.1:<port>/...`, `http://localhost:<port>/...`, or `http://[::1]:<port>/...` permitted (strictly loopback DNS-verified, zero redirects to non-loopback hosts, still blocking RFC 1918 LAN and link-local metadata IPs).
3. **Custom User-Defined Tools (`:shared` + `:androidApp`)**:
   - Typed parameter definitions (`STRING`, `INTEGER`, `NUMBER`, `BOOLEAN`, `required`, `defaultValue`, `enumValues`) validated strictly before execution (`INVALID_ARGUMENTS` on mismatch).
   - **Two Execution Backends**:
     - **Termux Shell Templates (`TermuxShell`)**: Executable + argv token template list + confined `workingDir` + `timeoutSec`. Parameters bind safely via `CINCHRT_ARG_<NAME>` environment variables and per-token `{{param}}` substitution where every argv token is individually POSIX single-quoted — zero raw `sh -c` string interpolation.
     - **HTTPS REST / Webhook (`HttpsWebhook`)**: Static-host `https://` URL template (`GET`, `POST`, `PUT`, `DELETE`) with URL-percent-encoded path/query `{{param}}` substitution, JSON-safe `JsonPrimitive` body templating, optional Keystore-encrypted auth header, full `UrlSafetyValidator` SSRF + redirect defense, `512 KB` raw cap, and offline connectivity gating.
   - **JSON Import / Export (`CustomToolBundleCodec`)**: Versioned JSON bundle (`schemaVersion = 1`) for sharing/backing up custom tool definitions. Export **never** includes secrets; import validates schemas/URLs/commands and **forces `trustedReadOnly = false`** on all imported tools.
4. **Encrypted Secret Storage & Dedicated "Tools & MCP" Management UI (`:androidApp`)**:
   - `KeystoreToolSecretStore`: Multi-entry Android Keystore AES-GCM encrypted secret store (fresh 12-byte IV per write, rejecting control chars/non-ASCII/internal whitespace without echoing secrets) wired into `AppContainer`'s `combinedRedactor` so MCP and Custom Tool credentials never leak into tool outputs, command history, or UI errors.
   - Dedicated **`ToolsManagementModal`** reachable from `ChatScreen`'s controls bar (showing active MCP/Custom tool count) and `WorkspaceScreen`'s header, keeping the 4-tab main navigation (`Models`, `Chat`, `Benchmark`, `Workspace`) clean.
   - Three tabs inside `ToolsManagementModal`: **Built-in**, **MCP Servers** (add/edit/delete, transport selector, opt-in localhost toggle, Keystore auth token, Test & Refresh Tools, per-tool Enable & Trust Read-Only toggles, `Read-Only Hint` badges), and **Custom Tools** (create/edit/delete form, dynamic parameter editor, Termux/HTTPS backend editor, inline Test Run, JSON Import/Export dialog).
   - Update `ToolCallTimelineCard` to render clear `"MCP"` and `"Custom"` risk tier badges for external/custom tool calls inside Chat.

### Non-Goals (Explicitly Out of Scope)
- **Mini-IDE Code Editor** (file tree + pure-Compose syntax-highlighted multi-tab editor + Chat-to-Editor deep links): deferred to **`SPEC-006` (Phase 3B-2)**.
- **MCP Resources, Prompts, Sampling, and OAuth 2.1 Dynamic Client Registration**: deferred to a future MCP enhancement; `SPEC-005` focuses on MCP Tools (`initialize`, `tools/list`, `tools/call`) with Bearer/API-Key header auth.
- **Persistent Background Daemon Lifecycle for `stdio` MCP Servers**: Android SELinux + `TermuxCommandBridge` `RUN_COMMAND_SERVICE` support one-shot commands; persistent local servers should be launched inside Termux and connected via opt-in `localhost` Streamable HTTP/SSE.
- **Issues `#6` (GFM Markdown tables), `#7` (SAF `.litertlm` model export)**, and **Phase 4 cloud/hybrid fallbacks**: tracked separately.

## 4. Functional Requirements & User Stories

1. As a mobile developer, I want to add a remote HTTPS MCP server or a local Termux MCP server (via Streamable HTTP, Legacy SSE, or stateless Termux `stdio`), test connectivity, discover its tools, and selectively toggle which tools are exposed to my local coding model so I stay within mobile context limits.
2. As a power user, I want to create reusable Custom Tools backed by parameterized Termux commands or HTTPS REST webhooks—and import/export them as JSON—so my local agent can run project-specific scripts or API lookups reliably.
3. As a safety-conscious developer, I want all MCP and Custom tool invocations to pause for explicit HITL Approve / Reject by default (displaying `"MCP"` / `"Custom"` risk badges and server `readOnlyHint` metadata without blindly trusting it), while letting me explicitly mark specific low-risk tools as Read-Only.
4. As a developer working offline on a phone or foldable, I want local Termux `stdio` MCP tools, opt-in `localhost` Termux MCP servers, and Termux Shell Custom Tools to keep working offline while remote HTTPS MCP and webhook tools automatically hide from prompts and return `OFFLINE` without attempting network calls.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated `:shared:jvmTest` or `:androidApp:testDebugUnitTest` (Robolectric `@Config(sdk = [34])`) checks verified offline per `AGENTS.md`:

- **AC-1 (Zero New Dependencies & Full Offline Verification)**: Zero new Maven/Gradle dependencies added to `gradle/libs.versions.toml` or `*.gradle.kts`; full offline verification (`:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline`) exits `0` with all existing tests (277+ baseline) plus all new Phase 3B-1 tests passing.
- **AC-2 (Dynamic Registry, Namespacing, Prompt Schema Formatting & HITL Policy)**:
  - `DynamicToolRegistryManager` preserves all 9 built-in tools unshadowed, namespaces enabled MCP tools as `mcp__<serverSlug>__<toolSlug>` and enabled Custom Tools as `custom__<toolSlug>`, and omits disabled servers/tools.
  - `JsonSchemaPromptFormatter` and `AgentPromptBuilder` advertise compact parameter summaries (`<= 240` chars per tool) and omit `requiresNetwork = true` external/custom tools when offline while keeping local Termux/localhost tools advertised.
  - `HitlPolicy` gates `MCP_EXTERNAL` and `CUSTOM_TOOL` by default under `AUTO_READ_GATE_MUTATING` even when MCP `readOnlyHint = true`, and auto-approves only when the user explicitly sets `trustedReadOnly = true` (or enables `SESSION_TRUST`). Verified by `:shared:jvmTest`.
- **AC-3 (MCP JSON-RPC 2.0 Codec, SSE Parser & Endpoint Security)**:
  - `McpJsonRpcCodec` and `McpSseParser` accurately handle `initialize`, `notifications/initialized`, paginated `tools/list` (bounded), and `tools/call` (text/resource/image + `isError`) across chunked SSE frames and JSON payloads.
  - `McpEndpointValidator` blocks non-HTTPS remote URLs, credentials, RFC 1918 private IPs, `169.254.169.254`, CGNAT, ULA, and localhost by default; when `allowLocalhostHttp = true`, permits only loopback (`127.0.0.1`, `localhost`, `[::1]`) while still blocking LAN/metadata IPs. Verified by `:shared:jvmTest`.
- **AC-4 (Android MCP Transports: Streamable HTTP, Legacy SSE & Stateless Termux `stdio`)**:
  - `OkHttpMcpHttpTransport` completes `initialize` -> `tools/list` -> `tools/call` against MockWebServer for both Streamable HTTP (JSON + SSE responses, `Mcp-Session-Id`) and Legacy HTTP/SSE (`event: endpoint` same-origin validation + correlated POST/SSE responses), rejecting cross-origin/SSRF redirects (`followRedirects(false)`), capping raw bytes at `512 KB`, and redacting auth secrets.
  - `TermuxStdioMcpTransport` executes `tools/list` and `tools/call` via fake `CommandExecutor` using base64-piped stdin and POSIX-single-quoted argv without shell injection, ignoring non-JSON stdout noise and returning structured errors on failure/timeout. Verified by `:androidApp:testDebugUnitTest`.
- **AC-5 (Custom Tools: Termux Shell, HTTPS Webhook & Safe JSON Import/Export)**:
  - `CustomToolParameterValidator`, `TermuxShellCommandRenderer`, and `HttpsWebhookRequestRenderer` enforce strict parameter typing, safe POSIX single-quoting + `CINCHRT_ARG_*` env vars (blocking injection payloads like `; rm -rf /`, `$(id)`, backticks), static-host HTTPS SSRF validation + URL-percent-encoded path/query params, and JSON-safe body rendering.
  - `OkHttpCustomWebhookExecutor` (MockWebServer) and `TermuxCustomShellExecutor` (fake `CommandExecutor`) execute tools, gate HTTPS webhooks with `errorCode = "OFFLINE"` when offline, and redact Keystore secrets from all outputs/errors.
  - `CustomToolBundleCodec` round-trips versioned JSON bundles while stripping secrets on export and forcing `trustedReadOnly = false` on import. Verified by `:shared:jvmTest` and `:androidApp:testDebugUnitTest`.
- **AC-6 (Encrypted Multi-Secret Store & Repository Persistence)**:
  - `KeystoreToolSecretStore` encrypts/decrypts per-tool/per-server secrets via AES-GCM with fresh 12-byte IVs, rejects control chars/non-ASCII/whitespace without echoing secrets, and integrates with `AppContainer`'s `combinedRedactor`.
  - `McpServersRepository` and `CustomToolsRepository` persist atomically via `AtomicJsonStore` without ever writing secret values to disk. Verified by `:androidApp:testDebugUnitTest`.
- **AC-7 (Adaptive "Tools & MCP" Management UI & Chat Timeline Integration)**:
  - `ChatScreen` (and `WorkspaceScreen`) launch `ToolsManagementModal` without adding a 5th top-level nav tab.
  - `ToolsManagementModal` allows adding/testing/toggling MCP servers + per-tool Enable/`Trust Read-Only` controls (showing `Read-Only Hint` badge), creating/testing/importing/exporting Custom Tools, and safely surfacing `IllegalArgumentException`/Keystore errors without crashing.
  - Executing an MCP or Custom tool in Agent Mode renders `"MCP"` / `"Custom"` risk badges and Approve/Reject gates inside `ToolCallTimelineCard` across both compact (`412dp`) and expanded (`840dp`) Robolectric Compose tests (`@Config(sdk = [34])`).

## 6. Security, Privacy & Operational Requirements

- **No Blind Trust of External Metadata**: MCP `readOnlyHint` is untrusted remote metadata; HITL gating remains active until the user explicitly opts a specific tool into `trustedReadOnly = true`.
- **No Shell or JSON Injection**: Neither `TermuxStdioMcpTransport` nor `TermuxCustomShellExecutor` ever interpolates untrusted arguments into raw shell command strings; all argv tokens are individually POSIX single-quoted and stdin JSON-RPC payloads are transferred via base64. All `workingDir` paths pass `WorkspacePathConfiner`.
- **SSRF & Redirect Defense**: Both `OkHttpMcpHttpTransport` and `OkHttpCustomWebhookExecutor` disable automatic redirects (`followRedirects(false)`), validate lexical URLs (`McpEndpointValidator` / `UrlSafetyValidator`), validate every resolved DNS `InetAddress`, enforce same-origin checks on Legacy SSE `event: endpoint`, and cap raw responses at `512 KB`.
- **Secret Isolation & Redaction**: All MCP server tokens and Custom Webhook auth secrets live exclusively in `KeystoreToolSecretStore` (never persisted in `mcp_servers.json`, `custom_tools.json`, or JSON export bundles), validate inputs without echoing secrets, catch `IllegalArgumentException` / `GeneralSecurityException` / `ProviderException` in `ToolsManagementViewModel` (per `AGENTS.md` Section 3), and flow through `AppContainer`'s `combinedRedactor`.
- **Cancellation Hygiene**: Closing SSE streams, aborting OkHttp calls, and cancelling pending HITL approvals cleanly unwind coroutines and call `currentCoroutineContext().ensureActive()` after any `withContext(NonCancellable)` cleanup.

## 7. Open Questions & Decisions

- [x] **Q1 — Phase 3B Scope Split**: Resolved -> **Phase 3B-1 (MCP Client & Custom Tools)** in `SPEC-005`; Mini-IDE code editor (Workspace-integrated pure-Compose editor) deferred to `SPEC-006` (Phase 3B-2).
- [x] **Q2 — MCP Client Transports**: Resolved -> **Streamable HTTP** (remote HTTPS + opt-in localhost for Termux daemons) + **Legacy HTTP/SSE** + **Stateless Termux `stdio` bridge**.
- [x] **Q3 — Custom Tool Execution Backends**: Resolved -> **Both Termux Shell Templates** (safe env/argv binding) and **HTTPS REST/Webhook tools**, with in-app form + JSON import/export.
- [x] **Q4 — HITL Approval Policy for External/Custom Tools**: Resolved -> **Gate all MCP & Custom tools by default under `AUTO_READ_GATE_MUTATING`**; display MCP `readOnlyHint` as informational metadata and allow explicit per-tool user opt-in to `"Trust as Read-Only"`.
- [x] **Q5 — Management UI Surface**: Resolved -> **Dedicated `"Tools & MCP"` modal/sheet** launched from Chat controls (and Workspace), preserving the 4-tab top-level navigation shell.

*(All blocking questions resolved.)*

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-12-03T01:23:13Z`
- **Run ID**: `RUN-20261202-001`
