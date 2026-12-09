package com.cinchrt.app.workspace

import com.cinchrt.shared.execution.CommandExecutionResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CommandHistoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
    }

    @Test
    fun `persists history per workspace, caps entries, and redacts credentials`() = runTest {
        val store1 = CommandHistoryStore(
            filesDir = filesDir,
            maxEntriesPerWorkspace = 2,
        )

        store1.append(entry("e1", "ws-1", "cmd 1", "stdout ghp_secretToken123456"))
        store1.append(entry("e2", "ws-1", "Authorization: Bearer rawSecret999", "ok"))
        store1.append(entry("e3", "ws-1", "cmd 3", "https://user:pass@github.com/org/repo"))
        store1.append(entry("e4", "ws-2", "cmd other", "ok"))

        assertTrue(File(filesDir, CommandHistoryStore.FILE_NAME).exists())

        val ws1History = store1.historyForWorkspace("ws-1")
        assertEquals(listOf("e3", "e2"), ws1History.map { it.id })
        assertEquals(listOf("e4"), store1.historyForWorkspace("ws-2").map { it.id })

        val persistedText = File(filesDir, CommandHistoryStore.FILE_NAME).readText()
        assertFalse(persistedText.contains("rawSecret999"))
        assertFalse(persistedText.contains("user:pass"))
        assertTrue(persistedText.contains("[REDACTED]"))

        val store2 = CommandHistoryStore(filesDir = filesDir, maxEntriesPerWorkspace = 2)
        assertEquals(listOf("e4", "e3", "e2"), store2.history.value.map { it.id })

        store2.clearForWorkspace("ws-1")
        assertTrue(store2.historyForWorkspace("ws-1").isEmpty())
        assertEquals(listOf("e4"), store2.historyForWorkspace("ws-2").map { it.id })

        val store3 = CommandHistoryStore(filesDir = filesDir, maxEntriesPerWorkspace = 2)
        assertEquals(listOf("e4"), store3.history.value.map { it.id })
    }

    @Test
    fun `re-appending entry moves it to front, redacts retained tokens, and supports clear`() = runTest {
        val store = CommandHistoryStore(filesDir = filesDir)

        store.append(entry("e1", "ws-1", "cmd 1", "token ghp_secretToken123456"))
        store.append(entry("e2", "ws-2", "cmd 2", "ok"))
        store.append(entry("e1", "ws-1", "cmd 1 rerun", "hf_anotherSecretToken99"))

        assertEquals(listOf("e1", "e2"), store.history.value.map { it.id })
        assertEquals("cmd 1 rerun", store.historyForWorkspace("ws-1").single().commandSummary)

        val persistedText = File(filesDir, CommandHistoryStore.FILE_NAME).readText()
        assertFalse(persistedText.contains("ghp_secretToken123456"))
        assertFalse(persistedText.contains("hf_anotherSecretToken99"))
        assertTrue(persistedText.contains("[REDACTED]"))

        val reloadedStore = CommandHistoryStore(filesDir = filesDir)
        reloadedStore.clear()
        store.reload()
        assertTrue(store.history.value.isEmpty())
    }

    private fun entry(
        id: String,
        workspaceId: String,
        summary: String,
        stdout: String,
    ) = CommandHistoryEntry(
        id = id,
        workspaceId = workspaceId,
        commandSummary = summary,
        workingDir = "/data/data/com.termux/files/home/cinchrt-workspaces/$workspaceId",
        result = CommandExecutionResult(
            exitCode = 0,
            stdout = stdout,
            stderr = "",
            durationMs = 42L,
        ),
        executedAtUtc = "2026-11-26T12:00:00Z",
    )
}
