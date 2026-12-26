# Gate 2 release packet — SPEC-013

**Pending Gate 2.** Local branch `feat/small-context-harness`, integration base `d590a16`. No push, merge or rollout. [Gate 1](gate1-approved.json) · [PRD](../../specs/SPEC-013-small-context-agent-harness.md) · [Technical contract](../../specs/SPEC-013-small-context-agent-harness-tech-spec.md)

## 1. Summary of Changes

The new internal Bounded strategy runs a single agent turn against a supported test profile. It captures sanitized evidence before shortening, indexes it in memory and offers literal search and paginated reads. It checks the final rendered prompt, charges each dispatch and tool admission, and publishes usage and typed stop reasons. Legacy remains the default. The common execution and JSONL contracts use the agreed Track B names and units.

## 2. Acceptance Criteria Traceability

| Criterion | Evidence |
|---|---|
| AC-1 | ScriptedHarnessTest legacyBatchMeasuresThreeLargeObservationsAndRejectsFalseSuccess, onlyExactEditWithFreshSuccessfulVerificationPasses and BoundedCaptureTest cover independent byte/verdict checks and both strategies. |
| AC-2 | ScriptedHarnessTest.boundedPromptsDropOldDiagnosticAndRetrievedPageAfterEdit verifies exact before/after compiler locations in dispatched prompts, no replay and false success rejection. |
| AC-3 | EvaluationContractsTest.executionFixtures and TraceStoreTest.streamClippingRemainsIndependentOfStoreAndPreview cover stream shape, exit semantics and clipping. |
| AC-4 | EvaluationContractsTest.evaluationRows verifies golden JSONL, null metrics, provenance, safe IDs and signed memory deltas. Existing benchmark suite rerun. |
| AC-5 | BoundedCaptureTest.chatSnapshotsStrategyOnlyForLocalAgentTurns, existing chat/API and legacy AgentLoopController tests. |
| AC-6 | TraceStoreTest byteAndRecordLimitsPreserveAcceptedText and sanitizesBeforeRetentionAndKeepsOnlyValidatedMetadata exercise duplicate, UTF-8, credential and metadata limits. |
| AC-7 | TraceStoreTest.revisionsAndCloseAreLocalToTheTurn, BoundedCaptureTest.replacingWorkspaceWhileWaitingCancelsAndDropsEarlierEvidence and scripted stale page check. |
| AC-8 | TraceToolsTest.summariesKeepDiagnosticsAndDoNotInferSuccess plus scripted command fixture test exact excerpts, contradictions and unknowns. |
| AC-9 | TraceToolsTest.pagesReassembleAndRejectUnboundCursors and ContextManagerTest.pageFitsBesidePinnedDiagnosticOnSmallWindow cover literal search and bounded pagination. |
| AC-10 | DynamicToolRegistryManagerTest.reservedTraceNamesCannotBeShadowed, TraceToolsTest.strictNativeAndTextRetrievalShareSourceWithoutReplay and TurnBudgetTest.chargesRepeatedAndInvalidPagesSeparatelyFromActions. Reviewed timeline labels against trace fields. |
| AC-11 | AgentLoopControllerTest.boundedPatchConsumesOneActionAndRejectsChangedPreviewBytes, ScriptedHarnessTest.boundedApprovalRejectsStaleTargetAndOverridesModelDryRun plus approval cancellation tests. |
| AC-12 | ContextManagerTest.onlyLoadedProfileCanAuthorizeADispatch and LiteRtLmBackendEngineFactoryTest.publishesRequestedWindowWithoutClaimingNativeEnforcement, shared capability wiring compiled on Android and desktop. |
| AC-13 | ContextManagerTest.recountsWholeSchemasAndReservesThinkingOnce and onlyLoadedProfileCanAuthorizeADispatch cover simulated windows, whole prompt accounting and preflight overflow. |
| AC-14 | TurnBudgetTest checks every batch member, active time, repeated and invalid retrievals, cumulative reservation and final boundary. |
| AC-15 | TurnBudgetTest.cancelledChatPublishesUsageWithoutExecutingPendingAction and missingTelemetryRetainsReservationAndNeverFabricatesTotals cover terminal usage and missing measurements. |
| AC-16 | Checked README and both design documents for Legacy default, simulated Bounded mode, lifetime, rollback and native limitations. |

## 3. Automated Verification Receipts

[Verification receipt](verification-passed.json) · [Test diff audit](traces/test-diff-audit.json) · [Task graph](task-graph.json) · [Checkpoints](codex-progress.json)

JDK 17 with AGENTS.md offline cache settings, Robolectric 34, one worker, in-process Kotlin. A private Hyper-V switch address supplied CINCHRT_TEST_LAN_IPV4 for the two optional tests skipped in the initial run. The final run set TieredStopAtLevel=1 and ReservedCodeCacheSize=192m for the forked JVMs. All five compilation targets, Android lint and assembleDebug completed. Android lint reported 0 errors and 30 warnings. Gradle reported deprecated features.

| Suite | Passed | Failed | Skipped |
|---|---:|---:|---:|
| Shared JVM | 217 | 0 | 0 |
| JVM services | 114 | 0 | 0 |
| Compose desktop | 15 | 0 | 0 |
| Desktop app | 83 | 0 | 0 |
| Android debug | 282 | 0 | 0 |
| Total | 711 | 0 | 0 |

Controlled regressions ran on isolated copies. [Capture and wire](traces/red-1.json), [retrieval and approval](traces/red-3.json), [capabilities](traces/red-4.json), [usage and initial review](traces/red-5.json) and [conflict and identity](traces/red-6.json) record the observed failures. The test audit used Factory's audit function with untracked diffs and additional Kotlin @Test discovery. All 27 new tests have failure evidence and passed on the final checkout.

## 4. Adversarial Review & Remediation Summary

Review found retained tool observations and pages after mutation, gaps in prefixed credential and hidden thought redaction, and missing exact before/after prompt assertions. Scoped source IDs now filter stale evidence during planning. Literal queries accept spaces and reject malformed scalars. A second review caught patch conflicts after external changes and repeated streamless execution IDs. Both cases now have negative tests. Final independent review and QA cleared the fixes.

### Patch Risk & Blast Radius

**Medium overall** because the shared loop and adapter interfaces reach both apps. The new path is internal and disabled by default. After a conflict the harness conservatively invalidates all prior workspace evidence, potentially requiring extra reads. Pattern-based redaction cannot identify every arbitrary secret. Keep test logs synthetic. The store cap excludes producer allocations, UI history and index overhead. No device profiling, real model inference or visual screenshot validation was performed. Timeline presentation was checked in code and compiled on both platforms.

## 5. Efficiency & Cost Telemetry

Milestone 1 passed 203 shared JVM tests. The final run covered 711 tests. No model downloads or device calls were needed for the scripted tasks. No real latency, PSS, token savings or provider spend estimates are inferred from these runs.

## 6. Linear Walkthrough & Key Trade-Offs

W1 defined the wire format, fake adapter and baseline. W2 captured per-turn evidence and checked the target again before writing. W3 added summaries, paginated retrieval and approval integration. W4 planned requests against the loaded profile. W5 separated tool and inference budgets from human wait time. W6 documented behavior and ran integration and review.

**Rejected alternatives.** Replaying commands for missing output can repeat side effects. Persisting traces extends secret lifetime. Treating the requested load window as confirmed would allow unchecked dispatch. No automatic mid-turn recovery or strategy switch is enabled.

## 7. Spec Delta & Public Docs Reconciliation

The approved limits are unchanged. The store implementation was built alongside the W1 contracts and wired in W2. Native LiteRT reports requested capacity and unverified controls. As agreed during implementation, Bounded stops with UNSUPPORTED_CAPACITY until a tested profile exists. The fake profile is simulated. The adapter identity index rejects new executions at its safety ceiling before applying effects. This does not change live one-shot transport. [README](../../../README.md), [plan](../../../docs/SMALL_CONTEXT_IMPLEMENTATION_PLAN.md) and [review](../../../docs/HARNESS_DEVELOPMENT_REPORT.md) document the trial and retain dated baseline findings.

## 8. Kaizen Lessons Captured

Invalidate earlier model observations together with their trace handles. Track adapter identity independently of output channels. Regression coverage is in ScriptedHarnessTest and TraceStoreTest. No changes to global Factory policies.

## 9. Rollback Plan

Select Legacy for new turns. Cancel any failing trial and let its store close. Never replay a pending or committed write. No persisted evidence migration is required.

## 10. Gate 2 Approval Checklist

- [x] Gate 1 digest, scope and AC coverage checked
- [x] Integrated compile, tests, lint, assembly and independent checks passed
- [ ] Neon coordinates delivery approval, push and merge
