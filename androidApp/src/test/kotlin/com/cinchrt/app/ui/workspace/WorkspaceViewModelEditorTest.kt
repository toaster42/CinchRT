package com.cinchrt.app.ui.workspace

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.ui.editor.CodeEditorPane
import com.cinchrt.app.ui.theme.CinchRtTheme
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.SafTreeNode
import com.cinchrt.app.workspace.SafTreeRootProvider
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import kotlinx.coroutines.Dispatchers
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
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class WorkspaceViewModelEditorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var safRootProvider: InMemorySafTreeRootProvider
    private lateinit var container: AppContainer
    private lateinit var viewModelStore: ViewModelStore
    private lateinit var viewModel: WorkspaceViewModel

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        safRootProvider = InMemorySafTreeRootProvider()
        viewModelStore = ViewModelStore()

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok"))),
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 8_192L, availableRamMb = 4_096L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
            commandExecutor = FakeCommandExecutor(),
            gitTokenStore = InMemoryGitTokenStore(),
            safTreeRootProvider = safRootProvider,
        )
        viewModel = ViewModelProvider(viewModelStore, container.viewModelFactory)[WorkspaceViewModel::class.java]
        drainMainLooper()
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
    }

    @Test
    fun mountedReloadDropsSelectionBeforeResize() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AReload"
        val root = InMemorySafNode("Reload", isDir = true)
        val file = root.addChildFile("Main.kt", "abc\ndefghi")
        safRootProvider.roots[uri] = root
        viewModel.openSafFolder(uri, "Reload")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Main.kt" } }
        viewModel.openFileInEditor("Main.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTabPath == "Main.kt" }
        val expanded = mutableStateOf(true)
        composeRule.setContent {
            CinchRtTheme { WorkspaceScreen(viewModel, isExpanded = expanded.value) }
        }
        val field = composeRule.onNodeWithTag("editor_text_field")
        for (replacement in listOf("abc\nnew material", "abc\nx")) {
            field.performClick().performTextInputSelection(TextRange(5, 8))
            assertEquals(TextRange(5, 8), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            file.openOutputStreamForOverwrite()!!.use { it.write(replacement.toByteArray()) }
            composeRule.runOnIdle { viewModel.reloadActiveEditorFile() }
            awaitCondition { viewModel.uiState.value.editorState.activeTab?.content == replacement }
            field.assertTextContains(replacement)
            assertEquals(TextRange(4), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            composeRule.runOnIdle { expanded.value = !expanded.value }
            assertEquals(TextRange(4), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        field.performTextInput("X")
        composeRule.waitForIdle()
        assertEquals("abc\nXx", viewModel.uiState.value.editorState.activeTab?.content)
    }

    @Test
    fun resizeDoesNotReplayJumpOrTransferSelectionToReopenedFiles() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AEditor"
        val expanded = mutableStateOf(true)
        val mounted = mutableStateOf(true)
        fun openWorkspace(name: String): InMemorySafNode {
            val root = InMemorySafNode(name, isDir = true)
            val file = root.addChildFile("Main.kt", "abc\ndefghi")
            safRootProvider.roots[uri + name] = root
            viewModel.openSafFolder(uri + name, name)
            awaitCondition {
                viewModel.uiState.value.editorState.activeTab == null &&
                    viewModel.uiState.value.files.any { it.relativePath == "Main.kt" }
            }
            viewModel.openFileInEditor("Main.kt")
            awaitCondition { viewModel.uiState.value.editorState.activeTabPath == "Main.kt" }
            return file
        }
        openWorkspace("First")
        composeRule.setContent {
            CinchRtTheme { if (mounted.value) WorkspaceScreen(viewModel, isExpanded = expanded.value) }
        }
        val field = composeRule.onNodeWithTag("editor_text_field")
        fun selection() = field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
        field.performClick().performTextInputSelection(TextRange(7))
        composeRule.runOnIdle { viewModel.goToLineInEditor(1) }
        composeRule.waitForIdle()
        assertEquals(TextRange.Zero, selection())
        assertNull(viewModel.uiState.value.editorJumpOffset)
        field.performTextInputSelection(TextRange(6))
        for (wide in listOf(false, true)) {
            composeRule.runOnIdle { expanded.value = wide }
            assertEquals(TextRange(6), selection())
        }
        assertFalse(requireNotNull(viewModel.uiState.value.editorState.activeTab).canUndo)
        composeRule.runOnIdle { viewModel.requestCloseEditorTab("Main.kt") }
        composeRule.waitForIdle()
        composeRule.runOnIdle { viewModel.openFileInEditor("Main.kt") }
        awaitCondition { viewModel.uiState.value.editorState.activeTabPath == "Main.kt" }
        assertEquals(TextRange.Zero, selection())
        field.performClick().performTextInputSelection(TextRange(7))
        val replacement = openWorkspace("Second")
        assertEquals(TextRange.Zero, selection())

        // The buffer can change while the old field is unmounted during recreation.
        field.performClick().performTextInputSelection(TextRange(7))
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
        replacement.openOutputStreamForOverwrite()!!.use { it.write("abc\nx".toByteArray()) }
        composeRule.runOnIdle { viewModel.reloadActiveEditorFile() }
        awaitCondition { viewModel.uiState.value.editorState.activeTab?.content == "abc\nx" }
        composeRule.runOnIdle { mounted.value = true }
        assertEquals(TextRange(4), selection())
    }

    @Test
    fun resizeRetainsMidLineCaret() = checkResize(TextRange(7), false, "defXghi!")

    @Test
    fun resizeRetainsSelection() = checkResize(TextRange(5, 8), true, "dXhi!")

    @Test
    fun resizeRetainsReverseSelection() = checkResize(TextRange(8, 5), true, "dXhi!")

    private fun checkResize(selection: TextRange, initialExpanded: Boolean, expected: String) {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AResize"
        val root = InMemorySafNode("Resize", isDir = true)
        val file = root.addChildFile("Main.kt", "abc\ndefghi")
        safRootProvider.roots[uri] = root
        viewModel.openSafFolder(uri, "Resize")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Main.kt" } }
        viewModel.openFileInEditor("Main.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTabPath == "Main.kt" }
        val expanded = mutableStateOf(initialExpanded)
        composeRule.setContent {
            CinchRtTheme { WorkspaceScreen(viewModel, isExpanded = expanded.value) }
        }
        val field = composeRule.onNodeWithTag("editor_text_field")
        field.performClick().performTextInputSelection(TextRange(10))
        field.performTextInput("!")
        field.performSemanticsAction(SemanticsActions.SetSelection) { it(selection.start, selection.end, false) }
        for (wide in listOf(initialExpanded, !initialExpanded, initialExpanded)) {
            composeRule.runOnIdle { expanded.value = wide }
            composeRule.onNodeWithTag(if (wide) "workspace_expanded_layout" else "workspace_compact_layout")
                .assertExists()
            assertEquals(selection, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            val tab = requireNotNull(viewModel.uiState.value.editorState.activeTab)
            assertEquals("Main.kt", tab.relativePath)
            assertEquals("abc\ndefghi!", tab.content)
            assertTrue(tab.isDirty)
        }
        field.performTextInput("X")
        composeRule.waitForIdle()
        assertEquals("abc\n$expected", viewModel.uiState.value.editorState.activeTab?.content)
        assertEquals("abc\ndefghi", file.openInputStream()?.bufferedReader()?.use { it.readText() })
    }

    @Test
    fun openFileInEditor_abortsWhenWorkspaceSwitchesDuringSuspendedRead() {
        val uri1 = "content://com.android.externalstorage.documents/tree/primary%3ARepoOne"
        val root1 = InMemorySafNode("RepoOne", isDir = true)
        val mainFile1 = root1.addChildFile("Main.kt", "fun repoOne() = 1\n")
        safRootProvider.roots[uri1] = root1

        val uri2 = "content://com.android.externalstorage.documents/tree/primary%3ARepoTwo"
        val root2 = InMemorySafNode("RepoTwo", isDir = true)
        root2.addChildFile("Other.kt", "fun repoTwo() = 2\n")
        safRootProvider.roots[uri2] = root2

        viewModel.openSafFolder(uri2, "RepoTwo")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Other.kt" } }
        val ws2Id = viewModel.uiState.value.activeWorkspace!!.id

        viewModel.openSafFolder(uri1, "RepoOne")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Main.kt" } }

        val gate = IoGate()
        mainFile1.setReadGate(gate)

        viewModel.openFileInEditor("Main.kt", targetLine = 1, switchToEditorTab = true)
        assertTrue(gate.entered.await(5, TimeUnit.SECONDS))

        viewModel.selectWorkspace(ws2Id)
        awaitCondition {
            viewModel.uiState.value.activeWorkspace?.id == ws2Id &&
                viewModel.uiState.value.files.any { it.relativePath == "Other.kt" }
        }

        gate.release.countDown()
        assertTrue(gate.completed.await(5, TimeUnit.SECONDS))
        drainMainLooper()

        val state = viewModel.uiState.value
        assertEquals(ws2Id, state.activeWorkspace?.id)
        assertTrue(state.editorState.tabs.isEmpty())
        assertNull(state.errorMessage)
        assertEquals(listOf("Other.kt"), state.files.map { it.relativePath })
    }

    @Test
    fun openFileInEditor_abortsWhenSameWorkspaceReopenedDuringSuspendedRead() {
        val uri1 = "content://com.android.externalstorage.documents/tree/primary%3ASameRepo"
        val root1 = InMemorySafNode("SameRepo", isDir = true)
        val mainFile1 = root1.addChildFile("Main.kt", "fun stale() = 1\n")
        safRootProvider.roots[uri1] = root1

        viewModel.openSafFolder(uri1, "SameRepo")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Main.kt" } }
        val ws1Id = viewModel.uiState.value.activeWorkspace!!.id

        val gate = IoGate()
        mainFile1.setReadGate(gate)

        viewModel.openFileInEditor("Main.kt")
        assertTrue(gate.entered.await(5, TimeUnit.SECONDS))

        // Re-open the same SAF folder, which reuses existing WorkspaceRecord.id and clears editor state.
        viewModel.openSafFolder(uri1, "SameRepoReopened")
        awaitCondition { viewModel.uiState.value.activeWorkspace?.displayName == "SameRepoReopened" }

        gate.release.countDown()
        assertTrue(gate.completed.await(5, TimeUnit.SECONDS))
        drainMainLooper()

        val state = viewModel.uiState.value
        assertEquals(ws1Id, state.activeWorkspace?.id)
        assertTrue(state.editorState.tabs.isEmpty())
        assertNull(state.errorMessage)
    }

    @Test
    fun saveActiveEditorFile_abortsMarkSavedAndUiMutationWhenWorkspaceSwitchesDuringSuspendedWrite() {
        val uri1 = "content://com.android.externalstorage.documents/tree/primary%3ASaveRepoOne"
        val root1 = InMemorySafNode("SaveRepoOne", isDir = true)
        val sharedFile1 = root1.addChildFile("Shared.kt", "val v = 1\n")
        safRootProvider.roots[uri1] = root1

        val uri2 = "content://com.android.externalstorage.documents/tree/primary%3ASaveRepoTwo"
        val root2 = InMemorySafNode("SaveRepoTwo", isDir = true)
        root2.addChildFile("Shared.kt", "val v2 = 2\n")
        safRootProvider.roots[uri2] = root2

        viewModel.openSafFolder(uri2, "SaveRepoTwo")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Shared.kt" } }
        val ws2Id = viewModel.uiState.value.activeWorkspace!!.id

        viewModel.openSafFolder(uri1, "SaveRepoOne")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Shared.kt" } }

        viewModel.openFileInEditor("Shared.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTab?.relativePath == "Shared.kt" }
        viewModel.updateEditorContent("val v = 100\n")

        val gate = IoGate()
        sharedFile1.setWriteGate(gate)

        viewModel.saveActiveEditorFile()
        assertTrue(gate.entered.await(5, TimeUnit.SECONDS))

        // Switch to RepoTwo and open + edit its identically named Shared.kt while RepoOne's write is in flight.
        viewModel.selectWorkspace(ws2Id)
        awaitCondition {
            viewModel.uiState.value.activeWorkspace?.id == ws2Id &&
                viewModel.uiState.value.files.any { it.relativePath == "Shared.kt" }
        }
        viewModel.openFileInEditor("Shared.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTab?.content == "val v2 = 2\n" }
        viewModel.updateEditorContent("val v2 = 999\n")

        gate.release.countDown()
        assertTrue(gate.completed.await(5, TimeUnit.SECONDS))
        drainMainLooper()

        val state = viewModel.uiState.value
        val activeTab = state.editorState.activeTab
        assertNotNull(activeTab)
        assertEquals("val v2 = 999\n", activeTab!!.content)
        assertEquals("val v2 = 2\n", activeTab.originalContent)
        assertTrue(activeTab.isDirty)
        assertFalse(activeTab.isSaving)
        assertFalse(state.statusMessage?.contains("Saved 'Shared.kt'") == true)
    }

    @Test
    fun reloadActiveEditorFile_abortsWhenWorkspaceSwitchesDuringSuspendedRead() {
        val uri1 = "content://com.android.externalstorage.documents/tree/primary%3AReloadRepoOne"
        val root1 = InMemorySafNode("ReloadRepoOne", isDir = true)
        val sharedFile1 = root1.addChildFile("Shared.kt", "val reloadOne = 1\n")
        safRootProvider.roots[uri1] = root1

        val uri2 = "content://com.android.externalstorage.documents/tree/primary%3AReloadRepoTwo"
        val root2 = InMemorySafNode("ReloadRepoTwo", isDir = true)
        root2.addChildFile("Shared.kt", "val reloadTwo = 2\n")
        safRootProvider.roots[uri2] = root2

        viewModel.openSafFolder(uri2, "ReloadRepoTwo")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Shared.kt" } }
        val ws2Id = viewModel.uiState.value.activeWorkspace!!.id

        viewModel.openSafFolder(uri1, "ReloadRepoOne")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Shared.kt" } }
        viewModel.openFileInEditor("Shared.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTab?.relativePath == "Shared.kt" }

        val gate = IoGate()
        sharedFile1.setReadGate(gate)

        viewModel.reloadActiveEditorFile()
        assertTrue(gate.entered.await(5, TimeUnit.SECONDS))

        viewModel.selectWorkspace(ws2Id)
        awaitCondition {
            viewModel.uiState.value.activeWorkspace?.id == ws2Id &&
                viewModel.uiState.value.files.any { it.relativePath == "Shared.kt" }
        }
        viewModel.openFileInEditor("Shared.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTab?.content == "val reloadTwo = 2\n" }

        gate.release.countDown()
        assertTrue(gate.completed.await(5, TimeUnit.SECONDS))
        drainMainLooper()

        val state = viewModel.uiState.value
        assertEquals("val reloadTwo = 2\n", state.editorState.activeTab?.content)
        assertFalse(state.statusMessage?.contains("Reloaded") == true)
    }

    @Test
    fun createNewFileInEditor_abortsWhenWorkspaceRemovedDuringSuspendedExistsCheck() {
        val uri1 = "content://com.android.externalstorage.documents/tree/primary%3ACreateRepoOne"
        val root1 = InMemorySafNode("CreateRepoOne", isDir = true)
        safRootProvider.roots[uri1] = root1

        viewModel.openSafFolder(uri1, "CreateRepoOne")
        awaitCondition { viewModel.uiState.value.activeWorkspace != null }
        val ws1Id = viewModel.uiState.value.activeWorkspace!!.id

        val gate = IoGate()
        root1.setFindChildGate(gate)

        viewModel.createNewFileInEditor("NewFile.kt")
        assertTrue(gate.entered.await(5, TimeUnit.SECONDS))

        viewModel.removeWorkspace(ws1Id)
        awaitCondition { viewModel.uiState.value.activeWorkspace == null }

        gate.release.countDown()
        assertTrue(gate.completed.await(5, TimeUnit.SECONDS))
        drainMainLooper()

        val state = viewModel.uiState.value
        assertNull(state.activeWorkspace)
        assertTrue(state.editorState.tabs.isEmpty())
        assertNull(root1.findChild("NewFile.kt"))
        assertFalse(state.statusMessage?.contains("Created 'NewFile.kt'") == true)
    }

    @Test
    fun findNextAndFindPrevious_emitTabScopedJumpOffsetsMoveCursorAndClearOnTabSwitch() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AFindJumpRepo"
        val root = InMemorySafNode("FindJumpRepo", isDir = true)
        val lines = (1..80).map { lineNum ->
            when (lineNum) {
                2 -> "val alphaTarget = 1"
                40 -> "val alphaTarget = 2"
                75 -> "val alphaTarget = 3"
                else -> "val fillerLine$lineNum = $lineNum"
            }
        }
        val multiContent = lines.joinToString("\n")
        root.addChildFile("Multi.kt", multiContent)
        root.addChildFile("Other.kt", "fun other() = 0\n")
        safRootProvider.roots[uri] = root

        viewModel.openSafFolder(uri, "FindJumpRepo")
        awaitCondition { viewModel.uiState.value.files.any { it.relativePath == "Multi.kt" } }

        viewModel.openFileInEditor("Other.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTab?.relativePath == "Other.kt" }
        viewModel.openFileInEditor("Multi.kt")
        awaitCondition { viewModel.uiState.value.editorState.activeTab?.relativePath == "Multi.kt" }

        composeRule.setContent {
            val state by viewModel.uiState.collectAsState()
            CinchRtTheme {
                CodeEditorPane(
                    editorState = state.editorState,
                    onSelectTab = viewModel::selectEditorTab,
                    onRequestCloseTab = viewModel::requestCloseEditorTab,
                    onContentChange = viewModel::updateEditorContent,
                    onCursorLineChange = viewModel::updateEditorCursorLine,
                    onSave = viewModel::saveActiveEditorFile,
                    onUndo = viewModel::undoEditor,
                    onRedo = viewModel::redoEditor,
                    onToggleFind = { viewModel.toggleEditorFind() },
                    onFindQueryChange = { viewModel.updateEditorFindQuery(it) },
                    onFindMatchCaseChange = {
                        viewModel.updateEditorFindQuery(state.editorState.findState.query, it)
                    },
                    onReplacementChange = viewModel::updateEditorReplacement,
                    onFindNext = viewModel::findNextInEditor,
                    onFindPrevious = viewModel::findPreviousInEditor,
                    onReplaceCurrent = viewModel::replaceCurrentInEditor,
                    onReplaceAll = viewModel::replaceAllInEditor,
                    onGoToLine = viewModel::goToLineInEditor,
                    onReload = viewModel::reloadActiveEditorFile,
                    onAskChat = {},
                    onNewFileClick = {},
                    onConfirmDiscardClose = viewModel::confirmDiscardCloseEditorTab,
                    onCancelDiscardClose = viewModel::cancelCloseEditorTab,
                    cursorJumpOffset = state.editorJumpOffset,
                    cursorJumpTick = state.editorJumpTick,
                )
            }
        }

        composeRule.onNodeWithTag("editor_find_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_find_input").performTextInput("alphaTarget")
        composeRule.waitForIdle()

        val matchOffsets = viewModel.uiState.value.editorState.findState.matchRanges.map { it.first }
        assertEquals(3, matchOffsets.size)
        val tickBeforeNext = viewModel.uiState.value.editorJumpTick

        // Find Next moves to 2nd match (line 40), emits jump offset, and moves BasicTextField selection.
        composeRule.onNodeWithTag("editor_find_next").performClick()
        composeRule.waitForIdle()
        assertEquals(1, viewModel.uiState.value.editorState.findState.activeMatchIndex)
        assertEquals(40, viewModel.uiState.value.editorState.activeTab?.cursorLine)
        assertEquals(matchOffsets[1], viewModel.uiState.value.editorJumpOffset)
        assertEquals(tickBeforeNext + 1, viewModel.uiState.value.editorJumpTick)
        composeRule.onNodeWithText("2 / 3").assertExists()
        assertEquals(
            TextRange(matchOffsets[1]),
            composeRule.onNodeWithTag("editor_text_field")
                .fetchSemanticsNode()
                .config[SemanticsProperties.TextSelectionRange],
        )

        // Find Previous moves back to 1st match (line 2), emits jump offset, and updates selection.
        composeRule.onNodeWithTag("editor_find_prev").performClick()
        composeRule.waitForIdle()
        assertEquals(0, viewModel.uiState.value.editorState.findState.activeMatchIndex)
        assertEquals(2, viewModel.uiState.value.editorState.activeTab?.cursorLine)
        assertEquals(matchOffsets[0], viewModel.uiState.value.editorJumpOffset)
        assertEquals(tickBeforeNext + 2, viewModel.uiState.value.editorJumpTick)
        composeRule.onNodeWithText("1 / 3").assertExists()
        assertEquals(
            TextRange(matchOffsets[0]),
            composeRule.onNodeWithTag("editor_text_field")
                .fetchSemanticsNode()
                .config[SemanticsProperties.TextSelectionRange],
        )

        // Switching to Other.kt clears the tab-scoped jump offset so Other.kt keeps its own cursor.
        composeRule.onNodeWithTag("editor_tab_Other.kt").performClick()
        composeRule.waitForIdle()
        assertNull(viewModel.uiState.value.editorJumpOffset)
        assertEquals(
            TextRange(0),
            composeRule.onNodeWithTag("editor_text_field")
                .fetchSemanticsNode()
                .config[SemanticsProperties.TextSelectionRange],
        )
        composeRule.onNodeWithTag("editor_text_field").assertTextContains("fun other()", substring = true)

        // Calling Find Next/Prev with no matches on Other.kt must not emit a jump.
        val tickBeforeNoMatch = viewModel.uiState.value.editorJumpTick
        viewModel.findNextInEditor()
        viewModel.findPreviousInEditor()
        assertEquals(tickBeforeNoMatch, viewModel.uiState.value.editorJumpTick)
        assertNull(viewModel.uiState.value.editorJumpOffset)
    }

    private fun awaitCondition(
        timeoutMs: Long = 5_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Condition was not satisfied within ${timeoutMs}ms")
            }
            Thread.sleep(10L)
        }
    }

    private fun drainMainLooper() {
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5L)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private class IoGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)

        fun awaitPermission() {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Timed out waiting for IoGate release" }
        }
    }

    private class FakeCommandExecutor : CommandExecutor {
        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Ready",
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult =
            CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
    }

    private class InMemoryGitTokenStore : GitTokenStore {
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
        private val children = Collections.synchronizedMap(linkedMapOf<String, InMemorySafNode>())
        private val readGateRef = AtomicReference<IoGate?>(null)
        private val writeGateRef = AtomicReference<IoGate?>(null)
        private val findChildGateRef = AtomicReference<IoGate?>(null)

        override val isDirectory: Boolean get() = isDir
        override val isFile: Boolean get() = !isDir
        override val sizeBytes: Long get() = if (isDir) 0L else contentBytes.size.toLong()

        fun setReadGate(gate: IoGate) {
            readGateRef.set(gate)
        }

        fun setWriteGate(gate: IoGate) {
            writeGateRef.set(gate)
        }

        fun setFindChildGate(gate: IoGate) {
            findChildGateRef.set(gate)
        }

        fun addChildFile(name: String, text: String): InMemorySafNode {
            val child = InMemorySafNode(
                name = name,
                isDir = false,
                contentBytes = text.toByteArray(Charsets.UTF_8),
            )
            children[name] = child
            return child
        }

        override fun listChildren(): List<SafTreeNode> = children.values.toList()

        override fun findChild(name: String): SafTreeNode? {
            val gate = findChildGateRef.getAndSet(null)
            if (gate != null) {
                try {
                    gate.awaitPermission()
                    return children[name]
                } finally {
                    gate.completed.countDown()
                }
            }
            return children[name]
        }

        override fun createDirectory(name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: InMemorySafNode(name = name, isDir = true).also { children[name] = it }
        }

        override fun createFile(mimeType: String, name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: addChildFile(name, "")
        }

        override fun openInputStream(): InputStream? {
            if (isDir) return null
            val gate = readGateRef.getAndSet(null)
            if (gate != null) {
                gate.awaitPermission()
                return object : FilterInputStream(ByteArrayInputStream(contentBytes)) {
                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            gate.completed.countDown()
                        }
                    }
                }
            }
            return ByteArrayInputStream(contentBytes)
        }

        override fun openOutputStreamForOverwrite(): OutputStream? {
            if (isDir) return null
            val gate = writeGateRef.getAndSet(null)
            gate?.awaitPermission()
            return object : ByteArrayOutputStream() {
                override fun close() {
                    try {
                        super.close()
                        contentBytes = toByteArray()
                    } finally {
                        gate?.completed?.countDown()
                    }
                }
            }
        }
    }
}
