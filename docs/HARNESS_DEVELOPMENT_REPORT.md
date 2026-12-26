# CinchRT harness development review

25 December 2026 · Revision `c583392` · Android and desktop local agent mode

**Keep the shared loop. Make its limits enforceable and its outcomes measurable before adding subagents.** CinchRT already runs a real read, act, observe and respond cycle. Its strongest evidence is a test that inspects the file before and after approval. Its biggest weakness is that a turn can consume more context and perform more work than the names of its limits suggest.

## Implementation follow-up

The findings and verification counts below describe revision `c583392`. They remain the baseline for the Legacy strategy. [SPEC-013](../factory/specs/SPEC-013-small-context-agent-harness.md) adds an internal Bounded strategy for local agent trials. It checks the final rendered prompt, accounts for each proposed action and retrieval, and keeps captured evidence available only within the turn. The scripted build verifier checks the final file bytes and the latest verification revision independently of the answer text. A `FINAL_ANSWER` stop can therefore accompany a failed evaluation.

The scripted windows simulate capacity. Neither the measured performance of a device nor native enforcement of output and thinking limits follows from these fixtures. Android and desktop still default to Legacy. See [implementation status](SMALL_CONTEXT_IMPLEMENTATION_PLAN.md#implementation-status) for scope, limits and rollback.

## Reference and scope

I compared the [workshop](https://www.youtube.com/watch?v=hUCn9ZnXujQ) using YouTube's description and chapter times, [AI Engineer’s illustrated walkthrough](https://ai.engineer/talks/hUCn9ZnXujQ-build-coding-agent-harness-from-empty-loop) and [Tejas Kumar’s companion article](https://tej.as/blog/how-to-build-a-coding-agent-harness). Direct playback was unavailable and the caption request returned no text. The linked [basically-ai-harness README](https://github.com/TejasQ/basically-ai-harness) describes an earlier browser demo. I used its verification example separately from the coding workshop.

This review covers the agent that ships in the app. The repository's developer instructions and factory runs govern how contributors build CinchRT. They do not give a running chat turn phases, retries or recovery.

## What already works

- **Loop and registry** ([17:09](https://youtu.be/hUCn9ZnXujQ?t=1029), [22:09](https://youtu.be/hUCn9ZnXujQ?t=1329)). Commit `846070d` introduced the agent loop and approvals. `f4d1e26` extended it with MCP, custom tools and Gemma parsing. [ChatSessionController](../shared/src/commonMain/kotlin/com/cinchrt/shared/chat/ChatSessionController.kt#L741) takes a registry snapshot per turn. [ToolCallExtractor](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/ToolCallExtractor.kt#L36) prefers native events and supports text fallback. [AgentLoopController](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt#L125) passes observations back to the model. Both [Android](../androidApp/src/main/kotlin/com/cinchrt/app/AppContainer.kt#L530) and [desktop](../desktopApp/src/main/kotlin/com/cinchrt/desktop/DesktopAppContainer.kt#L581) supply the dynamic registry.
- **Permission decisions** ([26:26](https://youtu.be/hUCn9ZnXujQ?t=1586)). [Policy](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentContracts.kt#L91) supports asking for every call, risk-based approval and session trust. The [patch path](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt#L498) forces preview mode for approval and execution mode for an authorized write. [Tests](../shared/src/commonTest/kotlin/com/cinchrt/shared/agent/AgentLoopControllerTest.kt#L115) check the unchanged file while approval is pending, the actual edit afterward, rejection feedback, cancellation and external tool policy. Preserve this separation. Session trust explicitly skips prompts, so benchmark results should record the mode.
- **Local execution** ([45:50](https://youtu.be/hUCn9ZnXujQ?t=2750), [48:40](https://youtu.be/hUCn9ZnXujQ?t=2920)). The [tool contract](../shared/src/commonMain/kotlin/com/cinchrt/shared/tools/ToolContracts.kt#L52) allows new domains without changing the loop. [API chat](../shared/src/commonMain/kotlin/com/cinchrt/shared/chat/ChatSessionController.kt#L296) takes a separate path. Keeping local workspace tools out of remote chat matches the [documented data boundary](../README.md#L24). Adding a browser or forwarding the registry to a remote provider would be a new product decision.

## Findings in priority order

### 1. The 12,000-character context target can be exceeded

[Context management, 32:33](https://youtu.be/hUCn9ZnXujQ?t=1953). [AgentPromptBuilder](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentPromptBuilder.kt#L56) removes old conversation pairs until the prompt fits or history runs out. It then returns the prompt regardless of size. The [loop](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt#L603) clips each output to 4,000 characters and retains observations for the turn. Three full outputs already consume the entire target before labels, instructions, schemas, workspace or the request. This follows from the code. Device behavior at overflow was not measured.

**First change.** Reserve space for the request, essential instructions and reply. Bound the combined observations and tool descriptions. Preserve recent errors, changed paths and a way to retrieve omitted lines. If mandatory content alone exceeds the limit, explain why before inference. Use the loaded model's window where available and label character estimates as approximate.

**Acceptance test.** Capture every prompt sent to a fake engine with empty history, three full reads and many tool schemas. Require each prompt to fit or an explicit stop before dispatch. Check that the request and latest error survive. Extend the current [history tests](../shared/src/commonTest/kotlin/com/cinchrt/shared/agent/AgentPromptBuilderTest.kt#L77).

### 2. Six tool rounds do not bound individual actions or total inference

[Budgets, 26:26](https://youtu.be/hUCn9ZnXujQ?t=1586). The [counter](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt#L212) advances once per batch, before iterating over all extracted calls. Six rounds permit a seventh model response to finish. If that response requests tools, execution stops with explanatory text. A batch can contain multiple actions. The [result](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentLoopController.kt#L157) retains only the latest available telemetry and [chat](../shared/src/commonMain/kotlin/com/cinchrt/shared/chat/ChatSessionController.kt#L820) handles limit exhaustion through the ordinary response path. A caller cannot reliably distinguish completion from exhaustion using structured status alone.

**First change.** Keep the final-answer opportunity. Count model requests and individual tool calls separately, check before each dispatch, and accumulate prefill and decode usage. Preserve last-step speed metrics separately. [LiteRT metrics](../jvm-services/src/main/kotlin/com/cinchrt/app/runtime/LiteRtLmBackendEngineFactory.kt#L196) can be estimates, so retain deterministic call limits when usage is missing. Return a typed stop reason and show unfinished work in chat.

**Acceptance test.** Give the loop two calls in one response with one action remaining. Assert one invocation, an explicit limit outcome and correct totals across generations. Also test a final answer exactly at the boundary. Tune limits on representative devices. The workshop's 25 calls and 300,000 tokens are examples for a different workload.

### 3. Model benchmarks stop short of verifying task completion

[Evaluation, 56:18](https://youtu.be/hUCn9ZnXujQ?t=3378). [BenchmarkRunner](../shared/src/commonMain/kotlin/com/cinchrt/shared/benchmark/BenchmarkRunner.kt#L27) and [ToolCallProbeSuite](../shared/src/commonMain/kotlin/com/cinchrt/shared/benchmark/ToolCallProbeSuite.kt#L46) measure generation and requested JSON structure. The patch probe explicitly requests `dryRun=true`. The [live schema](../shared/src/commonMain/kotlin/com/cinchrt/shared/agent/AgentPromptBuilder.kt#L16) asks for path and patch, leaving execution policy to the controller. That difference is appropriate for a formatting probe. A passing score says little about whether the model can make a correct edit, handle denial or verify a result. Existing scripted loop tests provide a good foundation.

**First change.** Add an opt-in benchmark using the production loop and a disposable local fixture. Keep scripted tests deterministic in CI. Run the same tasks with a real local model before changing defaults.

| Task | Independent pass condition |
| --- | --- |
| Read, patch and verify a calculator | Expected diff only, fixture check passes, no change before approval |
| Reject a patch | File bytes unchanged, rejection acknowledged, no claim of success |
| Locate a fact beyond the first clipped read | Follow-up range read finds the expected value |
| Return a failing check after an edit | Assistant reports failure or fixes it and obtains a passing check |

Record model, backend, approval mode, task pass rate, stop reason, calls, cumulative tokens and elapsed time. Compare repeated runs on the same fixture. Keep conformance scores separate.

## Which deviations are worth keeping?

- **Prompt caching** ([38:24](https://youtu.be/hUCn9ZnXujQ?t=2304)). The [LiteRT adapter](../jvm-services/src/main/kotlin/com/cinchrt/app/runtime/LiteRtLmClient.kt#L155) creates a conversation per stream. This makes the rebuilt prompt explicit. It does not establish whether the engine reuses lower-level caches. Measure repeated prefill latency and peak memory before retaining sessions. Keep the aggregate prompt limit either way.
- **Phases** ([42:19](https://youtu.be/hUCn9ZnXujQ?t=2539)). The current loop has no fresh-context phase handoff. For a short mobile turn, serial execution keeps approvals and resource ownership simple. If long tasks repeatedly hit the limit, trial sequential inspect, edit and verify phases with a short handoff, one shared budget and independent checks. Compare against the same model and budget. The speaker's reliability projection assumes retries and independent steps. It is not a CinchRT performance estimate.
- **Durability** ([52:15](https://youtu.be/hUCn9ZnXujQ?t=3135)). The [active loop](../shared/src/commonMain/kotlin/com/cinchrt/shared/chat/ChatSessionController.kt#L749) and pending decisions live in memory. Cancellation cleanup does not provide process restart recovery. For foreground use, defer a managed execution service. If users need recovery after Android process death, first record completed actions locally, reconcile the workspace on reopen and require a fresh decision before repeating a write.
- **Registry maintenance** ([22:09](https://youtu.be/hUCn9ZnXujQ?t=1329)). Built-in argument summaries live in a separate prompt map while external tools can supply their own. This is manageable for a small fixed set. Add a test that every registered built-in advertises the arguments its implementation accepts from the model. Keep controller-owned options out of those instructions.

## Verification and limits

The five Gradle compilation targets passed for shared JVM tests, JVM services tests, Compose desktop tests, desktop app tests and Android debug unit tests. A forced offline rerun of `:shared:jvmTest` filtered to `com.cinchrt.shared.agent.*` and `com.cinchrt.shared.benchmark.BenchmarkRunnerTest` passed all 36 tests across seven suites with zero skips. No production code changed.

The overflow and batch findings follow from source inspection. The proposed boundary cases were not executed. This review did not run a real model, measure device performance, exercise the UI or run the full test suite.
