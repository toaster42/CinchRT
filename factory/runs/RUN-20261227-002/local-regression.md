# SPEC-015 local regression evidence

Gate 1 approved for local tests and a fix conditional on reproduction. Before production edits, actual offset 4 replaced caret 7 and selection (5,8) on layout switch. Activity recreation in both compact and expanded configurations also restored (4,4) instead of (5,8). The original reversed-range test helper normalized endpoints before the resize, so it was replaced with an explicit SetSelection semantics action. No claim of independent pre-fix evidence for that direction.

The retained ViewModel stores a range and a weak reference to its immutable owner tab. Restoration requires the same active snapshot. Workspace identity keys the editor composition. Leaving the Editor inspector clears retained ownership. Current scoped jump takes precedence. No saved document or IME composition added.

Final offline single-worker verification completed in 2m14s. Compiled test classes for shared JVM, JVM services, Compose desktop, desktop app and Android debug. Ran AdaptiveAppNavigationTest, CodeEditorPaneTest, MiniIdeFlowUiTest, WorkspaceScreenUiTest, WorkspaceViewModelEditorTest and desktop WorkspaceViewModelGitTokenTest. Checked diff whitespace. No physical fold, IME or process-death verification. No hosted run, publication or gate 2 decision. The resize test toggles the actual WorkspaceScreen layout input. Separate Robolectric API 34 recreation tests use 412dp and 840dp qualifiers.
XML totals verified. Android 40 passed and desktop 6 passed with zero skips, errors or failures.
