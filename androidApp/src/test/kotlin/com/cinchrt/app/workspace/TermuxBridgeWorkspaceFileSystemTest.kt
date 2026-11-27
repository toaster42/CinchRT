package com.cinchrt.app.workspace

import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.io.encoding.Base64

class TermuxBridgeWorkspaceFileSystemTest {

    private lateinit var executor: RecordingFakeCommandExecutor
    private lateinit var fs: TermuxBridgeWorkspaceFileSystem

    @Before
    fun setUp() {
        executor = RecordingFakeCommandExecutor()
        fs = TermuxBridgeWorkspaceFileSystem(
            workspaceDir = WORKSPACE_DIR,
            executor = executor,
            maxBridgeReadBytes = 1024,
            maxBridgeWriteBytes = 512,
        )
    }

    @Test
    fun `rejects path confinement violations before invoking CommandExecutor`() = runTest {
        assertTrue(fs.listFiles("../outside").isFailure)
        assertTrue(fs.listFiles("/etc").isFailure)
        assertTrue(fs.readFileBytes("../secret.txt").isFailure)
        assertTrue(fs.readFileBytes("src\\..\\secret.txt").isFailure)
        assertTrue(fs.readFileBytes("/etc/passwd").isFailure)
        assertTrue(fs.readFileBytes("bad\u0000name.txt").isFailure)
        assertTrue(fs.writeFileBytes("../evil.txt", "x".encodeToByteArray()).isFailure)
        assertTrue(fs.writeFileBytes("/etc/evil.txt", "x".encodeToByteArray()).isFailure)
        assertFalse(fs.exists("../outside"))
        assertFalse(fs.exists("/etc"))

        assertTrue(executor.requests.isEmpty())
    }

    @Test
    fun `passes paths and payloads strictly as positional arguments with zero shell interpolation`() = runTest {
        val trickyRelativePath = "dir/file; rm -rf /; $(whoami) 'quoted' \"double\".txt"
        val payload = "line1\nline2\u0000binary".encodeToByteArray()

        executor.nextResult = CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        fs.writeFileBytes(trickyRelativePath, payload).getOrThrow()

        val writeRequest = executor.requests.last()
        assertEquals(TermuxBridgeWorkspaceFileSystem.DEFAULT_SH_EXECUTABLE, writeRequest.executablePath)
        assertEquals(WORKSPACE_DIR, writeRequest.workingDir)
        assertEquals("-c", writeRequest.arguments[0])
        assertEquals(TermuxBridgeWorkspaceFileSystem.WRITE_FILE_SCRIPT, writeRequest.arguments[1])
        assertEquals("_", writeRequest.arguments[2])
        assertEquals(trickyRelativePath, writeRequest.arguments[3])
        assertEquals(Base64.Default.encode(payload), writeRequest.arguments[4])
        assertFalse(writeRequest.arguments[1].contains("rm -rf"))
        assertFalse(writeRequest.arguments[1].contains("whoami"))

        executor.nextResult = CommandExecutionResult(
            exitCode = 0,
            stdout = Base64.Default.encode(payload),
            stderr = "",
        )
        val readBytes = fs.readFileBytes(trickyRelativePath).getOrThrow()
        assertArrayEquals(payload, readBytes)

        val readRequest = executor.requests.last()
        assertEquals("-c", readRequest.arguments[0])
        assertEquals(TermuxBridgeWorkspaceFileSystem.READ_FILE_SCRIPT, readRequest.arguments[1])
        assertEquals("_", readRequest.arguments[2])
        assertEquals(trickyRelativePath, readRequest.arguments[3])
        assertFalse(readRequest.arguments[1].contains("rm -rf"))
    }

    @Test
    fun `listFiles skips ignored directories and hidden entries and respects maxDepth`() = runTest {
        executor.nextResult = CommandExecutionResult(
            exitCode = 0,
            stdout = listOf(
                "f\t12\t./README.md",
                "d\t0\t./src",
                "f\t24\t./src/Main.kt",
                "f\t5\t./.hidden",
                "d\t0\t./.git",
                "f\t40\t./.git/HEAD",
                "d\t0\t./build",
                "f\t10\t./build/app.apk",
                "f\t10\t./.gradle/lock",
                "f\t10\t./node_modules/pkg/index.js",
            ).joinToString("\n"),
            stderr = "",
        )

        val defaultList = fs.listFiles().getOrThrow().map { it.relativePath }
        assertEquals(listOf("README.md", "src", "src/Main.kt"), defaultList)

        val withHidden = fs.listFiles(includeHidden = true).getOrThrow().map { it.relativePath }
        assertEquals(listOf(".hidden", "README.md", "src", "src/Main.kt"), withHidden)

        executor.nextResult = CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        assertTrue(fs.listFiles(maxDepth = 0).getOrThrow().isEmpty())
    }

    @Test
    fun `enforces maxBytes on reads writes and binder truncation`() = runTest {
        // Write exceeding maxBridgeWriteBytes fails before calling executor.
        val oversizedWrite = ByteArray(513) { 0x41 }
        assertTrue(fs.writeFileBytes("big.bin", oversizedWrite).isFailure)
        assertTrue(executor.requests.isEmpty())

        // Read where stdoutTruncated is true fails cleanly.
        executor.nextResult = CommandExecutionResult(
            exitCode = 0,
            stdout = Base64.Default.encode("truncated".encodeToByteArray()),
            stderr = "",
            stdoutTruncated = true,
        )
        assertTrue(fs.readFileBytes("truncated.txt").isFailure)

        // Read exceeding explicit maxBytes fails cleanly.
        executor.nextResult = CommandExecutionResult(
            exitCode = 0,
            stdout = Base64.Default.encode("1234567890".encodeToByteArray()),
            stderr = "",
        )
        assertTrue(fs.readFileBytes("too-big.txt", maxBytes = 4).isFailure)

        // exists returns true for exitCode 0 and false for exitCode 1.
        executor.nextResult = CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        assertTrue(fs.exists("README.md"))
        executor.nextResult = CommandExecutionResult(exitCode = 1, stdout = "", stderr = "")
        assertFalse(fs.exists("missing.md"))
    }

    @Test
    fun `listFiles ignores symlink and special file entries`() = runTest {
        executor.nextResult = CommandExecutionResult(
            exitCode = 0,
            stdout = listOf(
                "f\t12\t./README.md",
                "d\t0\t./src",
                "l\t11\t./escape-link.txt",
                "l\t0\t./escape-dir",
                "p\t0\t./fifo-pipe",
                "s\t0\t./unix.sock",
            ).joinToString("\n"),
            stderr = "",
        )

        val entries = fs.listFiles(includeHidden = true).getOrThrow().map { it.relativePath }
        assertEquals(listOf("README.md", "src"), entries)
    }

    @Test
    fun `shell scripts enforce canonical root confinement and symlink rejection`() {
        listOf(
            TermuxBridgeWorkspaceFileSystem.READ_FILE_SCRIPT,
            TermuxBridgeWorkspaceFileSystem.WRITE_FILE_SCRIPT,
            TermuxBridgeWorkspaceFileSystem.LIST_FILES_SCRIPT,
            TermuxBridgeWorkspaceFileSystem.EXISTS_SCRIPT,
        ).forEach { script ->
            assertTrue("Script missing cd -P / pwd -P canonical root check", script.contains("cd -P -- . && pwd -P"))
            assertTrue("Script missing symlink check [ -L \"\$target\" ]", script.contains("[ -L \"\$target\" ]"))
            assertTrue("Script missing ancestor confinement check", script.contains("_cr_verify_parent_ancestors"))
        }

        // WRITE_FILE_SCRIPT must walk ancestors before mkdir -p and re-verify canonical parent after mkdir -p.
        val writeScript = TermuxBridgeWorkspaceFileSystem.WRITE_FILE_SCRIPT
        assertTrue(writeScript.indexOf("_cr_verify_parent_ancestors") < writeScript.indexOf("mkdir -p --"))
        assertTrue(writeScript.indexOf("mkdir -p --") < writeScript.indexOf("parent_real="))

        // LIST_FILES_SCRIPT must prune symlinks and only emit regular files and directories.
        val listScript = TermuxBridgeWorkspaceFileSystem.LIST_FILES_SCRIPT
        assertTrue(listScript.contains("-type l"))
        assertTrue(listScript.contains("\\( -type d -o -type f \\)"))
    }

    @Test
    fun `maps symlink and root confinement failures cleanly`() = runTest {
        executor.nextResult = CommandExecutionResult(
            exitCode = 5,
            stdout = "",
            stderr = "Path escapes workspace root",
        )
        val listErr = fs.listFiles("escape-dir/sub").exceptionOrNull()
        assertTrue(listErr is IllegalArgumentException)
        assertTrue(listErr?.message?.contains("Path escapes workspace root") == true)

        executor.nextResult = CommandExecutionResult(
            exitCode = 5,
            stdout = "",
            stderr = "Refusing to read symbolic link",
        )
        val readErr = fs.readFileBytes("escape-link.txt").exceptionOrNull()
        assertTrue(readErr is IllegalArgumentException)
        assertTrue(readErr?.message?.contains("Refusing to read symbolic link") == true)

        executor.nextResult = CommandExecutionResult(
            exitCode = 5,
            stdout = "",
            stderr = "Refusing to write through symbolic link",
        )
        val writeErr = fs.writeFileBytes("escape-link.txt", "x".encodeToByteArray()).exceptionOrNull()
        assertTrue(writeErr is IllegalArgumentException)
        assertTrue(writeErr?.message?.contains("Refusing to write through symbolic link") == true)

        assertFalse(fs.exists("escape-link.txt"))
    }

    private class RecordingFakeCommandExecutor : CommandExecutor {
        val requests = mutableListOf<CommandRequest>()
        var nextResult: CommandExecutionResult = CommandExecutionResult(
            exitCode = 0,
            stdout = "",
            stderr = "",
        )

        override suspend fun checkEnvironment(): TermuxEnvironmentStatus =
            TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.READY,
                termuxInstalled = true,
                runCommandPermissionGranted = true,
                externalAppsConfirmed = true,
                diagnosticMessage = "ready",
            )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult {
            requests.add(request)
            return nextResult
        }
    }

    private companion object {
        const val WORKSPACE_DIR = "/data/data/com.termux/files/home/cinchrt-workspaces/demo"
    }
}
