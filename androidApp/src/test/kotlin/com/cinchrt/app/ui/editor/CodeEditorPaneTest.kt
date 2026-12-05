package com.cinchrt.app.ui.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.unit.dp
import com.cinchrt.app.ui.theme.CinchRtTheme
import com.cinchrt.shared.editor.CodeLanguage
import com.cinchrt.shared.editor.CodeSyntaxHighlighter
import com.cinchrt.shared.editor.EditorStateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class CodeEditorPaneTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun syntaxHighlightTransformation_preservesExactLengthAndIdentityMappingAcrossLanguages() {
        val samples = listOf(
            CodeLanguage.KOTLIN to """
                // Greeting helper
                @Deprecated("old")
                fun greet(name: String): Int {
                    val count = 42
                    return count
                }
            """.trimIndent(),
            CodeLanguage.JSON to """
                {
                  "name": "cinchrt",
                  "version": 3,
                  "enabled": true
                }
            """.trimIndent(),
            CodeLanguage.XML to """
                <!-- Manifest -->
                <manifest package="com.cinchrt.app">
                    <application android:label="CinchRT" />
                </manifest>
            """.trimIndent(),
        )

        for ((language, source) in samples) {
            for (darkTheme in listOf(true, false)) {
                val transformation = SyntaxHighlightTransformation(
                    language = language,
                    isDarkTheme = darkTheme,
                    enabled = true,
                )
                val result = transformation.filter(AnnotatedString(source))

                assertEquals(source, result.text.text)
                assertEquals(source.length, result.text.length)
                assertSame(OffsetMapping.Identity, result.offsetMapping)
                assertTrue(
                    "Expected syntax spans for $language (dark=$darkTheme)",
                    result.text.spanStyles.isNotEmpty(),
                )
                for (offset in 0..source.length) {
                    assertEquals(offset, result.offsetMapping.originalToTransformed(offset))
                    assertEquals(offset, result.offsetMapping.transformedToOriginal(offset))
                }
            }
        }

        val disabledResult = SyntaxHighlightTransformation(
            language = CodeLanguage.KOTLIN,
            isDarkTheme = true,
            enabled = false,
        ).filter(AnnotatedString(samples.first().second))
        assertEquals(samples.first().second, disabledResult.text.text)
        assertSame(OffsetMapping.Identity, disabledResult.offsetMapping)
        assertTrue(disabledResult.text.spanStyles.isEmpty())
    }

    @Test
    fun multiTabDirtySaveUndoRedoReloadAndAskChatActionsWork() {
        val manager = EditorStateManager()
        manager.openFile(
            relativePath = "src/Main.kt",
            rawBytes = "fun main() {\n    println(\"hi\")\n}".encodeToByteArray(),
        )
        manager.openFile(
            relativePath = "config.json",
            rawBytes = "{\"port\": 8080}".encodeToByteArray(),
        )
        manager.selectTab("src/Main.kt")

        var savedCount = 0
        var reloadedCount = 0
        var askChatPrompt: String? = null
        var newFileClicks = 0

        composeRule.setContent {
            CinchRtTheme(darkTheme = true) {
                EditorHarness(
                    manager = manager,
                    isCompactEmbedded = false,
                    onSave = {
                        val active = manager.state.value.activeTab!!
                        manager.markSaved(active.relativePath, active.content, 1_000L)
                        savedCount++
                    },
                    onReload = {
                        val active = manager.state.value.activeTab!!
                        manager.reloadTab(active.relativePath, "fun main() {}".encodeToByteArray())
                        reloadedCount++
                    },
                    onAskChat = {
                        val active = manager.state.value.activeTab!!
                        askChatPrompt = manager.buildAskChatPrompt(active)
                    },
                    onNewFileClick = { newFileClicks++ },
                )
            }
        }

        composeRule.onNodeWithTag("editor_pane").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_tab_src/Main.kt").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_tab_config.json").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_line_gutter").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_save_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("editor_undo_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("editor_redo_button").assertIsNotEnabled()
        assertEquals(0, composeRule.onAllNodesWithTag("editor_dirty_dot_src/Main.kt").fetchSemanticsNodes().size)

        composeRule.onNodeWithTag("editor_text_field").performTextReplacement("fun main() {\n    println(\"updated\")\n}")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("editor_dirty_dot_src/Main.kt").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_save_button").assertIsEnabled()
        composeRule.onNodeWithTag("editor_undo_button").assertIsEnabled()

        composeRule.onNodeWithTag("editor_undo_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_text_field").assertTextContains("println(\"hi\")", substring = true)
        composeRule.onNodeWithTag("editor_redo_button").assertIsEnabled()

        composeRule.onNodeWithTag("editor_redo_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_text_field").assertTextContains("println(\"updated\")", substring = true)

        composeRule.onNodeWithTag("editor_save_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, savedCount)
        assertEquals(0, composeRule.onAllNodesWithTag("editor_dirty_dot_src/Main.kt").fetchSemanticsNodes().size)

        composeRule.onNodeWithTag("editor_ask_chat_button").performClick()
        assertTrue(askChatPrompt!!.contains("src/Main.kt"))

        composeRule.onNodeWithTag("editor_reload_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, reloadedCount)
        composeRule.onNodeWithTag("editor_text_field").assertTextContains("fun main() {}", substring = true)

        composeRule.onNodeWithTag("editor_new_file_button").performClick()
        assertEquals(1, newFileClicks)

        composeRule.onNodeWithTag("editor_tab_config.json").performClick()
        composeRule.waitForIdle()
        assertEquals("config.json", manager.state.value.activeTabPath)
        composeRule.onNodeWithTag("editor_text_field").assertTextContains("8080", substring = true)
    }

    @Test
    fun findAndReplaceBarNavigatesAndReplacesMatches() {
        val manager = EditorStateManager()
        manager.openFile(
            relativePath = "Notes.kt",
            rawBytes = "val alpha = 1\nval Alpha = 2\nval alphaTwo = 3".encodeToByteArray(),
        )

        composeRule.setContent {
            CinchRtTheme(darkTheme = false) {
                EditorHarness(manager = manager, isCompactEmbedded = false)
            }
        }

        assertEquals(0, composeRule.onAllNodesWithTag("editor_find_bar").fetchSemanticsNodes().size)
        composeRule.onNodeWithTag("editor_find_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_find_bar").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_find_input").performTextInput("alpha")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 / 3").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_find_next").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / 3").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_find_match_case").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_replace_input").performTextInput("beta")
        composeRule.onNodeWithTag("editor_replace_all").performClick()
        composeRule.waitForIdle()

        val content = manager.state.value.activeTab!!.content
        assertTrue(content.contains("val beta = 1"))
        assertTrue(content.contains("val Alpha = 2"))
        assertTrue(content.contains("val betaTwo = 3"))
    }

    @Test
    fun goToLineDialogAndDiscardUnsavedChangesDialogWork() {
        val manager = EditorStateManager()
        manager.openFile(
            relativePath = "Lines.kt",
            rawBytes = "line1\nline2\nline3\nline4".encodeToByteArray(),
        )

        composeRule.setContent {
            CinchRtTheme {
                EditorHarness(manager = manager, isCompactEmbedded = false)
            }
        }

        composeRule.onNodeWithTag("editor_goto_line_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_goto_line_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_goto_line_input").performTextClearance()
        composeRule.onNodeWithTag("editor_goto_line_input").performTextInput("3")
        composeRule.onNodeWithTag("editor_goto_line_confirm_button").performClick()
        composeRule.waitForIdle()

        assertEquals(3, manager.state.value.activeTab?.cursorLine)

        manager.updateActiveContent("modified line1\nline2\nline3\nline4")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_dirty_dot_Lines.kt").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_tab_close_Lines.kt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_discard_dialog").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_discard_cancel_button").performClick()
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithTag("editor_discard_dialog").fetchSemanticsNodes().size)
        assertEquals(1, manager.state.value.tabs.size)

        composeRule.onNodeWithTag("editor_tab_close_Lines.kt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_discard_confirm_button").performClick()
        composeRule.waitForIdle()
        assertTrue(manager.state.value.tabs.isEmpty())
        composeRule.onNodeWithTag("editor_new_file_button").assertIsDisplayed()
    }

    @Test
    fun largeFileShowsPlainTextBannerOver128Kb() {
        val manager = EditorStateManager()
        val largeContent = "a".repeat(CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES + 64)
        manager.openFile(
            relativePath = "Large.kt",
            rawBytes = largeContent.encodeToByteArray(),
        )

        composeRule.setContent {
            CinchRtTheme {
                EditorHarness(manager = manager, isCompactEmbedded = false)
            }
        }

        composeRule.onNodeWithTag("editor_large_file_banner").assertIsDisplayed()
        assertTrue(manager.state.value.activeTab!!.isSyntaxHighlightingDisabled)
    }

    @Test
    fun newFileDialogPrefillsDirectoryAndSubmitsTrimmedPath() {
        var createdPath: String? = null
        var dismissed = false

        composeRule.setContent {
            CinchRtTheme {
                NewFileDialog(
                    initialDirectory = "src/main",
                    onCreateFile = { createdPath = it },
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.onNodeWithTag("editor_new_file_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_new_file_path_input").performTextInput("Helper.kt")
        composeRule.onNodeWithTag("editor_new_file_confirm_button").performClick()

        assertEquals("src/main/Helper.kt", createdPath)
        assertFalse(dismissed)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun compactEmbeddedEditorInsideLazyColumnRendersAndToolbarButtonsAreClickable() {
        val manager = EditorStateManager()
        manager.openFile(
            relativePath = "Compact.kt",
            rawBytes = "fun compact() = 1\nfun two() = 2".encodeToByteArray(),
        )

        composeRule.setContent {
            CinchRtTheme {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    item {
                        EditorHarness(manager = manager, isCompactEmbedded = true)
                    }
                }
            }
        }

        composeRule.onNodeWithTag("editor_pane").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_save_button").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_undo_button").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_redo_button").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_find_toggle").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_goto_line_button").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_reload_button").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_ask_chat_button").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_line_gutter").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_text_field").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_find_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_find_bar").assertIsDisplayed()
    }

    @Test
    fun insertingNewlinesUpdatesCursorLineToNewLine() {
        val manager = EditorStateManager()
        manager.openFile(
            relativePath = "Lines.kt",
            rawBytes = "line1".encodeToByteArray(),
        )

        composeRule.setContent {
            CinchRtTheme {
                EditorHarness(manager = manager, isCompactEmbedded = false)
            }
        }

        composeRule.onNodeWithText("Lines.kt · Ln 1/1 · Kotlin").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_text_field").performTextReplacement("line1\n")
        composeRule.waitForIdle()

        assertEquals(2, manager.state.value.activeTab?.lineCount)
        assertEquals(2, manager.state.value.activeTab?.cursorLine)
        composeRule.onNodeWithText("Lines.kt · Ln 2/2 · Kotlin").assertIsDisplayed()

        composeRule.onNodeWithTag("editor_text_field").performTextReplacement("line1\nline2\nline3")
        composeRule.waitForIdle()

        assertEquals(3, manager.state.value.activeTab?.lineCount)
        assertEquals(3, manager.state.value.activeTab?.cursorLine)
        composeRule.onNodeWithText("Lines.kt · Ln 3/3 · Kotlin").assertIsDisplayed()
    }

    @Test
    fun goToLineJumpIsConsumedOnceAndDoesNotLeakAcrossTabSwitches() {
        val manager = EditorStateManager()
        val tabAContent = (1..10).joinToString("\n") { "alphaLine$it" }
        val tabBContent = (1..10).joinToString("\n") { "betaLine$it" }
        manager.openFile(relativePath = "TabA.kt", rawBytes = tabAContent.encodeToByteArray())
        manager.openFile(relativePath = "TabB.kt", rawBytes = tabBContent.encodeToByteArray())
        manager.selectTab("TabA.kt")

        composeRule.setContent {
            CinchRtTheme {
                EditorHarness(manager = manager, isCompactEmbedded = false)
            }
        }

        composeRule.onNodeWithTag("editor_goto_line_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_goto_line_input").performTextClearance()
        composeRule.onNodeWithTag("editor_goto_line_input").performTextInput("8")
        composeRule.onNodeWithTag("editor_goto_line_confirm_button").performClick()
        composeRule.waitForIdle()

        val expectedTabALine8Offset = tabAContent.indexOf("alphaLine8")
        val selectionAfterJump = composeRule.onNodeWithTag("editor_text_field")
            .fetchSemanticsNode()
            .config[SemanticsProperties.TextSelectionRange]
        assertEquals(TextRange(expectedTabALine8Offset), selectionAfterJump)
        assertEquals(8, manager.state.value.activeTab?.cursorLine)

        // Switch to Tab B while caller's jumpOffset/jumpTick remains non-null/positive
        composeRule.onNodeWithTag("editor_tab_TabB.kt").performClick()
        composeRule.waitForIdle()

        assertEquals("TabB.kt", manager.state.value.activeTabPath)
        assertEquals(1, manager.state.value.activeTab?.cursorLine)
        val tabBSelection = composeRule.onNodeWithTag("editor_text_field")
            .fetchSemanticsNode()
            .config[SemanticsProperties.TextSelectionRange]
        assertEquals(TextRange(0), tabBSelection)

        // Move Tab A cursor to line 2 in state and switch back to Tab A; old jump must not replay
        manager.selectTab("TabA.kt")
        manager.updateCursorLine(2)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_tab_TabB.kt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_tab_TabA.kt").performClick()
        composeRule.waitForIdle()

        val expectedTabALine2Offset = tabAContent.indexOf("alphaLine2")
        val tabAReentrySelection = composeRule.onNodeWithTag("editor_text_field")
            .fetchSemanticsNode()
            .config[SemanticsProperties.TextSelectionRange]
        assertEquals(TextRange(expectedTabALine2Offset), tabAReentrySelection)
    }

    @Test
    fun editorTextFieldFillsViewportDimensionsForShortContent() {
        val manager = EditorStateManager()
        manager.openFile(
            relativePath = "Short.kt",
            rawBytes = "val x = 1".encodeToByteArray(),
        )

        composeRule.setContent {
            CinchRtTheme {
                Box(modifier = Modifier.size(600.dp, 500.dp)) {
                    EditorHarness(manager = manager, isCompactEmbedded = false)
                }
            }
        }

        val paneBounds = composeRule.onNodeWithTag("editor_pane").getUnclippedBoundsInRoot()
        val gutterBounds = composeRule.onNodeWithTag("editor_line_gutter").getUnclippedBoundsInRoot()
        val fieldBounds = composeRule.onNodeWithTag("editor_text_field").getUnclippedBoundsInRoot()

        val paneHeight = paneBounds.bottom - paneBounds.top
        val fieldHeight = fieldBounds.bottom - fieldBounds.top
        val gutterHeight = gutterBounds.bottom - gutterBounds.top
        val paneWidth = paneBounds.right - paneBounds.left
        val gutterWidth = gutterBounds.right - gutterBounds.left
        val fieldWidth = fieldBounds.right - fieldBounds.left

        assertTrue(
            "Expected paneHeight >= 450dp but was $paneHeight",
            paneHeight >= 450.dp,
        )
        assertTrue(
            "Expected fieldHeight ($fieldHeight) to fill viewport gutterHeight ($gutterHeight)",
            fieldHeight >= gutterHeight - 4.dp,
        )
        assertTrue(
            "Expected fieldWidth ($fieldWidth) to fill remaining width (${paneWidth - gutterWidth})",
            fieldWidth >= paneWidth - gutterWidth - 8.dp,
        )
    }

    @Test
    fun tabScopedJumpAndConsumeCallbackPreventReentryReplayAndCrossTabLeak() {
        val manager = EditorStateManager()
        val tabAContent = (1..10).joinToString("\n") { "alphaLine$it" }
        val tabBContent = (1..10).joinToString("\n") { "betaLine$it" }
        manager.openFile(relativePath = "TabA.kt", rawBytes = tabAContent.encodeToByteArray())
        manager.openFile(relativePath = "TabB.kt", rawBytes = tabBContent.encodeToByteArray())
        manager.selectTab("TabB.kt")

        var showEditor by mutableStateOf(true)
        var jumpOffset by mutableStateOf<Int?>(tabAContent.indexOf("alphaLine7"))
        var jumpTick by mutableIntStateOf(1)
        var jumpTabPath by mutableStateOf<String?>("TabA.kt")
        val consumedTicks = mutableListOf<Int>()

        composeRule.setContent {
            CinchRtTheme {
                val state by manager.state.collectAsState()
                if (showEditor) {
                    CodeEditorPane(
                        editorState = state,
                        onSelectTab = { manager.selectTab(it) },
                        onRequestCloseTab = { manager.requestCloseTab(it) },
                        onContentChange = { manager.updateActiveContent(it) },
                        onCursorLineChange = { manager.updateCursorLine(it) },
                        onSave = {},
                        onUndo = { manager.undo() },
                        onRedo = { manager.redo() },
                        onToggleFind = { manager.toggleFind() },
                        onFindQueryChange = { manager.updateFindQuery(it) },
                        onFindMatchCaseChange = { manager.updateFindQuery(state.findState.query, it) },
                        onReplacementChange = { manager.updateReplacement(it) },
                        onFindNext = { manager.findNext() },
                        onFindPrevious = { manager.findPrevious() },
                        onReplaceCurrent = { manager.replaceCurrent() },
                        onReplaceAll = { manager.replaceAll() },
                        onGoToLine = { line ->
                            jumpOffset = manager.goToLine(line)
                            jumpTabPath = state.activeTabPath
                            jumpTick++
                        },
                        onReload = {},
                        onAskChat = {},
                        onNewFileClick = {},
                        onConfirmDiscardClose = { manager.confirmDiscardCloseTab() },
                        onCancelDiscardClose = { manager.cancelCloseTab() },
                        cursorJumpOffset = jumpOffset,
                        cursorJumpTick = jumpTick,
                        cursorJumpTabPath = jumpTabPath,
                        onConsumeCursorJump = { tick ->
                            consumedTicks += tick
                            jumpOffset = null
                            jumpTabPath = null
                        },
                    )
                }
            }
        }

        // Jump targeting TabA must not affect TabB or be consumed while TabB is active
        assertEquals(TextRange(0), composeRule.onNodeWithTag("editor_text_field")
            .fetchSemanticsNode()
            .config[SemanticsProperties.TextSelectionRange])
        assertTrue(consumedTicks.isEmpty())

        // Switching to TabA applies the pending jump for TabA, updates cursorLine, and consumes it once
        composeRule.onNodeWithTag("editor_tab_TabA.kt").performClick()
        composeRule.waitForIdle()

        val expectedLine7Offset = tabAContent.indexOf("alphaLine7")
        assertEquals(listOf(1), consumedTicks)
        assertEquals(7, manager.state.value.activeTab?.cursorLine)
        assertEquals(TextRange(expectedLine7Offset), composeRule.onNodeWithTag("editor_text_field")
            .fetchSemanticsNode()
            .config[SemanticsProperties.TextSelectionRange])

        // Navigate away from Editor (dispose CodeEditorPane) after moving cursor to line 3, then re-enter
        manager.updateCursorLine(3)
        showEditor = false
        composeRule.waitForIdle()
        showEditor = true
        composeRule.waitForIdle()

        val expectedLine3Offset = tabAContent.indexOf("alphaLine3")
        assertEquals(listOf(1), consumedTicks)
        assertEquals(3, manager.state.value.activeTab?.cursorLine)
        assertEquals(TextRange(expectedLine3Offset), composeRule.onNodeWithTag("editor_text_field")
            .fetchSemanticsNode()
            .config[SemanticsProperties.TextSelectionRange])
    }
}

@Composable
private fun EditorHarness(
    manager: EditorStateManager,
    isCompactEmbedded: Boolean,
    onSave: () -> Unit = {},
    onReload: () -> Unit = {},
    onAskChat: () -> Unit = {},
    onNewFileClick: () -> Unit = {},
) {
    val state by manager.state.collectAsState()
    var jumpOffset by remember { mutableStateOf<Int?>(null) }
    var jumpTick by remember { mutableIntStateOf(0) }

    CodeEditorPane(
        editorState = state,
        onSelectTab = { manager.selectTab(it) },
        onRequestCloseTab = { manager.requestCloseTab(it) },
        onContentChange = { manager.updateActiveContent(it) },
        onCursorLineChange = { manager.updateCursorLine(it) },
        onSave = onSave,
        onUndo = { manager.undo() },
        onRedo = { manager.redo() },
        onToggleFind = { manager.toggleFind() },
        onFindQueryChange = { manager.updateFindQuery(it) },
        onFindMatchCaseChange = { manager.updateFindQuery(state.findState.query, it) },
        onReplacementChange = { manager.updateReplacement(it) },
        onFindNext = { manager.findNext() },
        onFindPrevious = { manager.findPrevious() },
        onReplaceCurrent = { manager.replaceCurrent() },
        onReplaceAll = { manager.replaceAll() },
        onGoToLine = { line ->
            jumpOffset = manager.goToLine(line)
            jumpTick++
        },
        onReload = onReload,
        onAskChat = onAskChat,
        onNewFileClick = onNewFileClick,
        onConfirmDiscardClose = { manager.confirmDiscardCloseTab() },
        onCancelDiscardClose = { manager.cancelCloseTab() },
        isCompactEmbedded = isCompactEmbedded,
        cursorJumpOffset = jumpOffset,
        cursorJumpTick = jumpTick,
    )
}
