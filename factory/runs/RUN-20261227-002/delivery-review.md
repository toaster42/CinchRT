# SPEC-015 local review

[Gate 2 decision](gate2-approved.json) covers local preparation only. The [approved packet](release-packet.md) and [QA receipt](verification-passed.json) describe the tested working tree. This review branch starts at ac285ba. It excludes unrelated work and prior run history. The technical plan refers to the external trial record in plain text because the deferred pilot is excluded. The [Gate 1 receipt](gate1-approved.json) is authoritative for the unchanged specification's pending footer.

## Patch Risk & Blast Radius

Medium. Compact and expanded Workspace editors share the code on Android and desktop. Changes to selection restoration can affect where the next keystroke lands. Reload, jump, undo, tab isolation and layout cases passed locally. The final reload correction has no additional hardware run. No persistence or migration changes.

## Linear Walkthrough & Key Trade-Offs

1. WorkspaceViewModel keeps directional endpoints tied to the live immutable tab by weak reference. It rejects stale callbacks and clears ownership on inspector exit.
2. WorkspaceScreen keys composition by workspace and supplies restoration and update hooks for either layout.
3. CodeEditorPane honors a pending jump first, then retained endpoints, then line start. A changed clean buffer with no history resets selection. Ordinary edits retain normal cursor behavior.
4. WorkspaceViewModelEditorTest covers resize, selection direction, reload and isolation. MiniIdeFlowUiTest checks Activity recreation and pane visibility at both sizes.

## Rejected Alternatives

A path alone can match another workspace. Saving the full text field would duplicate the buffer. Replaying a jump would overwrite a newer selection.

## Spec Delta & Public Docs Reconciliation

Recreation coverage lives in MiniIdeFlowUiTest and live branch tests in WorkspaceViewModelEditorTest to reuse real editor fixtures. Snapshot identity replaces a separate revision counter. No public API, setup or user workflow documentation change is needed. Rollback is described in the packet.
