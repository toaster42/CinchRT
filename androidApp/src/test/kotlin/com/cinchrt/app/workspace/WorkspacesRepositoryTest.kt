package com.cinchrt.app.workspace

import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspacesRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
    }

    @Test
    fun `persists TERMUX_POSIX and SAF_TREE workspaces atomically and reloads across fresh instances`() = runTest {
        val repo1 = WorkspacesRepository(filesDir)
        assertTrue(repo1.workspaces.value.isEmpty())
        assertNull(repo1.activeWorkspaceId.value)
        assertNull(repo1.activeWorkspace.value)

        val termuxWs = WorkspaceRecord(
            id = "ws-termux",
            displayName = "CinchRT Termux",
            backing = WorkspaceBacking.TERMUX_POSIX,
            termuxPath = "/data/data/com.termux/files/home/cinchrt-workspaces/cinchrt",
            remoteUrl = "https://github.com/example/cinchrt.git",
            createdAtUtc = "2026-11-26T10:00:00Z",
            lastOpenedAtUtc = "2026-11-26T10:00:00Z",
        )
        val safWs = WorkspaceRecord(
            id = "ws-saf",
            displayName = "Local Docs",
            backing = WorkspaceBacking.SAF_TREE,
            safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ACode",
            createdAtUtc = "2026-11-26T11:00:00Z",
            lastOpenedAtUtc = "2026-11-26T11:00:00Z",
        )

        repo1.upsert(termuxWs, setActive = true)
        repo1.upsert(safWs, setActive = false)

        val persistedFile = File(filesDir, WorkspacesRepository.FILE_NAME)
        assertTrue(persistedFile.exists())
        val leftoverTemps = filesDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue(leftoverTemps.isEmpty())

        assertEquals("ws-termux", repo1.activeWorkspaceId.value)
        assertEquals(termuxWs, repo1.activeWorkspace.value)

        val repo2 = WorkspacesRepository(filesDir)
        assertEquals(2, repo2.workspaces.value.size)
        assertEquals("ws-termux", repo2.activeWorkspaceId.value)
        assertEquals(termuxWs, repo2.activeWorkspace.value)
        assertEquals(safWs, repo2.getById("ws-saf"))

        repo2.setActive("ws-saf")
        assertEquals("ws-saf", repo2.activeWorkspaceId.value)
        assertEquals(safWs, repo2.activeWorkspace.value)

        val repo3 = WorkspacesRepository(filesDir)
        assertEquals("ws-saf", repo3.activeWorkspaceId.value)
        assertEquals(safWs, repo3.activeWorkspace.value)
    }

    @Test
    fun `remove updates active workspace cleanly and clear empties state`() = runTest {
        val repo = WorkspacesRepository(filesDir)
        val ws1 = sampleWorkspace("ws-1", "Workspace One")
        val ws2 = sampleWorkspace("ws-2", "Workspace Two")
        val ws3 = sampleWorkspace("ws-3", "Workspace Three")

        repo.upsert(ws1, setActive = true)
        repo.upsert(ws2, setActive = true)
        repo.upsert(ws3, setActive = false)
        assertEquals("ws-2", repo.activeWorkspaceId.value)

        // Removing non-active keeps active intact.
        val removedNonActive = repo.remove("ws-1")
        assertEquals(ws1, removedNonActive)
        assertEquals("ws-2", repo.activeWorkspaceId.value)
        assertEquals(ws2, repo.activeWorkspace.value)

        // Removing active falls back to remaining workspace.
        val removedActive = repo.remove("ws-2")
        assertEquals(ws2, removedActive)
        assertEquals("ws-3", repo.activeWorkspaceId.value)
        assertEquals(ws3, repo.activeWorkspace.value)

        // Removing last workspace sets active to null.
        assertNotNull(repo.remove("ws-3"))
        assertTrue(repo.workspaces.value.isEmpty())
        assertNull(repo.activeWorkspaceId.value)
        assertNull(repo.activeWorkspace.value)

        // Unknown workspace removal returns null and setActive rejects unknown id.
        assertNull(repo.remove("missing"))
        val unknownSetActive = runCatching { repo.setActive("missing") }.exceptionOrNull()
        assertTrue(unknownSetActive is IllegalArgumentException)

        repo.upsert(ws1, setActive = true)
        assertFalse(repo.workspaces.value.isEmpty())
        repo.clear()
        assertTrue(repo.workspaces.value.isEmpty())
        assertNull(repo.activeWorkspaceId.value)
        assertNull(repo.activeWorkspace.value)

        repo.reload()
        assertTrue(repo.workspaces.value.isEmpty())
        assertNull(repo.activeWorkspace.value)
    }

    @Test
    fun `normalizes duplicate workspace ids and stale activeWorkspaceId on load`() {
        val persistedFile = File(filesDir, WorkspacesRepository.FILE_NAME)
        persistedFile.writeText(
            """
            {
              "activeWorkspaceId": "missing-id",
              "workspaces": [
                {
                  "id": "ws-1",
                  "displayName": "First",
                  "backing": "TERMUX_POSIX",
                  "termuxPath": "/data/data/com.termux/files/home/cinchrt-workspaces/ws-1",
                  "createdAtUtc": "2026-11-26T12:00:00Z",
                  "lastOpenedAtUtc": "2026-11-26T12:00:00Z"
                },
                {
                  "id": "ws-1",
                  "displayName": "Duplicate",
                  "backing": "TERMUX_POSIX",
                  "termuxPath": "/data/data/com.termux/files/home/cinchrt-workspaces/ws-1-dup",
                  "createdAtUtc": "2026-11-26T12:05:00Z",
                  "lastOpenedAtUtc": "2026-11-26T12:05:00Z"
                }
              ]
            }
            """.trimIndent(),
        )

        val repo = WorkspacesRepository(filesDir)
        assertEquals(1, repo.workspaces.value.size)
        assertEquals("First", repo.workspaces.value.single().displayName)
        assertEquals("ws-1", repo.activeWorkspaceId.value)
        assertEquals("ws-1", repo.activeWorkspace.value?.id)
    }

    private fun sampleWorkspace(id: String, name: String) = WorkspaceRecord(
        id = id,
        displayName = name,
        backing = WorkspaceBacking.TERMUX_POSIX,
        termuxPath = "/data/data/com.termux/files/home/cinchrt-workspaces/$id",
        createdAtUtc = "2026-11-26T12:00:00Z",
        lastOpenedAtUtc = "2026-11-26T12:00:00Z",
    )
}
