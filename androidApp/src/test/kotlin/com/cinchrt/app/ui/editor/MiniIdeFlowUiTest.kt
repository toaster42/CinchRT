package com.cinchrt.app.ui.editor

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.ui.workspace.WorkspaceViewModel
import com.cinchrt.app.workspace.SafTreeNode
import com.cinchrt.app.workspace.SafTreeRootProvider
import com.cinchrt.shared.editor.CodeSyntaxHighlighter
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceDefaults
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp")
class MiniIdeFlowUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var fakeEngine: FakeInferenceEngine
    private lateinit var safRootProvider: InMemorySafTreeRootProvider
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")

        fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("Ready."),
                ttftMs = 15L,
                perTokenDelayMs = 8L,
                peakMemoryMb = 1500L,
            ),
        )
        safRootProvider = InMemorySafTreeRootProvider()

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
            safTreeRootProvider = safRootProvider,
        )
        AppContainerHolder.setForTesting(container)
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun recreationRetainsCompactEditorSelection() = checkRecreation("workspace_compact_layout")

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun recreationRetainsExpandedEditorSelection() = checkRecreation("workspace_expanded_layout")

    private fun checkRecreation(layout: String) {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3ASelection"
        val root = InMemorySafNode("Selection", isDir = true)
        val file = root.addChildFile("Main.kt", "abc\ndefghi")
        safRootProvider.roots[uri] = root
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.onNodeWithTag("nav_workspace").performClick()
            lateinit var vm: WorkspaceViewModel
            scenario.onActivity { activity ->
                vm = androidx.lifecycle.ViewModelProvider(activity, container.viewModelFactory)[WorkspaceViewModel::class.java]
                vm.openSafFolder(uri, "Selection")
            }
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithText("Main.kt").fetchSemanticsNodes().isNotEmpty()
            }
            scenario.onActivity { vm.openFileInEditor("Main.kt") }
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("editor_text_field").fetchSemanticsNodes().isNotEmpty()
            }
            val selection = TextRange(5, 8)
            composeRule.onNodeWithTag("editor_text_field")
                .performTextReplacement("abc\ndefghi!")
            composeRule.onNodeWithTag("editor_text_field").performTextInputSelection(selection)
            composeRule.waitForIdle()
            scenario.recreate()
            composeRule.onNodeWithTag(layout).assertExists()
            val files = composeRule.onNodeWithTag("workspace_files_refresh_button")
            if (layout == "workspace_expanded_layout") files.assertIsDisplayed() else files.assertDoesNotExist()
            composeRule.onNodeWithTag("editor_dirty_dot_Main.kt").assertExists()
            val field = composeRule.onNodeWithTag("editor_text_field")
            field.assertTextContains("abc\ndefghi!")
            assertEquals(selection, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            assertEquals("abc\ndefghi", file.readText())
        }
    }

    @Test
    fun compactMode_openFileSwitchesToEditorEditAndSaveUpdatesSafDisk() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ACompactRepo"
        val rootDir = InMemorySafNode("CompactRepo", isDir = true)
        val srcDir = rootDir.addChildDir("src")
        val mainFile = srcDir.addChildFile("Main.kt", "fun greet(): String {\n    return \"old\"\n}\n")
        safRootProvider.roots[treeUri] = rootDir

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("workspace_compact_layout").assertIsDisplayed()

            scenario.onActivity { activity ->
                val vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                vm.openSafFolder(treeUri, "CompactRepo")
            }

            composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_editor").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_patch").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_runner").assertIsDisplayed()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("src/Main.kt").fetchSemanticsNodes().isNotEmpty()
            }

            // Compact tap on explorer file automatically opens Editor tab with the file loaded.
            composeRule.onNodeWithText("src/Main.kt").performScrollTo().performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithTag("editor_tab_src/Main.kt").fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("editor_text_field").performScrollTo()
            composeRule.onNodeWithTag("editor_text_field")
                .performTextReplacement("fun greet(): String {\n    return \"saved-from-editor\"\n}\n")
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("editor_dirty_dot_src/Main.kt").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("editor_save_button").performScrollTo().assertIsEnabled().performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_dirty_dot_src/Main.kt").fetchSemanticsNodes().isEmpty() &&
                    mainFile.readText().contains("saved-from-editor")
            }

            assertEquals("fun greet(): String {\n    return \"saved-from-editor\"\n}\n", mainFile.readText())
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun newFileDialog_createsConfinedFileAndRejectsTraversalAndDuplicatesSafely() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ANewFileRepo"
        val rootDir = InMemorySafNode("NewFileRepo", isDir = true)
        val existingNode = rootDir.addChildFile("Existing.kt", "val preserved = true\n")
        safRootProvider.roots[treeUri] = rootDir

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()

            scenario.onActivity { activity ->
                val vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                vm.openSafFolder(treeUri, "NewFileRepo")
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Existing.kt").fetchSemanticsNodes().isNotEmpty()
            }

            // Verify workspace_new_file_button and EmptyEditorCard editor_new_file_button show clean "New File".
            composeRule.onNodeWithTag("workspace_new_file_button").assertTextContains("New File")
            composeRule.onNodeWithTag("workspace_tab_editor").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_new_file_button").assertTextContains("New File")
            assertTrue(
                composeRule.onAllNodesWithText("+ + New File", substring = true)
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
            assertTrue(
                composeRule.onAllNodesWithText("+ New File", substring = true)
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )

            // Create confined file src/NewHelper.kt via New File dialog.
            composeRule.onNodeWithTag("workspace_new_file_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_new_file_dialog").assertIsDisplayed()
            composeRule.onNodeWithTag("editor_new_file_path_input").performTextInput("src/NewHelper.kt")
            composeRule.onNodeWithTag("editor_new_file_confirm_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_tab_src/NewHelper.kt").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("editor_new_file_button").assertTextContains("New File")
            assertTrue(
                composeRule.onAllNodesWithText("+ + New File", substring = true)
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
            val createdNode = rootDir.findChild("src")?.findChild("NewHelper.kt") as? InMemorySafNode
            assertNotNull(createdNode)
            assertEquals("", createdNode!!.readText())

            // Reject path traversal ../escape.kt safely without creating outside root.
            composeRule.onNodeWithTag("editor_new_file_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_new_file_path_input").performTextInput("../escape.kt")
            composeRule.onNodeWithTag("editor_new_file_confirm_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("..", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(rootDir.findChild("escape.kt"))

            // Reject duplicate existing path without overwriting disk.
            composeRule.onNodeWithTag("editor_new_file_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_new_file_path_input").performTextInput("Existing.kt")
            composeRule.onNodeWithTag("editor_new_file_confirm_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("already exists", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("val preserved = true\n", existingNode.readText())
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun bidirectionalChatEditorHandoff_worksInCompactLayout() {
        runBidirectionalChatEditorHandoffTest(isExpanded = false)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun bidirectionalChatEditorHandoff_worksInExpandedLayoutWithSideBySideExplorer() {
        runBidirectionalChatEditorHandoffTest(isExpanded = true)
    }

    @Test
    fun largeFileBannerAndBinaryAndOversizedFileRejectionsWorkSafely() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ALimitsRepo"
        val rootDir = InMemorySafNode("LimitsRepo", isDir = true)
        val largeText = (1..4_200).joinToString("\n") { idx -> "val line_$idx = \"0123456789abcdef\"" }
        assertTrue(largeText.encodeToByteArray().size > CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES)
        assertTrue(largeText.encodeToByteArray().size <= WorkspaceDefaults.DEFAULT_MAX_READ_BYTES)

        rootDir.addChildFile("Large.kt", largeText)
        rootDir.addChildBytes("Binary.bin", byteArrayOf(0x41, 0x00, 0x42, 0x00))
        rootDir.addChildBytes(
            "TooBig.txt",
            ByteArray(WorkspaceDefaults.DEFAULT_MAX_READ_BYTES + 256) { 'x'.code.toByte() },
        )
        safRootProvider.roots[treeUri] = rootDir

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()

            lateinit var vm: WorkspaceViewModel
            scenario.onActivity { activity ->
                vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                vm.openSafFolder(treeUri, "LimitsRepo")
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Large.kt").fetchSemanticsNodes().isNotEmpty()
            }

            // Large file (> 128 KB and <= 512 KB) opens with plain-text fallback banner.
            scenario.onActivity {
                vm.openFileInEditor("Large.kt")
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_large_file_banner").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("editor_large_file_banner").performScrollTo().assertIsDisplayed()
            assertTrue(vm.uiState.value.editorState.activeTab!!.isSyntaxHighlightingDisabled)

            // Binary file (NUL bytes) fails cleanly without opening tab or crashing.
            scenario.onActivity {
                vm.openFileInEditor("Binary.bin")
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Binary", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertFalse(vm.uiState.value.editorState.tabs.any { it.relativePath == "Binary.bin" })

            // Oversized file (> 512 KB) fails cleanly without opening tab or crashing.
            scenario.onActivity {
                vm.openFileInEditor("TooBig.txt")
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("exceeds", substring = true, ignoreCase = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertFalse(vm.uiState.value.editorState.tabs.any { it.relativePath == "TooBig.txt" })
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun expandedViewerOpenInEditor_patchSyncsCleanTab_andWorkspaceSwitchClearsEditor() {
        val treeUri1 = "content://com.android.externalstorage.documents/tree/primary%3ARepoOne"
        val root1 = InMemorySafNode("RepoOne", isDir = true)
        root1.addChildDir("src").addChildFile("Main.kt", "fun v1() = 1\n")
        safRootProvider.roots[treeUri1] = root1

        val treeUri2 = "content://com.android.externalstorage.documents/tree/primary%3ARepoTwo"
        val root2 = InMemorySafNode("RepoTwo", isDir = true)
        root2.addChildFile("Other.kt", "fun other() = 2\n")
        safRootProvider.roots[treeUri2] = root2

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()

            lateinit var vm: WorkspaceViewModel
            scenario.onActivity { activity ->
                vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                vm.openSafFolder(treeUri2, "RepoTwo")
                vm.openSafFolder(treeUri1, "RepoOne")
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("src/Main.kt").fetchSemanticsNodes().isNotEmpty()
            }

            // In expanded FILES_AND_SEARCH, tapping a file keeps file viewer visible + exposes Open in Editor.
            composeRule.onNodeWithText("src/Main.kt").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("workspace_file_viewer").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("workspace_viewer_open_in_editor_button").assertIsDisplayed().performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_tab_src/Main.kt").fetchSemanticsNodes().isNotEmpty()
            }

            // Apply a patch in Patch Tool and verify the clean open editor tab syncs automatically.
            composeRule.onNodeWithTag("workspace_tab_patch").performClick()
            composeRule.waitForIdle()
            val patch = """
                |--- a/src/Main.kt
                |+++ b/src/Main.kt
                |@@ -1 +1 @@
                |-fun v1() = 1
                |+fun v1() = 42
            """.trimMargin()
            composeRule.onNodeWithTag("workspace_patch_text_input").performTextInput(patch)
            composeRule.onNodeWithTag("workspace_patch_apply_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Applied patch", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("workspace_tab_editor").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_text_field").assertTextContains("fun v1() = 42", substring = true)

            // Switching workspace clears editor tabs cleanly.
            val repoTwoId = container.workspacesRepository.workspaces.value.first { it.displayName == "RepoTwo" }.id
            scenario.onActivity {
                vm.selectWorkspace(repoTwoId)
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Other.kt").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(vm.uiState.value.editorState.tabs.isEmpty())
            assertEquals("RepoTwo", vm.uiState.value.activeWorkspace?.displayName)
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun goToLineJumpIsConsumedAndDoesNotReplayAcrossInspectorAndDestinationSwitches() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3AJumpFlowRepo"
        val root = InMemorySafNode("JumpFlowRepo", isDir = true)
        val initialContent = (1..30).joinToString("\n") { line -> "val line$line = $line" } + "\n"
        root.addChildDir("src").addChildFile("Long.kt", initialContent)
        safRootProvider.roots[treeUri] = root

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()

            lateinit var vm: WorkspaceViewModel
            scenario.onActivity { activity ->
                vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                vm.openSafFolder(treeUri, "JumpFlowRepo")
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("src/Long.kt").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("src/Long.kt").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("workspace_viewer_open_in_editor_button")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("workspace_viewer_open_in_editor_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_tab_src/Long.kt").fetchSemanticsNodes().isNotEmpty()
            }

            // Trigger Go to Line 25 and confirm the jump runs and is consumed by the ViewModel.
            val line25Offset = initialContent.indexOf("val line25 = 25")
            composeRule.onNodeWithTag("editor_goto_line_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_goto_line_input").performTextClearance()
            composeRule.onNodeWithTag("editor_goto_line_input").performTextInput("25")
            composeRule.onNodeWithTag("editor_goto_line_confirm_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                val nodes = composeRule.onAllNodesWithTag("editor_text_field").fetchSemanticsNodes()
                nodes.isNotEmpty() &&
                    nodes.first().config[SemanticsProperties.TextSelectionRange] == TextRange(line25Offset) &&
                    vm.uiState.value.editorState.activeTab?.cursorLine == 25 &&
                    vm.uiState.value.editorJumpOffset == null &&
                    vm.uiState.value.editorJumpTabPath == null
            }

            // Move cursor to line 3 and make an edit on line 3.
            val line3Offset = initialContent.indexOf("val line3 = 3")
            composeRule.onNodeWithTag("editor_text_field")
                .performTextInputSelection(TextRange(line3Offset))
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_text_field").performTextInput("/*e*/")
            composeRule.waitForIdle()
            assertEquals(3, vm.uiState.value.editorState.activeTab?.cursorLine)

            // Switch away to Files & Search (disposes CodeEditorPane), then return to Editor.
            composeRule.onNodeWithTag("workspace_tab_files").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNodeWithTag("workspace_tab_editor").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_text_field").fetchSemanticsNodes().isNotEmpty()
            }

            assertEquals(3, vm.uiState.value.editorState.activeTab?.cursorLine)
            assertNull(vm.uiState.value.editorJumpOffset)
            assertNull(vm.uiState.value.editorJumpTabPath)
            assertEquals(
                TextRange(line3Offset),
                composeRule.onNodeWithTag("editor_text_field")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.TextSelectionRange],
            )

            // Switch destination away to Chat (disposes WorkspaceScreen/CodeEditorPane), then return.
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_text_field").fetchSemanticsNodes().isNotEmpty()
            }

            assertEquals(3, vm.uiState.value.editorState.activeTab?.cursorLine)
            assertNull(vm.uiState.value.editorJumpOffset)
            assertNull(vm.uiState.value.editorJumpTabPath)
            assertEquals(
                TextRange(line3Offset),
                composeRule.onNodeWithTag("editor_text_field")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.TextSelectionRange],
            )
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun compactMode_targetLineJumpConsumedOnceAndStaleTickDoesNotClearNewJump() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ACompactJumpRepo"
        val root = InMemorySafNode("CompactJumpRepo", isDir = true)
        val initialContent = (1..25).joinToString("\n") { line -> "val item$line = $line" } + "\n"
        root.addChildDir("src").addChildFile("Items.kt", initialContent)
        safRootProvider.roots[treeUri] = root

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_compact_layout").assertIsDisplayed()

            lateinit var vm: WorkspaceViewModel
            scenario.onActivity { activity ->
                vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                vm.openSafFolder(treeUri, "CompactJumpRepo")
            }

            composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_editor").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_patch").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_runner").assertIsDisplayed()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("src/Items.kt").fetchSemanticsNodes().isNotEmpty()
            }

            val line20Offset = initialContent.indexOf("val item20 = 20")
            scenario.onActivity {
                vm.openFileInEditor("src/Items.kt", targetLine = 20, switchToEditorTab = true)
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                val nodes = composeRule.onAllNodesWithTag("editor_text_field").fetchSemanticsNodes()
                nodes.isNotEmpty() &&
                    nodes.first().config[SemanticsProperties.TextSelectionRange] == TextRange(line20Offset) &&
                    vm.uiState.value.editorState.activeTab?.cursorLine == 20 &&
                    vm.uiState.value.editorJumpOffset == null &&
                    vm.uiState.value.editorJumpTabPath == null
            }

            val firstTick = vm.uiState.value.editorJumpTick
            assertTrue(firstTick > 0)

            // Move cursor to line 2 and switch away to Files & Search, then back to Editor.
            val line2Offset = initialContent.indexOf("val item2 = 2")
            composeRule.onNodeWithTag("editor_text_field")
                .performScrollTo()
                .performTextInputSelection(TextRange(line2Offset))
            composeRule.waitForIdle()
            assertEquals(2, vm.uiState.value.editorState.activeTab?.cursorLine)

            composeRule.onNodeWithTag("workspace_tab_files").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNodeWithTag("workspace_tab_editor").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_text_field").fetchSemanticsNodes().isNotEmpty()
            }

            assertEquals(2, vm.uiState.value.editorState.activeTab?.cursorLine)
            assertNull(vm.uiState.value.editorJumpOffset)
            assertNull(vm.uiState.value.editorJumpTabPath)
            assertEquals(
                TextRange(line2Offset),
                composeRule.onNodeWithTag("editor_text_field")
                    .performScrollTo()
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.TextSelectionRange],
            )

            // A stale tick callback must not clear a newly queued jump while on another inspector tab.
            composeRule.onNodeWithTag("workspace_tab_files").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isEmpty()
            }
            scenario.onActivity {
                vm.goToLineInEditor(15)
                vm.consumeEditorCursorJump(firstTick)
            }
            composeRule.waitForIdle()
            val line15Offset = initialContent.indexOf("val item15 = 15")
            assertEquals(line15Offset, vm.uiState.value.editorJumpOffset)
            assertEquals("src/Items.kt", vm.uiState.value.editorJumpTabPath)

            // Returning to Editor applies the pending jump once and consumes it.
            composeRule.onNodeWithTag("workspace_tab_editor").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                val nodes = composeRule.onAllNodesWithTag("editor_text_field").fetchSemanticsNodes()
                nodes.isNotEmpty() &&
                    nodes.first().config[SemanticsProperties.TextSelectionRange] == TextRange(line15Offset) &&
                    vm.uiState.value.editorState.activeTab?.cursorLine == 15 &&
                    vm.uiState.value.editorJumpOffset == null &&
                    vm.uiState.value.editorJumpTabPath == null
            }
        }
    }

    private fun runBidirectionalChatEditorHandoffTest(isExpanded: Boolean) {
        seedInstalledModel()
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3AHandoffRepo"
        val root = InMemorySafNode("HandoffRepo", isDir = true)
        val srcDir = root.addChildDir("src")
        val initialAppText = """
            package demo

            fun one() = 1
            fun two() = 2
            fun three() = 3
            fun greet(): String {
                return "old"
            }
        """.trimIndent() + "\n"
        srcDir.addChildFile("App.kt", initialAppText)
        safRootProvider.roots[treeUri] = root

        runBlocking {
            container.workspacesRepository.upsert(
                WorkspaceRecord(
                    id = "ws_handoff_1",
                    displayName = "HandoffRepo",
                    backing = WorkspaceBacking.SAF_TREE,
                    safTreeUri = treeUri,
                    createdAtUtc = "2026-12-04T00:00:00Z",
                    lastOpenedAtUtc = "2026-12-04T00:00:00Z",
                ),
                setActive = true,
            )
        }

        val patch = """
            --- a/src/App.kt
            +++ b/src/App.kt
            @@ -6,3 +6,3 @@
             fun greet(): String {
            -    return "old"
            +    return "new"
             }
        """.trimIndent()

        fakeEngine.config = fakeEngine.config.copy(
            chunkMatcher = { prompt ->
                when {
                    prompt.contains("[Step 1]") -> listOf(
                        FakeStreamChunk.Thinking("Preparing patch for src/App.kt."),
                        FakeStreamChunk.ToolCall(
                            toolName = "apply_patch",
                            arguments = buildJsonObject {
                                put("path", "src/App.kt")
                                put("patch", patch)
                            },
                        ),
                    )
                    else -> listOf(
                        FakeStreamChunk.Thinking("Reading src/App.kt first."),
                        FakeStreamChunk.ToolCall(
                            toolName = "read_file",
                            arguments = buildJsonObject {
                                put("path", "src/App.kt")
                                put("startLine", 4)
                            },
                        ),
                    )
                }
            },
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("nav_chat").performClick()
            advanceComposeFramesOnly(totalMs = 64L)

            if (isExpanded) {
                composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
            } else {
                composeRule.onNodeWithTag("chat_compact_layout").assertIsDisplayed()
            }

            composeRule.onNodeWithTag("chat_empty_load_model_button").performClick()
            waitUntilWithClock {
                fakeEngine.activeBackend != null
            }

            composeRule.onNodeWithTag("chat_agent_chip").performClick()
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Inspect and patch src/App.kt")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock(timeoutMs = 10_000L) {
                container.chatSessionController.uiState.value.pendingApprovalCallId != null
            }
            val assistantTurnBeforeHandoff = container.chatSessionController.uiState.value.messages.last()
            val readCallId = assistantTurnBeforeHandoff.toolCalls.first { it.toolName == "read_file" }.id
            val patchCallId = assistantTurnBeforeHandoff.toolCalls.first { it.toolName == "apply_patch" }.id
            advanceComposeFramesOnly(totalMs = 64L)

            // Verify both read_file and InlineDiffCard expose Open in Editor.
            waitUntilWithClock {
                composeRule.onAllNodesWithTag("chat_open_in_editor_$readCallId")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("chat_messages_list").performTouchInput { swipeUp() }
            advanceComposeFramesOnly(totalMs = 64L)

            waitUntilWithClock {
                composeRule.onAllNodesWithTag("chat_open_in_editor_$patchCallId")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Re-enable autoAdvance once streaming is paused on HITL and tap Open in Editor on InlineDiffCard.
            composeRule.mainClock.autoAdvance = true
            composeRule.onNodeWithTag("chat_open_in_editor_$patchCallId").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithTag("editor_tab_src/App.kt").fetchSemanticsNodes().isNotEmpty()
            }

            if (isExpanded) {
                composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
                composeRule.waitUntil(timeoutMillis = 5_000L) {
                    composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isNotEmpty() &&
                        composeRule.onAllNodesWithTag("editor_tab_src/App.kt").fetchSemanticsNodes().isNotEmpty() &&
                        composeRule.onAllNodesWithText("src/App.kt").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithText("src/App.kt").assertIsDisplayed()
                composeRule.onNodeWithTag("workspace_new_file_button").assertIsDisplayed()
            } else {
                composeRule.onNodeWithTag("workspace_compact_layout").assertIsDisplayed()
                composeRule.waitUntil(timeoutMillis = 5_000L) {
                    composeRule.onAllNodesWithTag("editor_pane").fetchSemanticsNodes().isNotEmpty() &&
                        composeRule.onAllNodesWithTag("editor_tab_src/App.kt").fetchSemanticsNodes().isNotEmpty()
                }
            }

            composeRule.onNodeWithTag("editor_text_field")
                .performScrollTo()
                .assertTextContains("fun greet()", substring = true)

            // Tap Ask Chat in Editor toolbar -> navigates to Chat with composer prefilled and history preserved.
            val askChatNode = composeRule.onNodeWithTag("editor_ask_chat_button")
            if (!isExpanded) {
                askChatNode.performScrollTo()
            }
            askChatNode.performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("chat_composer_input").fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("chat_composer_input")
                .assertTextContains("src/App.kt", substring = true)
            composeRule.onNodeWithTag("chat_composer_input")
                .assertTextContains("around line 6", substring = true)
            // Existing chat turns remain intact.
            assertEquals(2, container.chatSessionController.uiState.value.messages.size)
            composeRule.onNodeWithText("Inspect and patch src/App.kt").assertIsDisplayed()
        }
    }

    private fun waitUntilWithClock(
        timeoutMs: Long = 5_000L,
        stepMs: Long = 20L,
        failureInfo: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        var elapsed = 0L
        while (!condition()) {
            if (elapsed >= timeoutMs) {
                val extra = failureInfo()
                throw AssertionError(
                    "Condition was not satisfied within ${timeoutMs}ms" + if (extra.isNotEmpty()) ": $extra" else "",
                )
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            composeRule.mainClock.advanceTimeBy(stepMs)
            elapsed += stepMs
        }
        assertTrue(condition())
    }

    private fun advanceComposeFramesOnly(totalMs: Long, stepMs: Long = 16L) {
        var remaining = totalMs
        while (remaining > 0L) {
            val step = minOf(stepMs, remaining)
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(step)
            remaining -= step
        }
    }

    private fun seedInstalledModel() {
        val modelFile = File(container.modelsDir, "qwen-2.5-coder-3b-int4.litertlm").apply {
            parentFile?.mkdirs()
            writeText("fake-litertlm-model-data")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = "qwen-2.5-coder-3b-int4",
                    displayName = "Qwen 2.5 Coder 3B (INT4)",
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = modelFile.length(),
                    sha256 = "0".repeat(64),
                    source = ModelSource.CATALOG_DOWNLOAD,
                    installedAtEpochMs = 1_700_000_000_000L,
                    estimatedRamMb = 3200,
                ),
            )
        }
    }

    private class FixedMemoryMonitor(
        private val totalRamMb: Long,
        private val availableRamMb: Long,
    ) : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = totalRamMb
        override fun deviceAvailableRamMb(): Long = availableRamMb
        override fun currentProcessMemoryMb(): Long = 512L
    }

    private class InMemoryHfTokenStore : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = token.trim().ifEmpty { null }
        }
        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
    }

    private class InMemorySafTreeRootProvider : SafTreeRootProvider {
        val roots = linkedMapOf<String, InMemorySafNode>()
        override fun openRoot(treeUri: String): SafTreeNode? = roots[treeUri]
    }

    private class InMemorySafNode(
        override val name: String,
        private val isDir: Boolean,
        private var contentBytes: ByteArray = ByteArray(0),
    ) : SafTreeNode {
        private val children = linkedMapOf<String, InMemorySafNode>()

        override val isDirectory: Boolean get() = isDir
        override val isFile: Boolean get() = !isDir
        override val sizeBytes: Long get() = if (isDir) 0L else contentBytes.size.toLong()

        fun addChildDir(name: String): InMemorySafNode {
            val child = InMemorySafNode(name = name, isDir = true)
            children[name] = child
            return child
        }

        fun addChildFile(name: String, text: String): InMemorySafNode =
            addChildBytes(name, text.toByteArray(Charsets.UTF_8))

        fun addChildBytes(name: String, bytes: ByteArray): InMemorySafNode {
            val child = InMemorySafNode(
                name = name,
                isDir = false,
                contentBytes = bytes,
            )
            children[name] = child
            return child
        }

        fun readText(): String = contentBytes.toString(Charsets.UTF_8)

        override fun listChildren(): List<SafTreeNode> = children.values.toList()

        override fun findChild(name: String): SafTreeNode? = children[name]

        override fun createDirectory(name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: addChildDir(name)
        }

        override fun createFile(mimeType: String, name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: addChildFile(name, "")
        }

        override fun openInputStream(): InputStream? =
            if (isDir) null else ByteArrayInputStream(contentBytes)

        override fun openOutputStreamForOverwrite(): OutputStream? {
            if (isDir) return null
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    contentBytes = toByteArray()
                }
            }
        }
    }
}
