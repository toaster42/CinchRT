# SPEC-015 local acceptance review

**Open. Local fix verified for the recorded scenarios. Formal QA pending.** The [human Gate 1 receipt](gate1-approved.json) matches the exact [spec](../../specs/SPEC-015-adaptive-editor-selection.md). The footer still says Pending for the signer and date. Preserve the hashed file and use the receipt as the approval record. No repeat Gate 1 required.

Re-read the [local regression evidence](local-regression.md) and five Android XML suites plus one desktop suite. Totals are 40 Android and 6 desktop, zero failures, errors or skips. The local APK digest matches the [Pixel Fold record](pixel-fold.md). The current five product/test edits are uncommitted. The APK digest identifies the tested binary, not a signed assertion of source equivalence.

| Requirement | Evidence and disposition |
| --- | --- |
| AC-1 | WorkspaceViewModelEditorTest.resizeRetainsMidLineCaret covers offset 7, dirty Main.kt, both layout transitions and insertion. A mounted WorkspaceScreen exercises the inspector. Activity navigation and real-device observations complement this test. |
| AC-2 | resizeRetainsSelection and resizeRetainsReverseSelection preserve ordered endpoints and replace the selected token. Original file unchanged. The isolation test checks selection-only movement does not enable undo. Reverse direction was tested locally, not in the device run. |
| AC-3 | MiniIdeFlowUiTest recreation tests cover both widths and dirty text. AdaptiveAppNavigationTest covers compact and expanded shells. EmptyEditorCard is exercised in the new-file flow. The Fold showed side pane visibility switching with posture. No explicit post-recreation side-pane assertion in the two recreation cases. |
| AC-4 | Jump consumption, repeat resize, close/reopen, same path in another workspace and replacement while unmounted are covered. **Review gap** for an external replacement while the field stays mounted. CodeEditorPane.kt around lines 665-681 clamps the old range onto changed content and reports it for the new snapshot. This source observation needs a focused regression before claiming complete isolation. |
| AC-5 | Pre-fix offset 7 and selection 5-8 collapsed to 4. Both recreation tests reproduced the collapse. Subsequent targeted suites passed. The reverse fixture originally normalized its input and provides no independent pre-fix evidence. |

The physical Fold ran Android posture overrides, with caret offsets 8 and 7 and range 4-11 preserved, plus unchanged disk contents. No mechanical hinge, IME or process-death claim. A physical hinge cycle is not an explicit acceptance criterion. No device repeat requested.

**Next review.** Keep a field mounted with a mid-line range, reload different text long enough for those offsets to remain valid, then resize. Check that a stale range cannot replace unrelated characters. Include a short replacement and the existing jump and undo regressions. Verify compact and expanded side-pane semantics after recreation. Fix only on reproduction. Preserve the existing local-only boundary. The factory-qa-gate skill requires current executed checks, complete acceptance evidence and independent visual review for UI changes before issuing a verification receipt. No such receipt or release approval is claimed. Local QA does not require a hosted product trial. Publishing, merging and release remain separate decisions.
