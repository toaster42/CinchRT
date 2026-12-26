# Small-context agent implementation plan

Proposed for CinchRT at `c583392` · 25 December 2026 · [Harness development review](HARNESS_DEVELOPMENT_REPORT.md)

## Implementation status

[SPEC-013](../factory/specs/SPEC-013-small-context-agent-harness.md) implements the experimental Phases 0–3 path for scripted local agent turns. The original proposal, source references and checklists below describe the starting revision. Device calibration, rollout and Phases 4–6 remain separate work.

| Area | Current behavior |
| --- | --- |
| Evaluation | [ScriptedHarnessTest](../shared/src/commonTest/kotlin/com/cinchrt/shared/agent/ScriptedHarnessTest.kt) exercises a disposable build fixture. [ExecutionResult](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/context/ExecutionResult.kt) represents separate, combined or absent streams. [EvaluationRecord](../shared/src/commonMain/kotlin/com/cinchrt/shared/benchmark/EvaluationRecord.kt) defines separate v1 JSONL rows with an independent verdict, runtime and delegate IDs, token provenance and optional device measurements in MiB and milliseconds. Raw tool output stays outside these rows. |
| Evidence | Each Bounded turn has a 128-record, 1 MiB UTF-8 payload allowance. The store records producer clipping and local retention separately. A short preview can still reference a complete record. Workspace changes cancel the turn, edits invalidate affected evidence and unknown mutations invalidate workspace-dependent records. Indexes, producer buffers and timeline history consume additional memory. |
| Retrieval | `read_trace` and literal `search_trace` use one-based lines, a default of 20 and a maximum of 60 per page. Pages may shrink to fit the next request. Cursors expire with the turn. Invalid and duplicate lookups consume budget. Strict approval applies to these read-only calls. |
| Planning | [ContextManagerTest](../shared/src/commonTest/kotlin/com/cinchrt/shared/agent/context/ContextManagerTest.kt) exercises simulated windows of 2,048, 4,096 and 8,192. The fake profile uses UTF-8 byte length as a conservative estimate for its whitespace counter. With default generation settings the 4,096 profile reserves 1,024 for combined generation, 128 for template overhead and 128 for safety, leaving 2,816 for the fully rendered prompt. Mandatory overflow stops with `INPUT_TOO_LARGE`. |
| Execution | Defaults are six tool rounds, seven generations, eight external actions, four retrievals, 28,672 cumulative tokens and 120,000 active milliseconds. Approval wait is excluded. Preview and authorized commit share one action. `BUDGET_EXHAUSTED` identifies the limiting dimension. Missing telemetry stays unknown. |

For a developer trial, inject `AgentStrategy.Bounded` with a loaded `FakeInferenceEngine`. The Android and desktop LiteRT adapters report requested capacity and the active delegate. They do not establish an effective window or enforceable combined versus separate thinking limits. Bounded returns `UNSUPPORTED_CAPACITY` before dispatch on these unverified profiles. Keep `AgentStrategy.Legacy` as the default until matched device trials justify a change. Roll back by selecting Legacy for subsequent turns only. Never restart a running turn or replay its actions.

## Decision and scope

Build a bounded working context for local agent mode on Android and desktop. Keep each tool's captured evidence separate from the short observation sent to the model. Let the model retrieve exact excerpts when necessary. Have the harness choose useful excerpts automatically so a small model can often finish without learning a new retrieval protocol.

**First release target.** A local model can investigate a failed build, read a diagnostic beyond the original preview, propose an approved edit and check the result within a small configured context. Every generation gets a measured or explicitly estimated input budget. The user can still inspect what happened. Use one loaded model, one active turn and the existing approval path.

A task initially lasts one user turn, including all tool rounds. A follow-up gets ordinary conversation history, never live handles from an earlier turn. Defer cross-turn task resumption, disk storage, embeddings, extra model calls for summarization and concurrent agents. Keep remote API chat and ordinary local chat unchanged. All numeric limits below are experimental starting points.

## Current seams to change

| Existing code | Current behavior | Planned responsibility |
| --- | --- | --- |
| [AgentLoopController](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt#L104) | Accumulates observation strings, counts batches, keeps latest telemetry | Own a turn context, account for every dispatch and record structured outcomes |
| [AgentPromptBuilder](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentPromptBuilder.kt#L56) | Drops history until 12,000 characters or history is empty | Render the selected sections and check the final serialized request |
| [AgentContracts](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentContracts.kt#L69) and [timeline](../composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/ToolCallTimelineCard.kt#L288) | Each chat trace carries output displayed directly | Keep approval and diff behavior, add evidence and coverage metadata |
| [ToolContracts](../shared/src/commonMain/kotlin/com/cinchrt/shared/tools/ToolContracts.kt#L41) and [workspace tools](../shared/src/commonMain/kotlin/com/cinchrt/shared/tools/WorkspaceTools.kt#L180) | Results include output and metadata. Some producers already limit content | Describe exactly what was captured and how to obtain more |
| [EngineContracts](../shared/src/commonMain/kotlin/com/cinchrt/shared/engine/EngineContracts.kt#L10) and [LiteRT adapter](../jvm-services/src/main/kotlin/com/cinchrt/app/runtime/LiteRtLmBackendEngineFactory.kt#L55) | Load request defaults to 16,384 tokens. Output and thinking settings each default to 4,096. The engine interface exposes no active window | Supply the active runtime limits and counting capabilities to agent mode |
| [ChatSessionController](../shared/src/commonMain/kotlin/com/cinchrt/shared/chat/ChatSessionController.kt#L741) | Creates a loop for each local agent turn | Select strategy, own cleanup, publish usage and stop reason |

## Execution order

Land each increment behind one internal strategy selector, `Legacy` or `Bounded`. Snapshot the choice when the turn begins. Keep legacy as the baseline through device evaluation. Never switch strategies or replay calls automatically halfway through a turn.

### 0. Capture the baseline and define the evaluation fixture

- [ ] Add a scripted task harness beside [AgentLoopControllerTest](../shared/src/commonTest/kotlin/com/cinchrt/shared/agent/AgentLoopControllerTest.kt). Use the existing fake engine and a disposable workspace. Capture rendered prompt sizes, action counts, final file bytes, approvals and terminal outcome. Keep raw prompts in test memory only.
- [ ] Create a 400-line build fixture with repetitive noise, a misleading early warning and the decisive diagnostic after character 4,000. Add a second version with a changed line number after an edit. Include a long single line and non-ASCII paths.
- [ ] Record legacy behavior for three large observations with no conversation history, a response containing multiple calls, and a failed verification followed by confident prose. Assert the new strategy independently so temporary baseline tests do not require preserving defects.
- [ ] Add a separate evaluation record alongside [benchmark contracts](../shared/src/commonMain/kotlin/com/cinchrt/shared/benchmark/BenchmarkContracts.kt). Preserve the existing JSON probes and historical reports. Include strategy, task ID, model, backend, limits, approval mode, result, counts, timing and measurement provenance.

**Exit condition.** Both strategies can run the same scripted scenario. A fixture verifier determines success independently of the assistant's wording. No real shell command or model download is required in CI.

### 1. Separate evidence from observations

Add shared Kotlin types under `shared/src/commonMain/kotlin/com/cinchrt/shared/agent/context/`. Use common Kotlin collections and injected clocks. Keep platform storage and SDK classes outside this package.

| Proposed type | Minimum fields or operations |
| --- | --- |
| `TurnContext` | Turn identity, workspace identity, evidence store, task state, counters, current workspace revision |
| `TraceRecord` | Local ID, originating call ID, tool, result status, error code, permitted metadata, captured text, coverage, revision |
| `Observation` | Source ID, concise facts, exact excerpts with ranges, remaining evidence flag, optional source continuation |
| `TraceStore` | Append immutable record, describe, read bounded slice, search literal text, close |
| `TurnUsage` | Generations, rounds, actions, retrievals, prefill, decode, active elapsed time, estimated or missing metrics |
| `StopReason` | Final answer, input too large, budget exhausted with dimension, cancelled, engine failure |

- [ ] Create the store inside `runTurn`. Use short model-facing IDs such as `T17` mapped only within that store. Keep existing approval call IDs independent. Release the index in `finally` on completion, cancellation and failure. Invalidate it on workspace changes. Never resolve by global ID or file path.
- [ ] At [tool completion](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt#L590), create a record before shortening the observation. Share the immutable text with the existing UI trace where possible. Keep rejection, failure, preview and committed write distinct. Never treat a dry run as a change.
- [ ] Define coverage as complete, limited by producer, limited by store, or unknown. Separate a shortened prompt preview from incomplete capture. Preserve existing producer caps. For files, use returned line metadata to request the next source range. For a clipped command, report missing output honestly and never rerun it just to paginate.
- [ ] Start with a 1 MiB UTF-8 payload allowance per turn and a record count cap. Count index overhead separately in memory measurements. Preserve accepted records unchanged. When capacity runs out, retain bounded status and mark new evidence incomplete. Avoid copying large strings into state, logs or persisted benchmark reports. This allowance does not bound the existing chat UI or producer allocations.
- [ ] Apply existing redaction rules before model-visible storage. Allowlist metadata. Do not store credentials, hidden reasoning or approval internals in retrievable text. Keep tool evidence visibly delimited as data. Model summaries cannot authorize actions.

**Exit condition.** Exact captured text survives preview shortening. Tests cover duplicate IDs, unknown coverage, capacity exhaustion, cancellation, workspace replacement and two consecutive turns with the same local ID. No stale handle reaches prior data.

### 2. Add deterministic summaries and paginated retrieval

- [ ] Implement `ToolResultSummarizer` as pure functions. Prefer typed fields and exact source lines. Extract compiler locations, failures and final status from command output. Return file path, actual range and continuation for reads, match counts and selected paths for search, changed paths and hunks for diffs, and validated or applied status for patches. For unknown MCP or custom output, provide a bounded excerpt and explicit coverage. Never invent an exit code, total count or successful test.
- [ ] Return short results verbatim when they fit. For long results, first surface the most useful evidence and an ID. Avoid an extra model call. Preserve contradictory diagnostics and label an unrecognized format as unknown.
- [ ] Add two turn-local tools using the existing `AgentTool` interface. Example requests and a shortened response follow.

```json
{"tool":"search_trace","arguments":{"id":"T17","query":"unresolved reference","limit":3}}
```

```json
{"tool":"read_trace","arguments":{"id":"T17","startLine":221,"limit":12}}
```

```json
{"id":"T17","from":221,"to":222,"text":"221 | Main.kt:18: unresolved reference: total\n222 | Build failed","next":"p3","capture":"complete"}
```

- [ ] Use one-based line numbers and a continuation cursor bound to the record, operation and query. Accept either a starting line or cursor. Start with 20 lines per page, at most 60, also bounded by the available evidence budget. Split oversized lines at Unicode-safe boundaries with an intra-line offset. Guarantee forward progress or return a typed error. Search literal text with bounded query length, match count and surrounding lines. No regular expressions in v1.
- [ ] Compose a per-turn registry over the current snapshot. Reserve the internal names in [DynamicToolRegistryManager](../jvm-services/src/main/kotlin/com/cinchrt/app/tools/DynamicToolRegistryManager.kt#L85) and reject collisions explicitly because the base registry overwrites duplicate names. Use the same effective registry for prompting, extraction and dispatch. Classify retrieval as read-only while preserving strict ask-all. Verify native and text calls follow identical rules.
- [ ] Show retrieval calls in the timeline. Point them to their source record instead of indexing their pages as new sources. Track duplicate pages and offer the next cursor or narrow search. Charge every request, including repeats and invalid lookups.

**Exit condition.** The model can recover a fact outside the first preview without rerunning the original tool. Reassembling pages reproduces the captured text without gaps or duplicates. Test CRLF, emoji, empty output, invalid cursors, source clipping, strict approval, registry collisions and final-page behavior.

### 3. Enforce context and execution budgets before rollout

- [ ] Provide `ContextCapabilities` through the active engine or an injected provider wired in both app containers. Publish only after a successful load. Clear on unload and refresh on fallback or model switch. Track configured window, verified narrower limits, counting method, template overhead and generation control support. Keep LiteRT SDK details behind the existing platform adapters.
- [ ] Verify Android and desktop semantics for combined versus separate thinking and output allowances. Passing a generation setting alone does not prove native enforcement. Derive a per-call configuration without changing user settings. If the backend cannot enforce a requested limit, expose the limitation and keep that profile experimental.
- [ ] Compute the input allowance from the smaller applicable window minus runtime overhead, safety margin and the effective generation reserve. Count thinking once according to backend semantics. Prefer tokenizer counts. Otherwise use a calibrated conservative estimate, mark it as estimated and compare against observed prefill. For unknown capacity use a tested conservative profile or report unsupported capacity. Never assume the load default is confirmed.
- [ ] For a simulated 4,096-token combined window, initially reserve 1,024 for generation and 256 for overhead and margin. This leaves 2,816 for the rendered input. Exercise 2,048, 4,096 and 8,192 windows in tests. Tune actual reserves with measurements.
- [ ] Build `ContextManager.plan` before every generation. Pin essential instructions, current request, active constraints, minimal required tool schemas and the latest decisive error or rejection. Then fit task state, selected excerpts, compact trace index and recent history. Drop low-value history first, then duplicate excerpts, unrelated schemas and old observations. Never cut a schema, required constraint or user request in half.
- [ ] Render through the real prompt builder and recount the complete result including labels and separators. Each retry must remove content or terminate. If mandatory input cannot fit, return `INPUT_TOO_LARGE` before inference and explain what the user can shorten. Never fall back to sending an oversized legacy prompt.
- [ ] Keep the six tool-round baseline initially. Separately cap generations, individual actions, retrievals, cumulative inference and active elapsed time. Start scripted trials with seven generations, eight external actions and four retrievals within that same round limit. Exclude approval wait from active time. Reserve the last generation for a final answer when possible. Check remaining capacity before each call in a batch, including before a patch preview, and recheck after approval. Count preview and commit as one logical action with separate execution events.
- [ ] Accumulate usage across generations without summing rates or overwriting last-generation telemetry. Missing measurements must remain unknown. Publish typed stop reasons through the loop result and chat state. Distinguish a final answer from independently verified success.

**Exit condition.** Every rendered prompt passes its configured check or stops before engine dispatch. With one action left, a two-call response performs one action. A final answer at the boundary succeeds. Tests cover missing telemetry, cancellation while awaiting approval, unknown limits and oversized mandatory input.

### 4. Add task memory and automatic evidence selection

- [ ] Maintain a small `TaskState` reducer over actual events. Store objective, explicit constraints, current phase, confirmed edits, unresolved errors, verification status, pending work and source IDs. Keep model suggestions separate. A rejected patch leaves the workspace unchanged. A successful edit invalidates earlier verification.
- [ ] Track a local workspace revision. Mark affected reads stale after edits. Conservatively invalidate workspace-dependent facts after shell or external operations with unknown effects. Treat snapshots as historical when files may have changed outside the app. Re-read before relying on current contents.
- [ ] Rank candidate excerpts by exact path or symbol match, current failure, relevance to the request and recency. Deduplicate overlapping ranges. Break ties deterministically. Retain a small index of omitted relevant records. Prefer auto-including a diagnostic to making the model spend a round fetching it.
- [ ] Start with literal matching. Evaluate BM25 only if baseline retrieval misses evidence. Keep optional generated summaries isolated from confirmed facts and require source IDs. Introduce them only after measuring incremental benefit and charging their inference to the task.

**Exit condition.** A scripted edit followed by a failing check leaves the task unverified even if the assistant claims success. An obsolete diagnostic cannot displace its replacement. On the build fixture the first useful error is presented automatically.

### 5. Reduce tool descriptions and evaluate sequential phases

- [ ] Select a minimal relevant set from the eligible snapshot. Filter unavailable network tools before ranking. Prefer deterministic groups for inspection, editing and verification. Offer a compact discovery tool only when there are omitted eligible tools. Charge discovery to the retrieval allowance.
- [ ] Validate tool eligibility at dispatch independently of prompt visibility. An eligible but omitted tool may be surfaced for a later step. Never execute a hidden call silently. Preserve existing HITL checks for every source, including session trust semantics. Test extraction, envelope removal and unknown names together so a rejected call cannot become a successful final answer.
- [ ] Trial inspect → plan → edit → verify → report with the same loaded model. Skip unnecessary phases for questions or small tasks. Rebuild context from confirmed state and citations at each boundary. No child agents, implicit retries, reset budgets or automatic execution of a previously rejected action. A failed check may return to editing only with budget remaining.
- [ ] Compare phase selection with the unphased strategy at equal budgets. Drop mandatory phase transitions if they consume the available rounds without improving verified completion.

**Exit condition.** Adding many irrelevant tools does not push required input over its allowance. A short read-only task finishes without a mandatory planning call. Phase transitions preserve the objective, pending errors and remaining budget.

### 6. Integrate the UI, evaluate and roll out

- [ ] Keep approval arguments and inline patch previews intact. Add coverage labels for shortened previews versus incomplete capture. Keep human inspection independent of model retrieval quotas. For v1 retain current timeline output behavior and measure retained history separately. If it dominates memory, implement a bounded session store and UI paging before increasing capture limits. Never leave a clickable handle pointing to a closed turn.
- [ ] Display a concise stop explanation and what remains unverified. Keep detailed counters in benchmark or diagnostic views. Avoid copying raw evidence into analytics. Add UI tests for rejected, cancelled, clipped and exhausted states on both layouts.
- [ ] Run matched trials on Android and desktop with the same model, backend, fixture, generation settings and approval decisions per pair. Record actual versus simulated windows. Repeat each case at least five times for a screening run. Report counts, median latency, peak memory, prefill and decode totals, retrieval count and duplicate reads. Expand ambiguous results before changing defaults.

| Scenario | Independent gate |
| --- | --- |
| Long build log | Correct diagnostic and exact source location recovered without rerunning the command |
| Read, edit, verify | Expected diff only and fixture check passes after the last edit |
| Denial or cancellation | Unchanged file, terminal trace, no replay |
| Stale evidence | Current file and newest verification determine the outcome |
| Many schemas and oversized input | Required schema present or explicit preflight stop |
| Repeated retrieval and multi-call batch | Counts stay within budget with a typed reason for exhaustion |
| Ordinary and remote chat | Existing behavior preserved, no local evidence or tools sent to API chat |

**Release gate.** Require zero deterministic failures, unauthorized writes, cross-turn evidence reads or unreported clipping. For measured profiles require no runtime context overflow, no regression in verified completion on matched tasks and lower median cumulative prefill on long-output tasks. Review latency and memory alongside completion. If results disagree, keep the profile opt-in and investigate. Roll back by selecting legacy for new turns only.

## Embedded runtime alignment (ToasterOS consensus)

Agreed with the ToasterOS Android runtime benchmark design so both tracks evolve independently and converge cleanly at Phase 6.

- **Native workspace boundary.** CinchRT's Kotlin confinement (`WorkspacePathConfiner`), HITL approval and `InlineDiffPreview` remain authoritative for host reads, searches and edits. Any embedded runtime receives explicitly staged, revision-bound file copies only and never a privileged host WebView bridge. Returned edits are untrusted proposals that recheck paths and workspace revision before host approval. Guest changes carry an `ISOLATED` workspace effect (neither a host mutation nor adversarial isolation proof); only a separate approved host write reports `KNOWN_PATHS`, and unknown host effects invalidate cached workspace evidence conservatively.
- **Shared execution envelope and fake fixtures.** Define the execution result envelope and fake adapter fixtures during Phase 0/1 covering success, nonzero exit, timeout, cancellation, combined serial output and clipping. Include `status`, nullable `exitCode`, separate `stdout`/`stderr` or an explicitly combined stream (never fabricating `stderr` or success), per-stream `capturedBytes`, nullable `totalBytes`, nullable `truncated`, and independent producer (`COMPLETE`, `LIMITED_BY_PRODUCER`, `UNKNOWN`) vs `TraceStore` (`LIMITED_BY_STORE`) coverage. Keep existing v86/Termux one-shot MCP limits (`2048` default / `8192` max bytes per stream); trial a `32 KiB` combined cap only on a new embedded adapter after measuring bridge and timeline memory, with bounded chunking, backpressure, split UTF-8 handling and cancellation tests. Keep raw guest output out of telemetry and note that the `1 MiB` `TraceStore` does not bound chat UI history.
- **Benchmark alignment and native-only control.** Run the initial runtime comparison in a standalone release APK pinned to `litertlm-android:0.19.1` with CinchRT's matched model and delegate, requesting `4,096` tokens first and `8,192` as a separate series. Record requested vs verified context windows, token-count provenance (`measured`, `estimated`, `unavailable`), and distinct runtime ID vs inference backend ID. Include a resident **native-only control without WebView** (`N`) alongside the WebView baseline (`B`) so paired `F - N` and `C - N` capture the full cost of adding WebView. Pin per-device p90 first-call latency and live/retained PSS ceilings from native headroom and UX targets before candidate trials. Require correct results, LiteRT model survival and zero stale cross-turn access; "no qualifying runtime" is a valid outcome.
- **Harness-owned lifecycle and cleanup proofs.** CinchRT owns runtime lifecycle with `finally` teardown on completion, failure, cancellation and workspace switch. Preserve existing one-shot transport; enable within-turn warm reuse only after multi-turn lifecycle tests (20 repeated turns in one live app vs idle control, forced cancel/switch/memory-pressure eviction, and second-call latency with explicit restaging cost included). Never silently reset guest state or replay an action mid-turn. Defer cross-turn session reuse; disable or isolate any runtime that retains memory even in one-shot mode.
- **Independent tracks and Phase 6 convergence.** Track A (CinchRT Phases 0–3) and Track B (ToasterOS Phase 0 Android benchmark) proceed in parallel while sharing the envelope, fake fixtures and JSONL telemetry schema. Only candidates passing the device gate enter CinchRT Phase 6 paired trials (native-only vs runtime-augmented, matched approvals, model, context and verified final diff), remaining opt-in until release gates pass.

## Verification workflow and handoff

Use the [project Gradle runbook](../AGENTS.md) with JDK 17, cached offline dependencies, one worker and in-process Kotlin compilation. Run these checkpoints serially.

1. After shared changes run `:shared:jvmTest` for agent, tools, chat and benchmark suites, including new context tests. Run the full shared suite before integration.
2. After changing interfaces or wiring run `:shared:jvmTestClasses :jvm-services:testClasses :composeApp:desktopTestClasses :desktopApp:testClasses :androidApp:compileDebugUnitTestKotlin`. Update production and test consumers in the same change.
3. Run `:jvm-services:test :composeApp:desktopTest :desktopApp:test :androidApp:testDebugUnitTest`. Include dynamic registry, fake runtime, chat lifecycle, timeline and approval tests. Pin Robolectric to API 34. Run Android lint and debug assembly before rollout.
4. Attach a comparison report with fixture revisions, model IDs, settings, device details, observed limits and exceptions. Record which profiles remain experimental. Do not infer physical device performance from scripted JVM tests.

**Recommended first pull request.** Deliver step 0 and the immutable capture portion of step 1 with legacy output unchanged. Then add retrieval and summaries, followed by the budget checks. Enable the first end-to-end developer trial only after step 3. Evaluate task memory, tool selection and phases as separate changes so their effects can be attributed.
