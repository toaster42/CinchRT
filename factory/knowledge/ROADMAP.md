# CinchRT roadmap

Bootstrapped 2026-12-24 from the [README roadmap](../../README.md#roadmap) and shipped specs through v0.8.3.

## Shipped

| Specs | Theme |
|---|---|
| SPEC-001 through SPEC-007 | Local runtime, streaming Chat, workspaces, agents, tools and editor |
| SPEC-008 and SPEC-009 | Desktop support and packaging |
| SPEC-010 and SPEC-011 | Chat, Models, Benchmark and Workspace redesigns |

## Minor Patches (In Flight / Out-of-Roadmap)

[SPEC-013](../specs/SPEC-013-small-context-agent-harness.md) (draft) covers small-context local agent evaluation, capture, retrieval and budgets for the next patch.

## Now

[SPEC-012](../specs/SPEC-012-openai-compatible-inference.md) (draft) covers manual selection of an OpenAI-compatible inference endpoint. This interstitial feature delivers the first part of Phase 4 hybrid inference while keeping local execution the default.

## Next

The remaining Phase 4 goals include adaptive layouts for foldables and tablets. The Pixel Fold hardware benchmark pass remains on the README checklist.

## Later

Evaluate automatic fallback and external orchestration separately, with explicit rules for what can leave the device.

## Risks / Dependencies

Providers differ in streaming support and request parameters. A change of destination can expose prior conversation content.

## Open Questions

Scheduling of remaining Phase 4 work is open. No later spec IDs are reserved.
