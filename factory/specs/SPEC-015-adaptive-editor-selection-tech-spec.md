# Technical Spec: SPEC-015 adaptive editor selection

- **Linked PRD**: [SPEC-015](SPEC-015-adaptive-editor-selection.md)
- **Target Project**: `.`
- **Stack Profile**: Android, Kotlin, Java and Gradle detected locally. Compose UI shared by Android and desktop, Android Robolectric API 34 tests.

## 1. Architecture Overview

Source review at 6c10d18. Product paths match origin/main ac285ba. No runtime reproduction yet.

- CinchRtApp.kt lines 56-66 save the destination and use the expanded width breakpoint. WorkspaceScreen.kt lines 208-359 put the editor beside the file list when expanded and in a lazy item when compact. Changing branches removes the remembered field.
- CodeEditorPane.kt lines 646-657 initialize TextFieldValue from a pending jump or computeLineStartOffset. Lines 767-780 keep selection locally and report the cursor line. EditorModels.kt stores cursorLine, which cannot distinguish two columns or selection direction. In the acceptance fixture line two starts at 4, so restoring from offset 7 by line alone loses three characters of position.
- MainActivity.kt line 27 obtains WorkspaceViewModel through viewModels. Use that retained lifetime across configuration recreation. Existing AdaptiveAppNavigationTest exercises separate sizes and Chat recreation. CodeEditorPaneTest checks jump consumption. Neither establishes mid-line selection preservation across a live Workspace layout transition.

## 2. Interfaces, Data Models & Contracts

Use a single transient selection record in WorkspaceViewModel for the current open buffer. Bind it to workspace identity, active tab instance and buffer revision. Verify actual manager lifecycle before choosing a revision token. Invalidate on close, switch, external replacement or reload, including identical relative paths. Store only integer UTF-16 endpoints and identity metadata. Reject late callbacks from a previous instance. No persistence or additional document copy.

Pass initial selection and selection updates through both WorkspaceScreen branches, InspectorTabBody and CodeEditorPane to the field. Record selection-only changes even when the line stays the same. Associate a text edit with its resulting buffer before recording the new range. Avoid feedback through the undo or content pipeline. Initialize on mount only. Priority is a matching pending jump, valid retained range, then existing line-start fallback. Clamp endpoints independently without sorting. Preserve tab and tick guards and update the range after a jump. Do not restore IME composition.

## 3. File Ownership Partitioning

| Order | Scope | Paths |
| --- | --- | --- |
| 1 | Reproduce through the screen and existing Activity fixture | androidApp/src/test/kotlin/com/cinchrt/app/ui/workspace/WorkspaceScreenUiTest.kt and AdaptiveAppNavigationTest.kt under ui |
| 2 | Retained state and branch wiring | composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/workspace/{WorkspaceViewModel,WorkspaceScreen}.kt and sibling editor/CodeEditorPane.kt |
| 3 | Isolation and jump regressions | androidApp/src/test/kotlin/com/cinchrt/app/ui/{editor/CodeEditorPaneTest,workspace/WorkspaceViewModelEditorTest}.kt |

## 4. Verification & Test Strategy

After approval, use a single mounted WorkspaceScreen and retained ViewModel with mutable isExpanded. Do not replace the test content between transitions. Assert the workspace_expanded_layout and workspace_compact_layout tags, then read SemanticsProperties.TextSelectionRange on editor_text_field before typing. Exercise both directions at the PRD offsets. Separately use ActivityScenario recreation under w412dp-h915dp and w840dp-h900dp. Drain the main looper before inspecting state. Check dirty content and underlying unchanged file. Include close/reopen, workspace switch and consumed Find jump cases.

Run the repository's serialized offline test-class compilation plus targeted Android tests for these four classes and impacted desktop tests after separate build authorization. No independent full JVM plus Android plus lint run is currently planned for this UI-only proposal. SPEC-014 product trial 01 remains unqueued. Reassess only if a real separate full regression pass becomes necessary. Preserve device checks for physical fold posture and IME behavior.

## 5. Risks & Rollback Plan

A field may transiently lose focus or scroll when reparented. Selection assertions do not claim focus, viewport or hardware continuity. Guard against stale updates and replay during disposal. If a retained state owner cannot distinguish live buffers, stop and revisit ownership. Roll back the isolated UI wiring and transient state together. No schema migration.
