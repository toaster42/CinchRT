# SPEC-012: OpenAI-compatible inference for Chat

- **Status**: `gate1_approved`
- **Target Project**: `.`
- **Owner / Requester**: User
- **Created**: 2026-12-24
- **Track**: feature
- **Technical spec**: [Implementation and verification](SPEC-012-openai-compatible-inference-tech-spec.md)

## 1. Problem Statement

Chat requires an installed, loaded LiteRT model. Someone running a model server on their workstation or paying for a hosted model should be able to use that capacity in CinchRT without downloading model weights. The user must know where each prompt goes before sending it.

## 2. Target Users & Context

Android phone and tablet users and Windows, Linux and macOS Desktop users who have an API base URL and model ID. Existing local users must retain offline Chat without setup or an account.

## 3. Scope

### In Scope

- One editable OpenAI-compatible Chat Completions connection with optional bearer key, shared across Chat sessions on this installation.
- Manual Local / API selection, multi-turn text streaming, Stop, clear errors and a visible destination on compact and expanded screens.

### Public Docs & Project Page Impact

Update `README.md` for availability, limits, privacy and Phase 4 progress. Add hosted and local setup, compatibility and troubleshooting to `docs/DEVELOPER_SETUP.md`. Ship these changes with implementation.

### Roadmap Alignment Check

- **Roadmap File**: [factory/knowledge/ROADMAP.md](../knowledge/ROADMAP.md)
- **Matches Existing Roadmap Item?**: Yes, Phase 4 hybrid inference
- **Classification**: `roadmap_feature`
- **Roadmap Spec Number Adjustment**: None. SPEC-012 follows SPEC-011.

### Non-Goals (Explicitly Out of Scope)

Automatic fallback, provider discovery, multiple saved profiles, remote benchmarks, agent or MCP execution over the API, attachments, reasoning traces, the Responses API and vendor-specific extensions.

## 4. Functional Requirements & User Stories

1. **Configure once.** From Models, open API settings, enter a base URL including any version prefix, a model ID and an optional masked key. Save validates locally. Chat links to setup when no connection exists.
2. **Choose before sending.** Chat starts in Local on every app launch. Selecting API shows the destination, model and a disclosure that messages and replies in this API conversation go to that server and may incur charges. Confirm before enabling Send. Saving alone never selects API.
3. **Keep conversations separate.** Switching opens a separate transcript and composer. Switching back restores the previous one in memory. Replacing a connection or forgetting it warns before discarding its conversation and draft. Cancel keeps both. Clear Chat resets only the selected conversation.
4. **Stay in control.** Read streaming Markdown, stop generation, correct a configuration error or return to Local. A failed request never changes destination or resends automatically.

## 5. Acceptance Criteria (Testable)

- **AC-1**: Fresh install and restart select Local. Launch, configuration, switching and local generation make zero inference API requests. Existing LiteRT chat, agent approvals and benchmarks still work offline.
- **AC-2**: Both platforms support save, edit, restart and forget. Whitespace-only model IDs, malformed URLs and invalid keys fail safely. Forget erases settings and key. Changing the base URL invalidates the previous key even on the same host.
- **AC-3**: HTTPS works with normal certificate validation. HTTP requires explicit consent for the exact loopback or private LAN connection. Reject other cleartext hosts, credentials in URLs, query strings, fragments and redirects. A redirect target receives zero requests.
- **AC-4**: At 412 dp and 840 dp, with no installed model, a user can reach setup, cancel activation without sending, confirm API mode, see host and model beside Chat controls and send. Local still requires a loaded model.
- **AC-5**: A fixture records exactly one POST per send to the configured prefix plus `/chat/completions` with model, stream enabled and ordered role messages. Authorization is absent for a keyless server. A second turn includes the first successful exchange exactly once.
- **AC-6**: Switching, editing, clearing and cancelling never transfer drafts, local messages, other endpoints’ history, hidden reasoning, tool traces or incomplete exchanges into subsequent requests. Confirmed replacement starts empty and requires fresh activation.
- **AC-7**: Split UTF-8 and SSE frames render incrementally before completion. Stop cancels a pending or streaming request, retains marked partial output, restores Send and prevents late updates. Double Send cannot start a second stream.
- **AC-8**: Authentication, rate limit, server, timeout, malformed stream and premature disconnect fixtures show actionable sanitized errors without replay. Sentinel keys and raw error bodies never appear in logs, diagnostics, exports or visible errors.
- **AC-9**: API mode disables agent and local-only controls with an explanation. A tool-call response executes nothing. Remote turns never report local hardware metrics. Switching back preserves local settings and the loaded model.
- **AC-10**: Both public docs include a working example configuration with placeholders, the data disclosure, protocol limits and the distinction between device loopback and a workstation on the LAN.
- **AC-11**: On Android and Desktop, a user can stream from an HTTP server at a private IPv4 address such as `http://192.168.1.20:8080/v1`. Warn that anyone on the network path could read or change messages and see any bearer key. Declining sends nothing. Changing the destination or restarting requires fresh consent. Existing non-inference clients retain their cleartext restrictions.

## 6. Security, Privacy & Operational Requirements

Only the user can define a destination. Store keys separately using platform-protected storage. Never include workspace content implicitly. Disable connection changes during a generation or pending approval. Bound request sizes and stream buffers. Never silently truncate history or retry a potentially billable request.

## 7. Open Questions & Decisions

Confirmed scope is Chat only on Android and Desktop, with explicit switching and opt-in private LAN HTTP. Proposed limits are one saved connection and literal RFC 1918 IPv4 addresses for cleartext LAN servers. Use HTTPS for LAN hostnames and other non-loopback addresses.

## 8. Gate 1 Approval

- **Approved By**: Pending
- **Approved At**: Pending
- **Run ID**: Pending
