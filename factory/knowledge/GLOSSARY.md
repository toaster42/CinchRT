# CinchRT glossary

| Term | Meaning | Scenario | Decision / ADR | Acceptance criterion |
|---|---|---|---|---|
| Capture coverage | Producer completeness and local retention are independent | A clipped serial stream can also exceed the store budget | [SPEC-013](../specs/SPEC-013-small-context-agent-harness.md) | AC-3, AC-6 |
| Preview shortening | Omission from model input only | A hidden line remains readable if captured | [SPEC-013](../specs/SPEC-013-small-context-agent-harness.md) | AC-9 |
| Workspace effect | Impact on host evidence | A guest edit leaves host revision unchanged | [SPEC-013](../specs/SPEC-013-small-context-agent-harness.md) | AC-7 |
| Logical action | One admitted external request | Preview and approved commit consume one action | [SPEC-013](../specs/SPEC-013-small-context-agent-harness.md) | AC-14 |
| Verified success | Independent fixture verdict | A final answer after a failed check cannot pass | [SPEC-013](../specs/SPEC-013-small-context-agent-harness.md) | AC-1, AC-15 |
