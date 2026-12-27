# SPEC-015 Gate 2 review

**Ready for operator review.** Local implementation and verification complete. [Approved scope](gate1-approved.json) · [Requirements](../../specs/SPEC-015-adaptive-editor-selection.md) · [Revision and AC evidence](verification-passed.json)

## What changed

Workspace retains the current editor selection through layout changes and Activity recreation. A targeted jump takes priority. A different workspace, closed file or replacement buffer cannot reuse the previous selection. Reload with the field still mounted exposed an additional [failure](mounted-reload-before.txt). When clean replacement text arrives with cleared undo and redo history, reset to the saved line start. The regression covers both longer and shorter replacements and checks subsequent typing.

## Verification

The [initial review](acceptance-review.md) is historical. The new mounted reload regression and explicit post-recreation file-pane assertions resolve its outstanding cases. The serialized offline run completed in 6m35s. Across five modules 716 tests passed, two optional private-interface LAN tests skipped and none failed. Android lint reported 30 warnings and no errors. Debug assembly and signature verification succeeded. APK SHA-256 b855ff245c0a768d56562faefcefc88b2fcd27a9e09b47aec90a7a6fd51adcde.

Independent review of the [compact](compact.png) and [expanded](expanded.png) native Robolectric captures found one editor in each, the file pane only in expanded mode, and the expected dirty buffer and highlighted token. These captures preceded the mounted reload correction. Both recreation tests reran on the final source. Static images do not establish direction, which the automated cases check.

The [earlier Fold test](pixel-fold.md) used Android posture overrides on physical hardware. Its APK predates the final reload correction. No mechanical hinge or IME claim. The final build was not installed or published.

## Decision and rollback

Approve the isolated SPEC-015 change for delivery review on its own branch from main. Include only CodeEditorPane, WorkspaceScreen, WorkspaceViewModel, MiniIdeFlowUiTest and WorkspaceViewModelEditorTest plus reviewed SPEC-015 documentation and evidence. Exclude prior branch history, unrelated workspace files and the deferred SPEC-014 pilot. Recheck the isolated diff before publication. No merge, release or device update under this packet. Rollback restores the prior editor wiring and selection behavior. No storage migration.
