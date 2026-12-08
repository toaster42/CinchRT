package com.cinchrt.desktop.workspace

import com.cinchrt.shared.workspace.JvmLocalWorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopWorkspaceFileSystemResolverTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `resolves local directory to JvmLocalWorkspaceFileSystem and supports read write list`() =
        runBlocking {
            val wsDir = tempFolder.newFolder("my-project")
            val bridge = DesktopWorkspaceFolderBridge(clockMillis = { 1_700_000_000_000L })
            val record = bridge.createFolderRecord(wsDir.absolutePath)

            assertEquals(WorkspaceBacking.TERMUX_POSIX, record.backing)
            assertEquals("my-project", record.displayName)
            assertFalse(record.termuxPath!!.contains('\\'))

            val resolver = DesktopWorkspaceFileSystemResolver()
            val fs = resolver.resolve(record).getOrThrow()
            assertTrue(fs is JvmLocalWorkspaceFileSystem)

            fs.writeFileBytes("src/Main.kt", "fun main() = Unit".toByteArray()).getOrThrow()
            val content = fs.readFileBytes("src/Main.kt").getOrThrow().decodeToString()
            assertEquals("fun main() = Unit", content)

            val entries = fs.listFiles(".", maxDepth = 4, includeHidden = false).getOrThrow()
            assertTrue(entries.any { it.relativePath == "src/Main.kt" && !it.isDirectory })
        }

    @Test
    fun `fails cleanly on SAF_TREE missing directory file-instead-of-dir and blank path`() {
        val resolver = DesktopWorkspaceFileSystemResolver()

        val safRecord = WorkspaceRecord(
            id = "saf-1",
            displayName = "Android SAF",
            backing = WorkspaceBacking.SAF_TREE,
            safTreeUri = "content://com.android.externalstorage/tree/primary",
            createdAtUtc = "2026-12-08T00:00:00Z",
            lastOpenedAtUtc = "2026-12-08T00:00:00Z",
        )
        assertTrue(resolver.resolve(safRecord).isFailure)

        val missingDirRecord = WorkspaceRecord(
            id = "missing-1",
            displayName = "Missing",
            backing = WorkspaceBacking.TERMUX_POSIX,
            termuxPath = File(tempFolder.root, "does-not-exist").absolutePath,
            createdAtUtc = "2026-12-08T00:00:00Z",
            lastOpenedAtUtc = "2026-12-08T00:00:00Z",
        )
        assertTrue(resolver.resolve(missingDirRecord).isFailure)

        val regularFile = tempFolder.newFile("not-a-dir.txt")
        val fileRecord = missingDirRecord.copy(termuxPath = regularFile.absolutePath)
        assertTrue(resolver.resolve(fileRecord).isFailure)

        val blankPathRecord = missingDirRecord.copy(termuxPath = "   ")
        assertTrue(resolver.resolve(blankPathRecord).isFailure)
    }

    @Test
    fun `DesktopDocumentOutputWriter writes bytes atomically and rejects directories`() = runBlocking {
        val writer = DesktopDocumentOutputWriter()
        val destFile = File(tempFolder.root, "exports/nested/report.json")

        val writeResult = writer.writeBytes(destFile.absolutePath, """{"ok":true}""".toByteArray())
        assertTrue(writeResult.isSuccess)
        assertEquals("""{"ok":true}""", destFile.readText())

        val dirDest = tempFolder.newFolder("existing-dir")
        val dirWriteResult = writer.writeBytes(dirDest.absolutePath, "abc".toByteArray())
        assertTrue(dirWriteResult.isFailure)
    }
}
