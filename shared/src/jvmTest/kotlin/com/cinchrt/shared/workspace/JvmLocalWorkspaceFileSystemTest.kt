package com.cinchrt.shared.workspace

import kotlinx.coroutines.test.runTest
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmLocalWorkspaceFileSystemTest {
    @Test
    fun listsFilesSkippingIgnoredDirectoriesRespectingDepthHiddenAndEntryCap() = runTest {
        withTempWorkspace { root, fs ->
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
                defaultEntries
            )

            val withHidden = fs.listFiles(includeHidden = true).getOrThrow().map { it.relativePath }
            assertTrue(".hidden" in withHidden)
            assertTrue(".hiddenDir/inside.txt" in withHidden)
            assertFalse(withHidden.any { it.startsWith(".git") || it.startsWith("build") || it.startsWith(".gradle") || it.startsWith("node_modules") })

            val depthOne = fs.listFiles(maxDepth = 1).getOrThrow().map { it.relativePath }
            assertEquals(listOf("README.md", "src"), depthOne)

            val subDirEntries = fs.listFiles(relativePath = "src", maxDepth = 1).getOrThrow().map { it.relativePath }
            assertEquals(listOf("src/Main.kt", "src/deep"), subDirEntries)

            assertTrue(fs.listFiles(maxDepth = -1).isFailure)

            val cappedFs = JvmLocalWorkspaceFileSystem(root, maxListEntries = 2)
            assertEquals(2, cappedFs.listFiles().getOrThrow().size)
        }
    }

    @Test
    fun writesAtomicallyReadsBoundedAndRejectsOversizedOrTraversalPaths() = runTest {
        withTempWorkspace { root, fs ->
            val initial = "hello world".encodeToByteArray()
            fs.writeFileBytes("dir/file.txt", initial).getOrThrow()
            assertTrue(fs.exists("dir/file.txt"))
            assertContentEquals(initial, fs.readFileBytes("dir/file.txt").getOrThrow())

            val updated = "updated content".encodeToByteArray()
            fs.writeFileBytes("dir/file.txt", updated).getOrThrow()
            assertContentEquals(updated, fs.readFileBytes("dir/file.txt").getOrThrow())

            val leftoverTemps = Files.list(root.resolve("dir")).use { stream ->
                stream.filter { it.fileName.toString().contains(".cinchrt-tmp-") }.count()
            }
            assertEquals(0L, leftoverTemps)

            val oversized = fs.readFileBytes("dir/file.txt", maxBytes = 4)
            assertTrue(oversized.isFailure, "Expected oversized read to fail strictly without truncation")

            assertTrue(fs.readFileBytes("../outside.txt").isFailure)
            assertTrue(fs.readFileBytes("dir\\..\\outside.txt").isFailure)
            assertTrue(fs.writeFileBytes("../outside.txt", initial).isFailure)
            assertTrue(fs.writeFileBytes("/etc/passwd", initial).isFailure)
            assertFalse(fs.exists("../outside.txt"))
            assertFalse(fs.exists("dir/missing.txt"))
        }
    }

    @Test
    fun blocksSymlinkEscapesOutsideCanonicalWorkspaceRoot() = runTest {
        val outsideDir = Files.createTempDirectory("cinchrt-outside-")
        val outsideFile = outsideDir.resolve("secret.txt")
        Files.writeString(outsideFile, "top-secret")

        try {
            withTempWorkspace { root, fs ->
                val symlinkPath = root.resolve("escape-link.txt")
                val symlinkDirPath = root.resolve("escape-dir")
                val createdSymlinks = try {
                    Files.createSymbolicLink(symlinkPath, outsideFile)
                    Files.createSymbolicLink(symlinkDirPath, outsideDir)
                    true
                } catch (_: UnsupportedOperationException) {
                    false
                } catch (_: FileSystemException) {
                    false
                }

                if (createdSymlinks) {
                    assertFalse(fs.exists("escape-link.txt"))
                    assertTrue(fs.readFileBytes("escape-link.txt").isFailure)
                    assertTrue(fs.writeFileBytes("escape-link.txt", "overwrite".encodeToByteArray()).isFailure)
                    assertTrue(fs.writeFileBytes("escape-dir/new.txt", "overwrite".encodeToByteArray()).isFailure)
                    assertTrue(fs.listFiles("escape-dir").isFailure)

                    val listed = fs.listFiles().getOrThrow().map { it.relativePath }
                    assertFalse("escape-link.txt" in listed)
                    assertFalse("escape-dir" in listed)
                    assertFalse(listed.any { it.startsWith("escape-dir/") })
                }
            }
        } finally {
            Files.deleteIfExists(outsideFile)
            Files.deleteIfExists(outsideDir)
        }
    }

    private suspend fun withTempWorkspace(block: suspend (Path, JvmLocalWorkspaceFileSystem) -> Unit) {
        val tempRoot = Files.createTempDirectory("cinchrt-ws-test-")
        try {
            block(tempRoot, JvmLocalWorkspaceFileSystem(tempRoot))
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }
}
