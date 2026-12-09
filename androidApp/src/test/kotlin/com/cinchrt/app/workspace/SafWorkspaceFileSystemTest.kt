package com.cinchrt.app.workspace

import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafWorkspaceFileSystemTest {

    private lateinit var rootNode: FakeSafTreeNode
    private lateinit var rootProvider: RecordingSafRootProvider
    private lateinit var fs: SafWorkspaceFileSystem

    @Before
    fun setUp() {
        rootNode = FakeSafTreeNode(name = "workspace", isDirectory = true)
        rootProvider = RecordingSafRootProvider(mapOf(TREE_URI to rootNode))
        fs = SafWorkspaceFileSystem(treeUri = TREE_URI, rootProvider = rootProvider)
    }

    @Test
    fun `rejects path confinement violations before touching any SAF node`() = runTest {
        assertTrue(fs.listFiles("../outside").isFailure)
        assertTrue(fs.listFiles("/etc").isFailure)
        assertTrue(fs.readFileBytes("../secret.txt").isFailure)
        assertTrue(fs.readFileBytes("src\\..\\secret.txt").isFailure)
        assertTrue(fs.readFileBytes("/etc/passwd").isFailure)
        assertTrue(fs.readFileBytes("bad\u0000file.txt").isFailure)
        assertTrue(fs.writeFileBytes("../evil.txt", "x".encodeToByteArray()).isFailure)
        assertTrue(fs.writeFileBytes("C:\\evil.txt", "x".encodeToByteArray()).isFailure)
        assertFalse(fs.exists("../outside"))
        assertFalse(fs.exists("/etc/passwd"))

        assertEquals(0, rootProvider.openRootCalls)
    }

    @Test
    fun `lists files skipping ignored directories respecting maxDepth hidden and entry cap`() = runTest {
        fs.writeFileBytes("README.md", "# Demo\n".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes("src/Main.kt", "fun main() {}\n".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes("src/deep/Nested.kt", "class Nested\n".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes(".hidden", "secret\n".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes(".hiddenDir/inside.txt", "x\n".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes(".git/HEAD", "ref: refs/heads/main\n".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes("build/output.jar", "bin".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes(".gradle/lock", "lock".encodeToByteArray()).getOrThrow()
        fs.writeFileBytes("node_modules/pkg/index.js", "module.exports = {}\n".encodeToByteArray()).getOrThrow()

        val defaultEntries = fs.listFiles().getOrThrow().map { it.relativePath }
        assertEquals(
            listOf("README.md", "src", "src/Main.kt", "src/deep", "src/deep/Nested.kt"),
            defaultEntries,
        )

        val withHidden = fs.listFiles(includeHidden = true).getOrThrow().map { it.relativePath }
        assertTrue(".hidden" in withHidden)
        assertTrue(".hiddenDir/inside.txt" in withHidden)
        assertFalse(
            withHidden.any {
                it.startsWith(".git") ||
                    it.startsWith("build") ||
                    it.startsWith(".gradle") ||
                    it.startsWith("node_modules")
            },
        )

        val depthZero = fs.listFiles(maxDepth = 0).getOrThrow()
        assertTrue(depthZero.isEmpty())

        val depthOne = fs.listFiles(maxDepth = 1).getOrThrow().map { it.relativePath }
        assertEquals(listOf("README.md", "src"), depthOne)

        val subDirEntries = fs.listFiles(relativePath = "src", maxDepth = 1).getOrThrow().map { it.relativePath }
        assertEquals(listOf("src/Main.kt", "src/deep"), subDirEntries)

        val cappedFs = SafWorkspaceFileSystem(
            treeUri = TREE_URI,
            rootProvider = rootProvider,
            maxListEntries = 2,
        )
        assertEquals(2, cappedFs.listFiles().getOrThrow().size)
    }

    @Test
    fun `writes creates nested parents truncates on overwrite and enforces maxBytes`() = runTest {
        val longerInitial = "hello world from SAF workspace!".encodeToByteArray()
        fs.writeFileBytes("nested/dir/file.txt", longerInitial).getOrThrow()
        assertTrue(fs.exists("nested/dir/file.txt"))
        assertArrayEquals(longerInitial, fs.readFileBytes("nested/dir/file.txt").getOrThrow())

        // Shorter overwrite must truncate previous trailing bytes.
        val shorterOverwrite = "short".encodeToByteArray()
        fs.writeFileBytes("nested/dir/file.txt", shorterOverwrite).getOrThrow()
        assertArrayEquals(shorterOverwrite, fs.readFileBytes("nested/dir/file.txt").getOrThrow())

        // Enforces maxBytes from size metadata.
        assertTrue(fs.readFileBytes("nested/dir/file.txt", maxBytes = 3).isFailure)

        // Enforces maxBytes while streaming even if reported sizeBytes is 0.
        val lyingNode = FakeSafTreeNode(
            name = "lying.bin",
            isDirectory = false,
            content = "1234567890".encodeToByteArray(),
            reportedSizeOverride = 0L,
        )
        rootNode.addChild(lyingNode)
        assertTrue(fs.readFileBytes("lying.bin", maxBytes = 4).isFailure)
        assertFalse(fs.exists("nested/dir/missing.txt"))
    }

    @Test
    fun `resolver selects SafWorkspaceFileSystem or TermuxBridgeWorkspaceFileSystem appropriately`() {
        val dummyExecutor = object : CommandExecutor {
            override suspend fun checkEnvironment(): TermuxEnvironmentStatus =
                TermuxEnvironmentStatus(
                    status = TermuxReadinessStatus.READY,
                    termuxInstalled = true,
                    runCommandPermissionGranted = true,
                    externalAppsConfirmed = true,
                    diagnosticMessage = "ready",
                )

            override suspend fun execute(request: CommandRequest): CommandExecutionResult =
                CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        }
        val resolver = AndroidWorkspaceFileSystemResolver(rootProvider, dummyExecutor)

        val safRecord = WorkspaceRecord(
            id = "1",
            displayName = "SAF",
            backing = WorkspaceBacking.SAF_TREE,
            safTreeUri = TREE_URI,
            createdAtUtc = "2026-11-26T00:00:00Z",
            lastOpenedAtUtc = "2026-11-26T00:00:00Z",
        )
        assertTrue(resolver.resolve(safRecord).getOrThrow() is SafWorkspaceFileSystem)

        val termuxWithSaf = WorkspaceRecord(
            id = "2",
            displayName = "Termux+SAF",
            backing = WorkspaceBacking.TERMUX_POSIX,
            termuxPath = "/data/data/com.termux/files/home/cinchrt-workspaces/repo",
            safTreeUri = TREE_URI,
            createdAtUtc = "2026-11-26T00:00:00Z",
            lastOpenedAtUtc = "2026-11-26T00:00:00Z",
        )
        assertTrue(resolver.resolve(termuxWithSaf).getOrThrow() is SafWorkspaceFileSystem)

        val termuxOnly = termuxWithSaf.copy(id = "3", safTreeUri = null)
        assertTrue(resolver.resolve(termuxOnly).getOrThrow() is TermuxBridgeWorkspaceFileSystem)

        assertTrue(resolver.resolve(safRecord.copy(safTreeUri = null)).isFailure)
        assertTrue(resolver.resolve(termuxOnly.copy(termuxPath = null)).isFailure)
    }

    private class RecordingSafRootProvider(
        private val roots: Map<String, SafTreeNode>,
    ) : SafTreeRootProvider {
        var openRootCalls = 0
            private set

        override fun openRoot(treeUri: String): SafTreeNode? {
            openRootCalls++
            return roots[treeUri]
        }
    }

    private class FakeSafTreeNode(
        override val name: String,
        override val isDirectory: Boolean,
        private var content: ByteArray = ByteArray(0),
        private val reportedSizeOverride: Long? = null,
    ) : SafTreeNode {
        private val children = linkedMapOf<String, FakeSafTreeNode>()

        override val isFile: Boolean
            get() = !isDirectory

        override val sizeBytes: Long
            get() = reportedSizeOverride ?: if (isDirectory) 0L else content.size.toLong()

        fun addChild(node: FakeSafTreeNode) {
            children[node.name] = node
        }

        override fun listChildren(): List<SafTreeNode> = children.values.toList()

        override fun findChild(name: String): SafTreeNode? = children[name]

        override fun createDirectory(name: String): SafTreeNode? {
            if (!isDirectory) return null
            return children.getOrPut(name) { FakeSafTreeNode(name = name, isDirectory = true) }
        }

        override fun createFile(mimeType: String, name: String): SafTreeNode? {
            if (!isDirectory) return null
            val node = FakeSafTreeNode(name = name, isDirectory = false)
            children[name] = node
            return node
        }

        override fun openInputStream(): InputStream? =
            if (isDirectory) null else ByteArrayInputStream(content)

        override fun openOutputStreamForOverwrite(): OutputStream? {
            if (isDirectory) return null
            // Truncate content on open (mirrors "wt" mode).
            content = ByteArray(0)
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    content = toByteArray()
                }
            }
        }
    }

    private companion object {
        const val TREE_URI = "content://com.android.externalstorage.documents/tree/primary%3AWorkspace"
    }
}
