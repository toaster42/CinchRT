# Technical Spec: SPEC-012 — OpenAI-compatible inference for Chat

- **Status**: `draft`
- **Linked PRD**: [SPEC-012](SPEC-012-openai-compatible-inference.md)
- **Target Project**: `.`
- **Stack Profile**: Gradle, Kotlin Multiplatform, Compose, JVM services, Android and Desktop. Use existing coroutines, kotlinx.serialization and OkHttp where supported.

## 1. Architecture Overview

`ChatViewModel` currently checks `loadedModelId` before sending. `ChatSessionController` passes one string to `InferenceEngine.generateStream` and can enter the agent loop. Keep that path for Local. API conversations need structured history and no hardware backend.

```mermaid
flowchart LR
    Chat --> Controller[ChatSessionController]
    Controller -->|Local| LiteRT[Existing local engine and agent]
    Controller -->|API text only| Client[ChatCompletionClient]
    Client --> Transport[Validated destination and streaming transport]
    Vault[Platform key store] --> Transport
```

Keep one generation lock across both routes. Preserve the loaded model, agent preference and backend state separately from the selected Chat destination. ActiveEngineManager, hardware fallback, model catalog and benchmark selection stay local.

## 2. Interfaces, Data Models & Contracts

### State and configuration

- In `:shared` introduce a Local/API destination, a public connection descriptor (canonical base URL, model ID, opaque revision, hasKey) and a `ChatCompletionClient` that streams text deltas, completion or a typed failure for a revision and ordered role/text messages. Keep credentials and HTTP types outside shared state.
- Store one connection locally. Use a dedicated Android Keystore-backed store and a distinct `DesktopEncryptedSecretVault` namespace. Keep the masked editor ephemeral. Reject empty or whitespace-only model IDs and control characters. Blank key means no auth on creation. On edit distinguish keep, replace and clear. Reject whitespace, controls and non-ASCII in a supplied key. Bind keys to the saved base URL and revision. On inconsistent storage fail closed and request reconfiguration.
- `:composeApp` adds Models settings and Chat destination controls using the existing compact sheet and expanded inspector patterns. Show scheme, host, port and model before Send. Display the full base URL at confirmation. Disable unsupported sampling, thinking, hardware and agent controls while using API. Explicitly opening a local model in Chat selects Local.
- Replace all local-only Send guards in UI and ViewModel with route readiness. Controller rechecks readiness, consent and revision atomically before accepting a prompt. Preserve the composer on rejection. Block edits, route changes and model handoffs while busy or awaiting approval. Separate transcripts and drafts by route and revision. Clear invalidates history. Never restore remote consent after process restart.

### Destination policy

- Accept an absolute API root such as `https://api.example.org/proxy/v1/`. Preserve the prefix, normalize the trailing slash, append `chat/completions` once and reject an already complete operation URL. Reject ambiguous authorities, backslashes, control characters, userinfo, query, fragment and invalid ports before use. Disable redirects, caching, automatic retries and body/header logging. Use platform TLS verification.
- HTTP starts off. Allow only `localhost` pinned to loopback, `127.0.0.1`, `[::1]` or canonical dotted decimal IPv4 in `10.0.0.0/8`, `172.16.0.0/12` or `192.168.0.0/16`. Reject alternate numeric encodings, link-local, public addresses and LAN DNS names for HTTP. Connect directly without proxies. Bind session consent to the canonical base URL and revision. Show the plaintext risk before accepting a key for HTTP. Reconfirm after destination changes and restart.
- **Android feasibility check first.** The existing [network security configuration](../../androidApp/src/main/res/xml/network_security_config.xml) only permits loopback HTTP. Standard Android OkHttp cannot assume a runtime LAN exception. Keep the base policy and `NetworkSecurityConfigTest` intact. Prototype a dedicated streaming HTTP transport for validated LAN literals only, using a maintained client with explicit per-connection controls. It must accept only an approved destination, honor OS permissions and support cancellation. Verify a real phone-to-workstation stream before committing to a dependency. If infeasible, bring the platform tradeoff back for review. Do not widen global cleartext access or silently drop Android LAN support.
- See Android’s [network security configuration](https://developer.android.com/privacy-and-security/security-config) and [local network permission guidance](https://developer.android.com/privacy-and-security/local-network-permission). Handle denied network access with a safe explanation and no retry.

### Wire protocol and lifecycle

Use the [Chat Completions contract](https://platform.openai.com/docs/api-reference/chat/create). No discovery calls. Send `Content-Type: application/json`, `Accept: text/event-stream` and optional `Authorization: Bearer …` only to the chosen server.

```json
{"model":"example-model","stream":true,"messages":[{"role":"user","content":"Hello"}]}
```

1. Construct history from successful API exchange pairs only, followed by the current user text once. Keep a separate success ledger because `ChatTurn` alone cannot identify every failed pair. Exclude local prompts, tool metadata, reasoning and cancelled turns. Reject requests over 1 MiB encoded with a clear-chat suggestion.
2. Decode UTF-8 incrementally, handle CR/LF/CRLF, comments and blank-line SSE dispatch. Review `McpSseParser` framing for reuse without changing MCP behavior. Read choice zero `delta.content`, ignore role-only, usage-only and empty deltas. Reject tool requests and error envelopes. Finish once on `[DONE]` or a normal finish reason with clean EOF. Treat length limits as marked partial output. Reject empty answers, malformed JSON and unexplained EOF.
3. Cap a framed event at 256 KiB and cumulative response at 4 MiB. Start with a 15 s connect and 90 s idle timeout. Reuse Chat batching and Markdown. Keep hardware telemetry absent. Map 401/403, 404, 429, 5xx, TLS, permission, timeout and protocol errors to safe actions. Never surface raw exception text or response bodies as diagnostics.
4. Stop cancels the network operation during headers or body reads. Follow AGENTS.md for OkHttp enqueue, cancellation and response ownership. Gate all callbacks by turn and revision. Flush visible partial text once, exclude it from history and release the busy state. Never replay on disconnect.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

| Wave | Task | Owned paths | Depends on |
|---|---|---|---|
| 1 | T-01 Android LAN feasibility and policy tests | `androidApp/**`, `gradle/libs.versions.toml` | Gate 1 |
| 2 | T-02 Session, destination and streaming contracts | `shared/src/**` | T-01 |
| 3 | T-03 Wire protocol and HTTP fixtures | `jvm-services/**` | T-02 |
| 3 | T-04 Shared UI and ViewModels | `composeApp/**` | T-02 |
| 4 | T-05 Android storage, transport wiring and UI tests | `androidApp/**` | T-03, T-04 |
| 4 | T-06 Desktop storage, wiring and smoke tests | `desktopApp/**` | T-03, T-04 |
| 5 | T-07 User guidance and verification | `README.md`, `docs/DEVELOPER_SETUP.md` | T-05, T-06 |

## 4. Verification & Test Strategy

| Criteria | Evidence required |
|---|---|
| AC-1, AC-4, AC-9 | Fake local engine and recording API client, offline regression suite, compact and expanded Compose tests including zero installed models and attempted agent activation |
| AC-2, AC-6 | Platform store restart, replacement, failure and forget tests. Controller tests with distinct sentinel text per route, failed turn, draft and revision |
| AC-3, AC-11 | Table tests at each subnet boundary, redirect trap and proxy isolation. Retain Android XML assertions. Stream from a controlled private LAN server on Android hardware and Desktop with consent granted, denied and reset |
| AC-5, AC-7, AC-8 | MockWebServer request captures, split bytes, slow headers and bodies, Stop, duplicate send, late data, EOF, error and size-limit fixtures. Verify redaction using synthetic secrets |
| AC-10 | Follow both setup examples with fixture credentials and compare documented controls and limitations against the UI |

Use Robolectric API 34 with a fake engine. Run compact layout checks at 412 dp and dialog interactions at 840 dp, with narrow dialogs checked on hardware. Use the serialized offline environment in [AGENTS.md](../../AGENTS.md). Compile test classes for all five modules, then run `:shared:jvmTest :jvm-services:test :composeApp:desktopTest :desktopApp:test :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug`. CI must require no live provider, paid account or real secret.

## 5. Risks & Rollback Plan

Providers vary in stream termination and supported fields. Keep the initial request minimal and report unsupported responses clearly. Private addressing cannot guarantee a trusted network. Recommend HTTPS even on a LAN. If a regression ships, disable API selection, cancel outstanding requests, revoke consent and retain a way to forget credentials. Local sessions and installed models require no migration.
