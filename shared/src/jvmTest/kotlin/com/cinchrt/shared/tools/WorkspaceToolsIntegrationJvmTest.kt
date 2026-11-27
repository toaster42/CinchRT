package com.cinchrt.shared.tools

import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.workspace.JvmLocalWorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceDefaults
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspaceToolsIntegrationJvmTest {
    private class NoOpCommandExecutor : CommandExecutor {
        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Ready"
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult =
            CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
    }

    @Test
    fun listFilesRespectsDepthHiddenAndIgnoredDirectoriesAgainstRealDisk() = runTest {
        withTempWorkspace { _, fs ->
            fs.writeFileBytes("README.md", "# Project\n".encodeToByteArray()).getOrThrow()
            fs.writeFileBytes("src/Main.kt", "fun main() {}\n".encodeToByteArray()).getOrThrow()
            fs.writeFileBytes("src/nested/Helper.kt", "object Helper\n".encodeToByteArray()).getOrThrow()
            fs.writeFileBytes(".env", "KEY=1\n".encodeToByteArray()).getOrThrow()
            fs.writeFileBytes(".git/HEAD", "ref: refs/heads/main\n".encodeToByteArray()).getOrThrow()
            fs.writeFileBytes("build/out.txt", "ignored\n".encodeToByteArray()).getOrThrow()

            val registry = createRegistry(fs)

            val defaultList = registry.invoke("list_files", buildJsonObject { })
            assertTrue(defaultList.success)
            assertTrue(defaultList.output.contains("README.md"))
            assertTrue(defaultList.output.contains("src/Main.kt"))
            assertTrue(defaultList.output.contains("src/nested/Helper.kt"))
            assertFalse(defaultList.output.contains(".env"))
            assertFalse(defaultList.output.contains(".git"))
            assertFalse(defaultList.output.contains("build/out.txt"))

            val shallowList = registry.invoke(
                "list_files",
                buildJsonObject {
                    put("maxDepth", 1)
                    put("includeHidden", true)
                }
            )
            assertTrue(shallowList.success)
            assertTrue(shallowList.output.contains(".env"))
            assertTrue(shallowList.output.contains("src/"))
            assertFalse(shallowList.output.contains("src/Main.kt"))

            val escapeList = registry.invoke(
                "list_files",
                buildJsonObject { put("path", "../outside") }
            )
            assertFalse(escapeList.success)
            assertEquals("INVALID_ARGUMENTS", escapeList.errorCode)
        }
    }

    @Test
    fun readFileFormatsLineNumbersCapsSpanDetectsBinaryAndOversizedAndDeniesTraversal() = runTest {
        withTempWorkspace { _, fs ->
            val lines = (1..450).joinToString("\n") { "line $it" } + "\n"
            fs.writeFileBytes("src/Long.kt", lines.encodeToByteArray()).getOrThrow()
            fs.writeFileBytes("assets/data.bin", byteArrayOf(0x41, 0x42, 0x00, 0x43)).getOrThrow()
            fs.writeFileBytes(
                "large/huge.txt",
                ByteArray(WorkspaceDefaults.DEFAULT_MAX_READ_BYTES + 64) { 'A'.code.toByte() }
            ).getOrThrow()

            val registry = createRegistry(fs)

            val slice = registry.invoke(
                "read_file",
                buildJsonObject {
                    put("path", "src/Long.kt")
                    put("startLine", 10)
                    put("endLine", 12)
                }
            )
            assertTrue(slice.success)
            assertEquals("10: line 10\n11: line 11\n12: line 12", slice.output)
            assertEquals("10", slice.metadata["startLine"])
            assertEquals("12", slice.metadata["endLine"])
            assertEquals("450", slice.metadata["totalLines"])

            val capped = registry.invoke(
                "read_file",
                buildJsonObject {
                    put("path", "src/Long.kt")
                    put("startLine", 1)
                    put("endLine", 450)
                }
            )
            assertTrue(capped.success)
            assertEquals("400", capped.metadata["endLine"])
            assertEquals("400", capped.metadata["returnedLines"])
            assertEquals("true", capped.metadata["truncated"])
            assertTrue(capped.output.contains("400: line 400"))
            assertFalse(capped.output.contains("401: line 401"))

            val binaryResult = registry.invoke(
                "read_file",
                buildJsonObject { put("path", "assets/data.bin") }
            )
            assertFalse(binaryResult.success)
            assertEquals("BINARY_FILE", binaryResult.errorCode)

            val oversizedResult = registry.invoke(
                "read_file",
                buildJsonObject { put("path", "large/huge.txt") }
            )
            assertFalse(oversizedResult.success)
            assertEquals("FILE_TOO_LARGE", oversizedResult.errorCode)

            val missingResult = registry.invoke(
                "read_file",
                buildJsonObject { put("path", "missing.kt") }
            )
            assertFalse(missingResult.success)
            assertEquals("FILE_NOT_FOUND", missingResult.errorCode)

            val traversalResult = registry.invoke(
                "read_file",
                buildJsonObject { put("path", "../../etc/passwd") }
            )
            assertFalse(traversalResult.success)
            assertEquals("INVALID_ARGUMENTS", traversalResult.errorCode)
        }
    }

    @Test
    fun searchFilesSupportsLiteralAndRegexWhileSkippingIgnoredAndBinaryFiles() = runTest {
        withTempWorkspace { _, fs ->
            fs.writeFileBytes(
                "src/App.kt",
                "fun greet() {\n    println(\"Hello CinchRT\")\n}\n".encodeToByteArray()
            ).getOrThrow()
            fs.writeFileBytes(
                "src/Values.kt",
                "val answer = 42\nval other = 7\n".encodeToByteArray()
            ).getOrThrow()
            fs.writeFileBytes(".git/config", "Hello git\n".encodeToByteArray()).getOrThrow()
            fs.writeFileBytes("build/gen.kt", "Hello build\n".encodeToByteArray()).getOrThrow()
            fs.writeFileBytes("assets/blob.bin", byteArrayOf(0x48, 0x65, 0x00, 0x6C)).getOrThrow()

            val registry = createRegistry(fs)

            val literal = registry.invoke(
                "search_files",
                buildJsonObject { put("query", "Hello") }
            )
            assertTrue(literal.success)
            assertEquals("1", literal.metadata["matchCount"])
            assertTrue(literal.output.contains("src/App.kt:2:     println(\"Hello CinchRT\")"))
            assertFalse(literal.output.contains(".git"))
            assertFalse(literal.output.contains("build"))

            val regex = registry.invoke(
                "search_files",
                buildJsonObject {
                    put("query", """answer\s*=\s*\d+""")
                    put("path", "src")
                    put("isRegex", true)
                    put("maxResults", 10)
                }
            )
            assertTrue(regex.success)
            assertEquals("1", regex.metadata["matchCount"])
            assertTrue(regex.output.contains("src/Values.kt:1: val answer = 42"))
        }
    }

    @Test
    fun applyPatchSupportsDryRunAtomicApplyAndConflictProtectionOnDisk() = runTest {
        withTempWorkspace { root, fs ->
            val original = "package demo\n\nfun add(a: Int, b: Int): Int {\n    return a - b\n}\n"
            fs.writeFileBytes("src/Calc.kt", original.encodeToByteArray()).getOrThrow()

            val validPatch = """
                --- a/src/Calc.kt
                +++ b/src/Calc.kt
                @@ -2,4 +2,4 @@
                 
                 fun add(a: Int, b: Int): Int {
                -    return a - b
                +    return a + b
                 }
            """.trimIndent() + "\n"

            val registry = createRegistry(fs)
            val diskPath = root.resolve("src/Calc.kt")

            val dryRunResult = registry.invoke(
                "apply_patch",
                buildJsonObject {
                    put("path", "src/Calc.kt")
                    put("patch", validPatch)
                    put("dryRun", true)
                }
            )
            assertTrue(dryRunResult.success)
            assertEquals("true", dryRunResult.metadata["dryRun"])
            assertEquals("false", dryRunResult.metadata["applied"])
            assertEquals(original, Files.readString(diskPath))

            val applyResult = registry.invoke(
                "apply_patch",
                buildJsonObject {
                    put("path", "src/Calc.kt")
                    put("patch", validPatch)
                    put("dryRun", false)
                }
            )
            assertTrue(applyResult.success)
            assertEquals("false", applyResult.metadata["dryRun"])
            assertEquals("true", applyResult.metadata["applied"])
            assertEquals("1", applyResult.metadata["hunksApplied"])
            val expectedPatched = "package demo\n\nfun add(a: Int, b: Int): Int {\n    return a + b\n}\n"
            assertEquals(expectedPatched, Files.readString(diskPath))

            val mismatchPatch = """
                @@ -3,3 +3,3 @@
                 fun add(a: Int, b: Int): Int {
                -    return a * b
                +    return a / b
                 }
            """.trimIndent() + "\n"

            val conflictResult = registry.invoke(
                "apply_patch",
                buildJsonObject {
                    put("path", "src/Calc.kt")
                    put("patch", mismatchPatch)
                    put("dryRun", false)
                }
            )
            assertFalse(conflictResult.success)
            assertEquals("PATCH_CONFLICT", conflictResult.errorCode)
            assertEquals(expectedPatched, Files.readString(diskPath))
        }
    }

    private fun createRegistry(fs: JvmLocalWorkspaceFileSystem): ToolRegistry =
        CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpCommandExecutor()
        )

    private suspend fun withTempWorkspace(
        block: suspend (Path, JvmLocalWorkspaceFileSystem) -> Unit
    ) {
        val root = Files.createTempDirectory("cinchrt-tools-jvm-test-")
        try {
            block(root, JvmLocalWorkspaceFileSystem(root))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
