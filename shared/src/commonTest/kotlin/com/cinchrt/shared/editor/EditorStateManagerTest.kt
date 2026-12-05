package com.cinchrt.shared.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EditorStateManagerTest {

    @Test
    fun openFileMultiTabSelectAndActivateExistingWithoutOverwritingDirtyEdits() {
        val manager = EditorStateManager()

        val first = manager.openFile(
            relativePath = "./src\\Main.kt",
            rawBytes = "fun main() {\n    println(\"hi\")\n}".encodeToByteArray(),
            targetLine = 2
        )
        assertTrue(first.isSuccess)
        val stateAfterFirst = first.getOrThrow()
        assertEquals("src/Main.kt", stateAfterFirst.activeTabPath)
        assertEquals("Main.kt", stateAfterFirst.activeTab?.displayName)
        assertEquals(CodeLanguage.KOTLIN, stateAfterFirst.activeTab?.language)
        assertEquals(2, stateAfterFirst.activeTab?.cursorLine)
        assertEquals(3, stateAfterFirst.activeTab?.lineCount)
        assertFalse(stateAfterFirst.activeTab!!.isDirty)

        val second = manager.openFile(
            relativePath = "README.md",
            rawBytes = "# CinchRT\nLine 2".encodeToByteArray()
        )
        assertTrue(second.isSuccess)
        assertEquals(2, manager.state.value.tabs.size)
        assertEquals("README.md", manager.state.value.activeTabPath)
        assertEquals(CodeLanguage.MARKDOWN, manager.state.value.activeTab?.language)

        // Make Main.kt dirty while active, then open README.md and re-open Main.kt with targetLine
        manager.selectTab("src\\Main.kt")
        assertEquals("src/Main.kt", manager.state.value.activeTabPath)
        manager.updateActiveContent("fun main() {\n    println(\"edited\")\n}")
        assertTrue(manager.state.value.activeTab!!.isDirty)

        manager.selectTab("README.md")
        assertEquals("README.md", manager.state.value.activeTabPath)

        val reactivated = manager.openFile(
            relativePath = "src/Main.kt",
            rawBytes = "stale disk content".encodeToByteArray(),
            targetLine = 99
        )
        assertTrue(reactivated.isSuccess)
        val activeTab = reactivated.getOrThrow().activeTab!!
        assertEquals("src/Main.kt", activeTab.relativePath)
        assertEquals("fun main() {\n    println(\"edited\")\n}", activeTab.content)
        assertTrue(activeTab.isDirty)
        assertEquals(3, activeTab.cursorLine) // clamped to lineCount
        assertEquals(2, reactivated.getOrThrow().tabs.size)
    }

    @Test
    fun dirtyCloseRequiresConfirmationAndCleanCloseSelectsAdjacentTab() {
        val manager = EditorStateManager()
        manager.openFile("a.kt", "val a = 1".encodeToByteArray())
        manager.openFile("b.kt", "val b = 2".encodeToByteArray())
        manager.openFile("c.kt", "val c = 3".encodeToByteArray())

        // Edit b.kt so it is dirty
        manager.selectTab("b.kt")
        manager.updateActiveContent("val b = 20")
        assertTrue(manager.state.value.activeTab!!.isDirty)

        // Closing clean c.kt closes immediately
        manager.requestCloseTab("c.kt")
        assertEquals(listOf("a.kt", "b.kt"), manager.state.value.tabs.map { it.relativePath })
        assertNull(manager.state.value.pendingCloseTabPath)

        // Closing dirty b.kt sets pendingCloseTabPath without removing tab
        manager.requestCloseTab("b.kt")
        assertEquals("b.kt", manager.state.value.pendingCloseTabPath)
        assertEquals(2, manager.state.value.tabs.size)

        // Cancel preserves tab and edits
        manager.cancelCloseTab()
        assertNull(manager.state.value.pendingCloseTabPath)
        assertEquals("val b = 20", manager.state.value.tabs.first { it.relativePath == "b.kt" }.content)

        // Confirm discard closes dirty tab and shifts active tab to remaining neighbor
        manager.requestCloseTab("b.kt")
        manager.confirmDiscardCloseTab()
        assertNull(manager.state.value.pendingCloseTabPath)
        assertEquals(listOf("a.kt"), manager.state.value.tabs.map { it.relativePath })
        assertEquals("a.kt", manager.state.value.activeTabPath)

        // Closing last clean tab sets activeTabPath to null
        manager.requestCloseTab("a.kt")
        assertTrue(manager.state.value.tabs.isEmpty())
        assertNull(manager.state.value.activeTabPath)
    }

    @Test
    fun savingHandlesConcurrentEditsAndReloadResetsHistoryAndClearAllResetsState() {
        val manager = EditorStateManager()
        manager.openFile("src/App.kt", "v0".encodeToByteArray())
        manager.updateActiveContent("v1")
        manager.markSaving("src/App.kt", isSaving = true)
        assertTrue(manager.state.value.activeTab!!.isSaving)

        // User edits concurrently to v2 while v1 is being written to disk
        manager.updateActiveContent("v2")
        manager.markSaved("src/App.kt", savedContent = "v1", savedAtEpochMs = 123456L)

        val afterConcurrentSave = manager.state.value.activeTab!!
        assertFalse(afterConcurrentSave.isSaving)
        assertEquals("v1", afterConcurrentSave.originalContent)
        assertEquals("v2", afterConcurrentSave.content)
        assertTrue(afterConcurrentSave.isDirty)
        assertEquals(123456L, afterConcurrentSave.lastSavedEpochMs)

        // Save latest content cleanly
        manager.markSaved("src/App.kt", savedContent = "v2", savedAtEpochMs = 200000L)
        assertFalse(manager.state.value.activeTab!!.isDirty)

        // Dirty again and request close, then reload resets dirty state, history, and pending close
        manager.updateActiveContent("v3")
        manager.requestCloseTab("src/App.kt")
        assertEquals("src/App.kt", manager.state.value.pendingCloseTabPath)

        val reloaded = manager.reloadTab("src/App.kt", "disk".encodeToByteArray())
        assertTrue(reloaded.isSuccess)
        val tabAfterReload = reloaded.getOrThrow().activeTab!!
        assertEquals("disk", tabAfterReload.originalContent)
        assertEquals("disk", tabAfterReload.content)
        assertFalse(tabAfterReload.isDirty)
        assertFalse(tabAfterReload.canUndo)
        assertFalse(tabAfterReload.canRedo)
        assertNull(reloaded.getOrThrow().pendingCloseTabPath)

        // Reloading non-open tab fails
        assertTrue(manager.reloadTab("missing.kt", "x".encodeToByteArray()).isFailure)

        // clearAll resets everything
        manager.toggleFind(true)
        manager.updateFindQuery("disk")
        manager.clearAll()
        assertEquals(EditorWorkspaceState(), manager.state.value)
    }

    @Test
    fun undoRedoEnforcesBoundedHistoryCapClearsRedoOnNewEditAndIsolatesTabs() {
        val manager = EditorStateManager()
        manager.openFile("a.kt", "s0".encodeToByteArray())
        manager.openFile("b.kt", "b0".encodeToByteArray())
        manager.selectTab("a.kt")

        // Apply 120 edits (s0 -> s1 -> ... -> s120); undo stack capped at 100 (holds s20..s119)
        for (i in 1..120) {
            manager.updateActiveContent("s$i")
        }
        assertEquals("s120", manager.state.value.activeTab?.content)
        assertTrue(manager.state.value.activeTab!!.canUndo)
        assertFalse(manager.state.value.activeTab!!.canRedo)

        // Tab B still has empty undo/redo stacks
        manager.selectTab("b.kt")
        assertFalse(manager.state.value.activeTab!!.canUndo)
        assertFalse(manager.state.value.activeTab!!.canRedo)

        manager.selectTab("a.kt")
        var undoSteps = 0
        while (manager.state.value.activeTab!!.canUndo) {
            manager.undo()
            undoSteps++
        }
        assertEquals(EditorStateManager.MAX_HISTORY, undoSteps)
        assertEquals("s20", manager.state.value.activeTab?.content)
        assertFalse(manager.state.value.activeTab!!.canUndo)
        assertTrue(manager.state.value.activeTab!!.canRedo)

        // Redo 3 steps back to s23, then edit to s23_branch -> redo stack cleared
        manager.redo()
        manager.redo()
        manager.redo()
        assertEquals("s23", manager.state.value.activeTab?.content)
        assertTrue(manager.state.value.activeTab!!.canRedo)

        manager.updateActiveContent("s23_branch")
        assertFalse(manager.state.value.activeTab!!.canRedo)
        assertTrue(manager.state.value.activeTab!!.canUndo)
    }

    @Test
    fun findAndReplaceSupportsCaseToggleNavigationWrapReplaceCurrentAndSingleUndoReplaceAll() {
        val manager = EditorStateManager()
        manager.openFile(
            "Sample.kt",
            "Foo one\nfoo two\nFOO three".encodeToByteArray()
        )

        manager.toggleFind(true)
        assertTrue(manager.state.value.findState.isVisible)

        // Case-insensitive search finds all 3 matches
        manager.updateFindQuery("foo", matchCase = false)
        assertEquals(3, manager.state.value.findState.matchRanges.size)
        assertEquals(0, manager.state.value.findState.activeMatchIndex)

        // Navigate next and previous with wrap-around
        manager.findNext()
        assertEquals(1, manager.state.value.findState.activeMatchIndex)
        assertEquals(2, manager.state.value.activeTab?.cursorLine)

        manager.findNext()
        assertEquals(2, manager.state.value.findState.activeMatchIndex)
        assertEquals(3, manager.state.value.activeTab?.cursorLine)

        manager.findNext()
        assertEquals(0, manager.state.value.findState.activeMatchIndex)
        assertEquals(1, manager.state.value.activeTab?.cursorLine)

        manager.findPrevious()
        assertEquals(2, manager.state.value.findState.activeMatchIndex)
        assertEquals(3, manager.state.value.activeTab?.cursorLine)

        // Toggle case-sensitive search: only lowercase "foo" on line 2 matches
        manager.updateFindQuery("foo", matchCase = true)
        assertEquals(1, manager.state.value.findState.matchRanges.size)
        assertEquals(0, manager.state.value.findState.activeMatchIndex)

        // Switch back to case-insensitive and test replaceCurrent
        manager.updateFindQuery("foo", matchCase = false)
        manager.updateReplacement("foobar")
        manager.replaceCurrent()
        assertEquals("foobar one\nfoo two\nFOO three", manager.state.value.activeTab?.content)
        // Next active match skips the replaced "foobar" and lands on line 2 "foo"
        assertEquals(2, manager.state.value.activeTab?.cursorLine)

        // Undo replaceCurrent and run replaceAll as a single undo step
        manager.undo()
        assertEquals("Foo one\nfoo two\nFOO three", manager.state.value.activeTab?.content)
        assertEquals(3, manager.state.value.findState.matchRanges.size)

        manager.updateReplacement("bar")
        manager.replaceAll()
        assertEquals("bar one\nbar two\nbar three", manager.state.value.activeTab?.content)
        assertTrue(manager.state.value.findState.matchRanges.isEmpty())
        assertEquals(-1, manager.state.value.findState.activeMatchIndex)

        // Single undo reverts entire replaceAll
        manager.undo()
        assertEquals("Foo one\nfoo two\nFOO three", manager.state.value.activeTab?.content)
        assertEquals(3, manager.state.value.findState.matchRanges.size)

        // Closing find clears match ranges
        manager.toggleFind(false)
        assertFalse(manager.state.value.findState.isVisible)
        assertTrue(manager.state.value.findState.matchRanges.isEmpty())
    }

    @Test
    fun goToLineClampsAndReturnsZeroBasedLineStartOffsets() {
        val manager = EditorStateManager()
        assertEquals(0, manager.goToLine(5))

        manager.openFile("lines.txt", "abc\ndefg\nhi\n".encodeToByteArray())
        assertEquals(4, manager.state.value.activeTab?.lineCount)

        assertEquals(0, manager.goToLine(-3))
        assertEquals(1, manager.state.value.activeTab?.cursorLine)

        assertEquals(0, manager.goToLine(1))
        assertEquals(4, manager.goToLine(2))
        assertEquals(2, manager.state.value.activeTab?.cursorLine)

        assertEquals(9, manager.goToLine(3))
        assertEquals(3, manager.state.value.activeTab?.cursorLine)

        // Trailing newline creates line 4 at offset 12 (content.length)
        assertEquals(12, manager.goToLine(99))
        assertEquals(4, manager.state.value.activeTab?.cursorLine)
    }

    @Test
    fun enforcesLargeFileHighlightingGuardSizeLimitBinaryRejectionPathValidationAndAskChatPrompt() {
        val manager = EditorStateManager()

        // Exactly 128 KB -> highlighting enabled
        val atHighlightLimit = ByteArray(CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES) { 'a'.code.toByte() }
        assertFalse(
            manager.openFile("at128k.kt", atHighlightLimit).getOrThrow().activeTab!!.isSyntaxHighlightingDisabled
        )

        // 128 KB + 1 byte -> highlighting disabled
        val overHighlightLimit = ByteArray(CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES + 1) { 'a'.code.toByte() }
        assertTrue(
            manager.openFile("over128k.kt", overHighlightLimit).getOrThrow().activeTab!!.isSyntaxHighlightingDisabled
        )

        // Editing across 128 KB dynamically toggles highlighting guard
        manager.selectTab("at128k.kt")
        manager.updateActiveContent("a".repeat(CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES + 1))
        assertTrue(manager.state.value.activeTab!!.isSyntaxHighlightingDisabled)
        manager.undo()
        assertFalse(manager.state.value.activeTab!!.isSyntaxHighlightingDisabled)

        // Exactly 512 KB succeeds; 512 KB + 1 fails
        val atMaxBytes = ByteArray(EditorStateManager.MAX_EDITOR_BYTES) { 'b'.code.toByte() }
        assertTrue(manager.openFile("at512k.txt", atMaxBytes).isSuccess)
        val overMaxBytes = ByteArray(EditorStateManager.MAX_EDITOR_BYTES + 1) { 'b'.code.toByte() }
        assertTrue(manager.openFile("over512k.txt", overMaxBytes).isFailure)

        // Binary NUL byte and invalid UTF-8 rejected
        assertTrue(manager.openFile("bin.dat", byteArrayOf(0x41, 0x00, 0x42)).isFailure)
        assertTrue(manager.openFile("badutf8.txt", byteArrayOf(0xFF.toByte(), 0xFE.toByte())).isFailure)
        assertTrue(manager.openFile("../escape.kt", "x".encodeToByteArray()).isFailure)
        assertTrue(manager.openFile("/abs/path.kt", "x".encodeToByteArray()).isFailure)

        // New file path validation
        assertEquals("src/NewFile.kt", manager.validateNewFilePath("  src\\NewFile.kt ").getOrThrow())
        assertEquals(".gitignore", manager.validateNewFilePath(".gitignore").getOrThrow())
        assertTrue(manager.validateNewFilePath("").isFailure)
        assertTrue(manager.validateNewFilePath("   ").isFailure)
        assertTrue(manager.validateNewFilePath("src/").isFailure)
        assertTrue(manager.validateNewFilePath("src\\").isFailure)
        assertTrue(manager.validateNewFilePath("src/.").isFailure)
        assertTrue(manager.validateNewFilePath(".").isFailure)
        assertTrue(manager.validateNewFilePath("../escape.kt").isFailure)
        assertTrue(manager.validateNewFilePath("src/../../escape.kt").isFailure)
        assertTrue(manager.validateNewFilePath("/etc/passwd").isFailure)
        assertTrue(manager.validateNewFilePath("C:\\Windows\\system.ini").isFailure)
        assertTrue(manager.validateNewFilePath("bad\u0000name.kt").isFailure)
        assertTrue(manager.validateNewFilePath("bad\nname.kt").isFailure)

        // Ask Chat prompt format
        val tab = manager.state.value.tabs.first { it.relativePath == "at128k.kt" }.copy(cursorLine = 42)
        assertEquals(
            "Regarding `at128k.kt` (around line 42): ",
            manager.buildAskChatPrompt(tab)
        )
    }
}
