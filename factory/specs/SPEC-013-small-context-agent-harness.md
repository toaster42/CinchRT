# SPEC-013: Small-context agent harness

- **Status**: `gate1_approved`
- **Target Project**: `.`
- **Owner / Requester**: Astra / Neon, Track A
- **Created**: 2026-12-25
- **Track**: minor_patch

## 1. Problem Statement

Dropping history cannot fit three large observations into the current 12,000-character target. Six rounds can dispatch many more than six actions. A model can claim success after a failed check. Measure actual outcomes and bound work before dispatch.

## 2. Target Users & Context

Android and desktop developers investigating build failures with a single loaded local model and one active turn. See the [review](../../docs/HARNESS_DEVELOPMENT_REPORT.md), [plan](../../docs/SMALL_CONTEXT_IMPLEMENTATION_PLAN.md) and [technical contract](SPEC-013-small-context-agent-harness-tech-spec.md).

## 3. Scope

### In Scope

Phases 0–1 establish a scripted baseline, shared embedded fixtures, evaluation records and turn-local capture. Phases 2–3 add summaries, retrieval, timeline integration, planning, limits and terminal accounting.

### Domain scenarios and design decisions

An omitted diagnostic may still be readable from captured text. A producer-clipped diagnostic is unavailable unless an explicit source continuation exists. A guest edit changes only staged bytes. See [glossary](../knowledge/GLOSSARY.md).

### Public Docs & Project Page Impact

README.md and the two linked design documents. Preserve dated baseline findings and distinguish simulated limits from observed device results.

### Roadmap Alignment Check

- **Roadmap File**: `factory/knowledge/ROADMAP.md`
- **Matches Existing Roadmap Item?**: No
- **Classification**: minor_patch
- **Roadmap Spec Number Adjustment**: None, no later IDs reserved.

Target the next patch after the active release. This work extends the shipped agent loop outside the scheduled hybrid inference and layout work.

### Non-Goals (Explicitly Out of Scope)

Phases 4–6, persistent memory, concurrency, new runtime integration, WebView benchmarks, model downloads, warm sessions, remote tools and changing defaults.

## 4. Functional Requirements & User Stories

As a developer I can locate the real error without repeating a command, inspect a proposed diff, deny or approve it and check the resulting file. I can see when evidence is incomplete and why a turn stopped. As an evaluator I can compare identical tasks without persisting their contents.

## 5. Acceptance Criteria (Testable)

- **AC-1**: Run identical fake-engine scripts through both strategies in disposable workspaces without network, shell or model downloads. Record prompt sizes, calls, approvals, terminal state and final bytes. Reject confident prose after failed verification. Characterize three large observations without history and multi-call output independently of bounded assertions.
- **AC-2**: Generate 400 noisy lines with an early decoy, non-ASCII path, oversized line and decisive error after character 4,000. Recover its exact location and the shifted location after an edit. Pass only with the expected diff and a passing check after the last edit.
- **AC-3**: Require canonical v1 callId, STARTUP_ERROR versus ERROR, NONE for absent streams, stream coverage and non-null mutatedPaths. Round-trip the v1 execution fixtures for success, nonzero exit, timeout, cancellation, combined serial and clipping. Reject contradictory shapes and byte counts. Preserve unknowns and simultaneous producer and store limits.
- **AC-4**: Round-trip the evaluation JSONL contract with nullable model and inference IDs for unloaded rows, runtimeId, contextWindowRequested/Verified/Simulated, fractional firstCallMs, absolute and native-relative PSS in MiB, modelResumed, explicit provenance and independent verdicts. Exclude prompts, output, secrets, paths and reasoning. Existing benchmark reports and probe tests remain compatible.
- **AC-5**: Snapshot Legacy (default) or Bounded once per local agent turn. Legacy prompt bytes stay unchanged. Neither ordinary chat nor API requests gain traces, tools or local context. Never replay actions or switch strategies mid-turn.
- **AC-6**: Capture immutable sanitized records before shortening. Reject duplicate IDs. Enforce 1,048,576 UTF-8 bytes and 128 records per turn without evicting accepted text. Expose incomplete capture at exhaustion, distinguish preview shortening and never rerun clipped commands.
- **AC-7**: Close the store on success, failure, cancellation and workspace switch. Reusing T1 in a second turn cannot expose earlier data. Isolated guest changes leave host revision intact, approved writes stale affected paths and unknown host effects stale all workspace evidence.
- **AC-8**: Summarize short safe results verbatim and long commands, reads, searches, diffs, patches and opaque tools deterministically without inference. Preserve contradictory diagnostics, source ranges, continuation and unknowns. Never infer success from missing status.
- **AC-9**: Recover off-preview evidence via read_trace and literal search_trace. Reassemble exact CRLF, emoji and long lines without gaps or repeats. Test empty, clipped and final pages, invalid or mismatched cursors, query and page bounds, and progress or typed failure.
- **AC-10**: Reject reserved-name collisions. Native and text calls see the same turn registry, strict approval and timeline entries. Charge invalid and repeated lookups, link pages to their source and create no recursive records.
- **AC-11**: Force dryRun=true for previews and false for authorized writes including session trust. Recheck revision and budgets after waiting. Denial, stale proposals and cancellation leave files unchanged. Untrusted evidence grants no authority.
- **AC-12**: Publish capabilities only after successful load on both platforms. Refresh on fallback or switch and clear on unload. Distinguish configured and verified windows, counting provenance and enforceable generation controls. Stop on unsupported capacity.
- **AC-13**: Check the complete rendered request before every dispatch at simulated 2,048, 4,096 and 8,192 windows. Allow 2,816 input tokens in the specified 4,096 profile. Mandatory overflow yields INPUT_TOO_LARGE and zero dispatches for that request.
- **AC-14**: Independently exercise all six budget dimensions. With one action left in a two-call batch execute only the first. Count preview and commit once, exclude approval wait and accept a final answer at the boundary.
- **AC-15**: Publish cumulative TurnUsage and typed StopReason through loop and chat state on every exit. Preserve missing metrics and cancellation while waiting. Never equate FINAL_ANSWER with a passed fixture.
- **AC-16**: Document experimental scope, limits, evidence lifetime and rollback in README.md and reconcile both design documents with verified behavior. Keep Legacy default pending device trials.

## 6. Security, Privacy & Operational Requirements

Keep WorkspacePathConfiner, native approvals and InlineDiffPreview authoritative. Stage revision-bound copies only. Revalidate returned proposals before approval and execution. No privileged host bridge. Keep sanitized evidence in memory and allowlist telemetry. Preserve one-shot transport and clean up in finally.

## 7. Open Questions & Decisions

No unresolved questions. Proposed v1 names, limits and wave order are fixed in the technical contract for joint Gate 1 review.

## 8. Gate 1 Approval

- **Approved By**: Pending
- **Approved At**: Pending
- **Run ID**: Pending
