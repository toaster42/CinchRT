# Technical Spec: SPEC-013 — Small-context agent harness

- **Linked PRD**: `factory/specs/SPEC-013-small-context-agent-harness.md`
- **Status**: `draft`
- **Target Project**: `.`
- **Stack Profile**: detect_stack.ps1 detected Android, Kotlin, Java and Gradle, host_hint=t3_code. Use AGENTS.md module checks over generic build -x test and test.

## 1. Architecture Overview

ChatSessionController snapshots strategy and registry for a local agent turn. AgentLoopController.runTurn owns TurnContext (turn, workspace, revision, TraceStore, counters, clock). Legacy remains the control. Bounded records tool evidence before AgentPromptBuilder renders observations. Close in finally on all exits, invalidate immediately on workspace replacement and ignore late callbacks. No SDK types in shared commonMain. Keep the existing LiteRT 0.19.1 isolation.

## 2. Interfaces, Data Models & Contracts

### Shared wire proposal

Kotlin properties and JSON keys match exactly. Serialize defaults and explicit nulls, enum names as written, UTF-8, schemaVersion = 1. Long denotes a nonnegative integer except exitCode is a signed Int. One evaluation object per line.

```text
ExecutionResult
  schemaVersion: Int
  callId: String
  status: EXITED | TIMED_OUT | CANCELLED | STARTUP_ERROR | ERROR
  exitCode: Int?
  streamMode: SEPARATE | COMBINED | NONE
  stdout: CapturedStream?
  stderr: CapturedStream?
  combined: CapturedStream?
  workspaceEffect: ISOLATED | KNOWN_PATHS | UNKNOWN_MUTATION
  mutatedPaths: List<String>
CapturedStream
  text: String
  capturedBytes: Long
  totalBytes: Long?
  truncated: Boolean?
  coverage: COMPLETE | LIMITED_BY_PRODUCER | UNKNOWN
StoredStreamCoverage (local only, keyed by stdout, stderr or combined)
  retainedBytes: Long
  storeCoverage: COMPLETE | LIMITED_BY_STORE
  previewShortened: Boolean
```

Require nonblank callId. NONE has all three streams null. STARTUP_ERROR distinguishes failure before execution from ERROR. EXITED with observed 0 succeeds at process level only. Nonzero is an observed exit. Null exit never implies success. Timeout, cancellation and transport failure retain partial output and null exit absent an observed code. SEPARATE sets combined null and carries both observed streams, COMBINED sets stdout and stderr null. Never synthesize a missing channel. Count captured text as UTF-8 before local redaction. Known total must be at least capturedBytes. COMPLETE requires truncated=false and equal totals if known, LIMITED_BY_PRODUCER requires true and a larger total if known, UNKNOWN requires null truncation and unknown total. Store coverage compares retained to sanitized bytes offered independently per stream. Preserve producer flags when both limits apply. Only KNOWN_PATHS carries a nonempty list of validated workspace-relative host paths, otherwise mutatedPaths is empty.

Fixture matrix uses separate exit 0, exit 2 with diagnostic, timeout with partial stdout, cancellation with no bytes, combined serial with unknown exit and coverage, and clipped combined "é" (2 of 5 bytes) with zero remaining store space. Include invalid mixed modes and impossible totals. Keep v86/Termux 2,048 default and 8,192 max bytes per stream. Defer any 32 KiB combined trial until bridge and timeline memory, backpressure, UTF-8 chunking and cancellation are measured.

```text
EvaluationRecord
  schemaVersion: Int
  runId: String
  taskId: String
  fixtureRevision: String
  strategy: Legacy | Bounded | null
  modelId: String?
  runtimeId: String
  inferenceBackendId: String?
  contextWindowRequested: Int?
  contextWindowVerified: Int?
  contextWindowSimulated: Int?
  approvalMode: HitlApprovalMode?
  limits: TurnLimits?
  result: PASS | FAIL | INCONCLUSIVE
  stopReason: StopReason?
  usage: TurnUsage?
  elapsedMs: Long
  firstCallMs: Double?
  livePssMiB: Double?
  retainedPssMiB: Double?
  liveVsNativePssMiB: Double?
  retainedVsNativePssMiB: Double?
  modelResumed: Boolean?
TurnLimits
  maxRounds: Int
  maxGenerations: Int
  maxExternalActions: Int
  maxRetrievals: Int
  maxCumulativeTokens: Long
  maxActiveMs: Long
TurnUsage
  rounds: Int
  generations: Int
  externalActions: Int
  retrievals: Int
  duplicatePages: Int
  approvals: Int
  rejections: Int
  prefillTokens: Long?
  prefillProvenance: measured | estimated | unavailable
  decodeTokens: Long?
  decodeProvenance: measured | estimated | unavailable
  activeMs: Long
StopReason
  code: FINAL_ANSWER | INPUT_TOO_LARGE | UNSUPPORTED_CAPACITY | BUDGET_EXHAUSTED | CANCELLED | ENGINE_FAILURE
  dimension: ROUNDS | GENERATIONS | EXTERNAL_ACTIONS | RETRIEVALS | CUMULATIVE_TOKENS | ACTIVE_TIME | null
```

Use existing STRICT_ASK_ALL, AUTO_READ_GATE_MUTATING or SESSION_TRUST. Only runtime-only trials may omit agent data via null. Legacy limits may be null. dimension is required only for BUDGET_EXHAUSTED. Use opaque run IDs and catalog identifiers, never free-form arguments or exception strings. runtimeId identifies execution (including N native-only and B WebView baseline), inferenceBackendId identifies the actual model delegate. Keep 4,096 and 8,192 series separate. Unloaded runtime rows may omit model and delegate. Divide dumpsys KiB by 1024 for MiB and subtract matched native values for signed deltas. Device-only fields are null for scripts. No raw ExecutionResult in JSONL.

### Evidence and retrieval

TraceRecord carries local id, callId, tool, status, errorCode, safe metadata, sanitized immutable text, coverage and revision. Keep approval IDs separate. Allow only validated relative path, range, count and exit metadata. Redact before storage, exclude credentials, approval internals and hidden reasoning, delimit data in prompts. Share safe immutable text with UI where possible. Bound metadata separately (1 KiB per record), measure index overhead separately. Store complete Unicode prefixes within the payload cap. At record cap return status and incomplete coverage without allocating a handle. Never evict or mutate accepted records. Mark stale through revision metadata outside records. No global or path lookup. Host commits advance revision, unknown mutations invalidate all workspace facts, ISOLATED implies no host effect and gives no security guarantee. Preserve distinct preview, rejection, failure and committed events.

ToolResultSummarizer returns Observation(sourceId, facts, excerpts, hasMore, sourceContinuation). Prefer exact compiler errors, conflicting lines and final status, actual read ranges, match counts and paths, diff hunks and validated/applied state. Unknown formats get bounded labeled excerpts. Continue files by returned source lines only.

Reserve both names before registry overwrite. Overlay AgentTool instances for Bounded and use one snapshot for schemas, extraction and dispatch. Read-only risk honors STRICT_ASK_ALL. read_trace(id, startLine?, cursor?, limit?) and search_trace(id, query, cursor?, limit?) return id, from, to, text, next and coverage. Preserve original delimiters, one-based lines, default 20, range 1–60, literal case-sensitive query 1–256 Unicode scalars, one hit per matching line, no surrounding lines. Bound each page by available evidence allowance. Opaque cursor binds store, record, operation, query and intra-line offset. Reject cursor plus startLine. Advance by whole scalars or return INVALID_CURSOR, INVALID_ARGUMENT, UNKNOWN_TRACE or PAGE_TOO_SMALL. Final/empty next is null. Show duplicate page hints, source link and status on timeline without indexing retrieval output.

### Dispatch

ContextCapabilities includes contextWindowRequested, contextWindowVerified, runtimeId, inferenceBackendId, counting method, template overhead and support for combined/separate thinking and output controls. Publish against the loaded model identity. Use the minimum applicable window including simulation, require a tested conservative profile if unverified. Subtract overhead, margin and effective generation reserve once (combined cap or sum of separate caps). Derive per-call settings without touching preferences. Mark unenforceable profiles experimental. For 4,096 subtract 1,024 and 256. Prefer tokenizer, otherwise calibrate conservative estimates against observed prefill.

ContextManager.plan pins instructions, current user request, constraints, required schemas and latest decisive error or rejection. Fit task facts, excerpts, index and history. Drop oldest history, duplicate excerpts, unrelated schemas then old observations. Recount actual serialized labels and separators each pass. Remove a whole optional item or stop with shortening guidance. No legacy fallback.

Script defaults in TurnLimits order are 6, 7, 8, 4, 28,672 and 120,000 ms. Reserve final generation where feasible. Count a tool-bearing batch once, each generation at dispatch and each logical call at admission including invalid retrievals. Check before every batch member, preview and commit. Resume monotonic deadline after approval and recheck path, revision and remaining limits without double charging. Bound in-flight work by remaining active time. Reserve input plus maximum decode against cumulative allowance before dispatch, reconcile actual usage or retain conservative debit if missing. Never sum rates. Any unavailable component makes its total null, otherwise any estimate marks aggregate estimated. Keep terminal accounting on cancellation and propagate cancellation.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Serial dependencies W1 → W2 → W3 → W4 → W5 → W6. Paths below use existing module packages. Update exhaustive consumers with each interface change.

| Milestone | Wave | Ownership and test oracle |
|---|---|---|
| 1 | W1 Phase 0 | shared benchmark/EvaluationRecord, agent/context/ExecutionResult and commonTest agent scripts beside AgentLoopControllerTest. AC-1–4 compare bytes, golden JSON and independent verdicts. |
| 1 | W2 Phase 1 | shared agent/context/TraceStore, AgentLoopController, ChatSessionController and ToolContracts. AC-5–7 compare legacy snapshots, stale IDs, redaction and capacity boundaries. |
| 2 | W3 Phase 2 | shared summarizer, trace tools, AgentPromptBuilder, ToolCallExtractor, jvm-services DynamicToolRegistryManager and Compose ToolCallTimelineCard. AC-8–11 compare exact pages, policy events and file bytes. |
| 2 | W4 Phase 3 | shared EngineContracts, ContextManager, prompt rendering, jvm-services runtime adapters and both app containers. AC-12–13 spy on load lifecycle and actual dispatch sizes. |
| 2 | W5 Phase 3 | shared AgentContracts, AgentLoopController and chat state. AC-11, AC-14–15 use virtual clock, event counters and cancellation tests. |
| 2 | W6 Integration | Both platform test suites, README and linked docs. AC-1–16 rerun matched scripts, verify docs against results and rollback. |

## 4. Verification & Test Strategy

After Gate 1 follow Factory T3 checkpoints. For each oracle above capture a failing assertion against missing behavior or controlled regression before green. Preserve baseline observations separately. Record fresh commands, exits, suite counts and AC evidence. Use AGENTS.md cached gradle.bat environment with JDK 17, offline Robolectric API 34, fake inference and Skiko path. Append `"-Pkotlin.compiler.execution.strategy=in-process" --max-workers=1 --no-daemon --offline` to each serial invocation.

1. `:shared:jvmTestClasses :jvm-services:testClasses :composeApp:desktopTestClasses :desktopApp:testClasses :androidApp:compileDebugUnitTestKotlin`
2. `:shared:jvmTest --rerun :jvm-services:test --rerun :composeApp:desktopTest --rerun :desktopApp:test --rerun :androidApp:testDebugUnitTest --rerun`
3. `:androidApp:lintDebug :androidApp:assembleDebug`

Require independent review and QA, zero unauthorized writes, stale reads, undisclosed clipping or deterministic failures. Only then issue verification-passed.json and prepare release-packet.md with deviations and docs reconciliation for Gate 2.

## 5. Risks & Rollback Plan

Store limits exclude producer and UI allocations. Scripts cannot prove native enforcement, latency, model survival or memory safety. Keep trials opt-in after W5 and require matched device evidence before changing defaults. Select Legacy for new turns only. Never reset a running guest or replay a write.
