package com.cinchrt.shared.tools

import com.cinchrt.shared.benchmark.ToolCallProbeSuite
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.workspace.WorkspaceDefaults
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolRegistryTest {
    private class InMemoryWorkspaceFileSystem(
        initialFiles: Map<String, ByteArray> = emptyMap()
    ) : WorkspaceFileSystem {
        val files = initialFiles.toMutableMap()
        var writeCount = 0

        override suspend fun listFiles(
            relativePath: String,
            maxDepth: Int,
            includeHidden: Boolean
        ): Result<List<WorkspaceFileEntry>> = runCatching {
            val normalizedRoot = WorkspacePathConfiner.normalizeRelativePath(relativePath, allowRoot = true)
                .getOrThrow()
            files.entries
                .filter { (path, _) ->
                    normalizedRoot.isEmpty() || path == normalizedRoot || path.startsWith("$normalizedRoot/")
                }
                .map { (path, bytes) ->
                    WorkspaceFileEntry(
                        relativePath = path,
                        isDirectory = false,
                        sizeBytes = bytes.size.toLong()
                    )
                }
                .sortedBy { it.relativePath }
        }

        override suspend fun readFileBytes(relativePath: String, maxBytes: Int): Result<ByteArray> = runCatching {
            val normalized = WorkspacePathConfiner.normalizeRelativePath(relativePath, allowRoot = false)
                .getOrThrow()
            val bytes = files[normalized] ?: error("File not found: $normalized")
            require(bytes.size <= maxBytes) { "File '$normalized' size (${bytes.size}) exceeds maxBytes ($maxBytes)" }
            bytes
        }

        override suspend fun writeFileBytes(relativePath: String, bytes: ByteArray): Result<Unit> = runCatching {
            val normalized = WorkspacePathConfiner.normalizeRelativePath(relativePath, allowRoot = false)
                .getOrThrow()
            files[normalized] = bytes
            writeCount++
        }

        override suspend fun exists(relativePath: String): Boolean = relativePath in files
    }

    private class FakeCommandExecutor(
        private val responder: (CommandRequest) -> CommandExecutionResult = {
            CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        }
    ) : CommandExecutor {
        val requests = mutableListOf<CommandRequest>()

        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Ready"
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult {
            requests.add(request)
            return responder(request)
        }
    }

    @Test
    fun registryListsAllSevenCoreToolsAndHandlesUnknownAndFailingToolsSafely() = runTest {
        val fs = InMemoryWorkspaceFileSystem()
        val executor = FakeCommandExecutor()
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = executor,
            termuxWorkspaceDir = "/data/data/com.termux/files/home/cinchrt-workspaces/demo"
        )

        assertEquals(
            listOf(
                "list_files",
                "read_file",
                "search_files",
                "apply_patch",
                "run_command",
                "git_status",
                "git_diff"
            ),
            registry.listToolNames()
        )
        registry.listToolNames().forEach { name ->
            assertNotNull(registry.getTool(name), "Expected tool '$name' to be registered")
        }
        assertNull(registry.getTool("nonexistent_tool"))

        val unknown = registry.invoke("nonexistent_tool", buildJsonObject { })
        assertFalse(unknown.success)
        assertEquals("UNKNOWN_TOOL", unknown.errorCode)

        val throwingTool = object : AgentTool {
            override val name = "exploding_tool"
            override val description = "Throws runtime exception"
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                error("Boom")
            }
        }
        val cancellingTool = object : AgentTool {
            override val name = "cancelling_tool"
            override val description = "Throws cancellation"
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                throw CancellationException("Cancelled")
            }
        }
        val customRegistry = ToolRegistry(listOf(throwingTool, cancellingTool))
        val failed = customRegistry.invoke("exploding_tool", buildJsonObject { })
        assertFalse(failed.success)
        assertEquals("TOOL_EXECUTION_FAILED", failed.errorCode)
        assertTrue(failed.output.contains("Boom"))

        assertFailsWith<CancellationException> {
            customRegistry.invoke("cancelling_tool", buildJsonObject { })
        }
    }

    @Test
    fun dispatchesExactToolCallProbeSuitePayloads() = runTest {
        val mainContent = (1..60).joinToString("\n") { "val line$it = $it" } + "\n"
        val calcContent = "fun add(a: Int, b: Int) = a - b\n"
        val fs = InMemoryWorkspaceFileSystem(
            mapOf(
                "src/Main.kt" to mainContent.encodeToByteArray(),
                "src/Calculator.kt" to calcContent.encodeToByteArray()
            )
        )
        val executor = FakeCommandExecutor { req ->
            CommandExecutionResult(
                exitCode = 0,
                stdout = "BUILD SUCCESSFUL in ${req.workingDir}",
                stderr = "",
                durationMs = 15L
            )
        }
        val termuxDir = "/data/data/com.termux/files/home/cinchrt-workspaces/app"
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = executor,
            termuxWorkspaceDir = termuxDir
        )

        val readPayload = """{"tool":"read_file","arguments":{"path":"src/Main.kt","startLine":1,"endLine":50}}"""
        val readCase = ToolCallProbeSuite.defaultCases.first { it.expectedToolName == "read_file" }
        assertTrue(ToolCallProbeSuite.evaluateOutput(readCase, readPayload).passed)

        val readArgs = Json.parseToJsonElement(readPayload).jsonObject["arguments"]!!.jsonObject
        val readResult = registry.invoke("read_file", readArgs)
        assertTrue(readResult.success)
        assertNull(readResult.errorCode)
        assertTrue(readResult.output.startsWith("1: val line1 = 1"))
        assertTrue(readResult.output.contains("50: val line50 = 50"))
        assertFalse(readResult.output.contains("51: val line51 = 51"))
        assertEquals("50", readResult.metadata["returnedLines"])

        val patchText = "@@ -1,1 +1,1 @@\n-fun add(a: Int, b: Int) = a - b\n+fun add(a: Int, b: Int) = a + b\n"
        val patchPayload = Json.encodeToString(
            buildJsonObject {
                put("tool", "apply_patch")
                put(
                    "arguments",
                    buildJsonObject {
                        put("path", "src/Calculator.kt")
                        put("patch", patchText)
                        put("dryRun", true)
                    }
                )
            }
        )
        val patchCase = ToolCallProbeSuite.defaultCases.first { it.expectedToolName == "apply_patch" }
        assertTrue(ToolCallProbeSuite.evaluateOutput(patchCase, patchPayload).passed)

        val patchArgs = Json.parseToJsonElement(patchPayload).jsonObject["arguments"]!!.jsonObject
        val patchResult = registry.invoke("apply_patch", patchArgs)
        assertTrue(patchResult.success)
        assertEquals("true", patchResult.metadata["dryRun"])
        assertEquals("false", patchResult.metadata["applied"])
        assertEquals(0, fs.writeCount)
        assertEquals(calcContent, fs.files["src/Calculator.kt"]!!.decodeToString())

        val cmdPayload = """{"tool":"run_command","arguments":{"command":"./gradlew test","workingDir":"."}}"""
        val cmdCase = ToolCallProbeSuite.defaultCases.first { it.expectedToolName == "run_command" }
        assertTrue(ToolCallProbeSuite.evaluateOutput(cmdCase, cmdPayload).passed)

        val cmdArgs = Json.parseToJsonElement(cmdPayload).jsonObject["arguments"]!!.jsonObject
        val cmdResult = registry.invoke("run_command", cmdArgs)
        assertTrue(cmdResult.success)
        assertEquals("0", cmdResult.metadata["exitCode"])
        assertEquals(1, executor.requests.size)
        assertEquals("/data/data/com.termux/files/usr/bin/sh", executor.requests[0].executablePath)
        assertEquals(listOf("-c", "./gradlew test"), executor.requests[0].arguments)
        assertEquals(termuxDir, executor.requests[0].workingDir)
    }

    @Test
    fun rejectsStrictTypeCoercionMissingArgsAndOutOfRangeValues() = runTest {
        val fs = InMemoryWorkspaceFileSystem(
            mapOf("src/Main.kt" to "line 1\n".encodeToByteArray())
        )
        val executor = FakeCommandExecutor()
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = executor,
            termuxWorkspaceDir = "/data/data/com.termux/files/home/cinchrt-workspaces/app"
        )

        val invalidInvocations = listOf(
            // read_file invalid cases
            "read_file" to buildJsonObject { },
            "read_file" to buildJsonObject { put("path", "   ") },
            "read_file" to buildJsonObject {
                put("path", "src/Main.kt")
                put("startLine", "1")
            },
            "read_file" to buildJsonObject {
                put("path", "src/Main.kt")
                put("startLine", 5)
                put("endLine", 2)
            },
            "read_file" to buildJsonObject {
                put("path", "../secret.txt")
            },
            // apply_patch invalid cases (non-boolean dryRun)
            "apply_patch" to buildJsonObject {
                put("path", "src/Main.kt")
                put("patch", "@@ -1 +1 @@\n-line 1\n+line 2\n")
                put("dryRun", "true")
            },
            "apply_patch" to buildJsonObject {
                put("path", "src/Main.kt")
                put("patch", "@@ -1 +1 @@\n-line 1\n+line 2\n")
                put("dryRun", 1)
            },
            "apply_patch" to buildJsonObject {
                put("path", "src/Main.kt")
            },
            // list_files invalid cases
            "list_files" to buildJsonObject { put("maxDepth", "4") },
            "list_files" to buildJsonObject { put("maxDepth", 17) },
            "list_files" to buildJsonObject { put("includeHidden", "false") },
            "list_files" to buildJsonObject { put("path", "/etc") },
            // search_files invalid cases
            "search_files" to buildJsonObject { put("query", "   ") },
            "search_files" to buildJsonObject {
                put("query", "hello")
                put("isRegex", "true")
            },
            "search_files" to buildJsonObject {
                put("query", "hello")
                put("maxResults", 0)
            },
            "search_files" to buildJsonObject {
                put("query", "[unclosed")
                put("isRegex", true)
            },
            // run_command invalid cases
            "run_command" to buildJsonObject { put("command", "  ") },
            "run_command" to buildJsonObject {
                put("command", "ls")
                put("timeoutSec", "60")
            },
            "run_command" to buildJsonObject {
                put("command", "ls")
                put("timeoutSec", 301)
            },
            "run_command" to buildJsonObject {
                put("command", "ls")
                put("workingDir", "../outside")
            },
            "run_command" to buildJsonObject {
                put("command", "ls")
                put("workingDir", "/etc")
            },
            // git_diff invalid cases
            "git_diff" to buildJsonObject { put("staged", "true") },
            "git_diff" to buildJsonObject { put("path", "../outside.kt") }
        )

        for ((toolName, args) in invalidInvocations) {
            val result = registry.invoke(toolName, args)
            assertFalse(result.success, "Expected $toolName($args) to fail")
            assertEquals(
                "INVALID_ARGUMENTS",
                result.errorCode,
                "Expected INVALID_ARGUMENTS for $toolName($args), got ${result.errorCode}: ${result.output}"
            )
        }
        assertTrue(executor.requests.isEmpty(), "Executor must not be called for invalid arguments")
    }

    @Test
    fun runCommandEnforcesTermuxWorkspaceRedactsSecretsAndReportsTruncationAndTimeout() = runTest {
        var activeTermuxDir: String? = null
        val secret = "ghp_superSecret123"
        val executor = FakeCommandExecutor { req ->
            when {
                req.arguments == listOf("-c", "slow") -> CommandExecutionResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "timed out with $secret",
                    durationMs = 5_000L,
                    timedOut = true
                )
                req.arguments == listOf("-c", "fail") -> CommandExecutionResult(
                    exitCode = 2,
                    stdout = "partial $secret",
                    stderr = "error $secret",
                    stdoutTruncated = true,
                    stderrTruncated = false,
                    stdoutOriginalLength = 120_000,
                    stderrOriginalLength = 23,
                    durationMs = 120L
                )
                else -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = "ok in ${req.workingDir}",
                    stderr = ""
                )
            }
        }
        val registry = CoreCodingTools.createRegistry(
            fileSystemProvider = { null },
            commandExecutor = executor,
            termuxDirProvider = { activeTermuxDir },
            secretRedactor = { it.replace(secret, "[REDACTED]") }
        )

        val missingTermux = registry.invoke(
            "run_command",
            buildJsonObject { put("command", "echo hi") }
        )
        assertFalse(missingTermux.success)
        assertEquals("TERMUX_WORKSPACE_REQUIRED", missingTermux.errorCode)

        activeTermuxDir = "/data/data/com.termux/files/home/cinchrt-workspaces/proj"

        val subDirOk = registry.invoke(
            "run_command",
            buildJsonObject {
                put("command", "pwd")
                put("workingDir", "sub/dir")
                put("timeoutSec", 30)
            }
        )
        assertTrue(subDirOk.success)
        assertEquals(
            "/data/data/com.termux/files/home/cinchrt-workspaces/proj/sub/dir",
            executor.requests.last().workingDir
        )
        assertEquals(30_000L, executor.requests.last().timeoutMs)

        val timedOut = registry.invoke(
            "run_command",
            buildJsonObject { put("command", "slow") }
        )
        assertFalse(timedOut.success)
        assertEquals("COMMAND_TIMED_OUT", timedOut.errorCode)
        assertEquals("true", timedOut.metadata["timedOut"])
        assertFalse(timedOut.output.contains(secret))
        assertTrue(timedOut.output.contains("[REDACTED]"))

        val failedCmd = registry.invoke(
            "run_command",
            buildJsonObject { put("command", "fail") }
        )
        assertFalse(failedCmd.success)
        assertEquals("COMMAND_FAILED", failedCmd.errorCode)
        assertEquals("2", failedCmd.metadata["exitCode"])
        assertEquals("true", failedCmd.metadata["stdoutTruncated"])
        assertEquals("120000", failedCmd.metadata["stdoutOriginalLength"])
        assertFalse(failedCmd.output.contains(secret))
        assertFalse(failedCmd.metadata["stdout"].orEmpty().contains(secret))
        assertFalse(failedCmd.metadata["stderr"].orEmpty().contains(secret))
    }

    @Test
    fun gitStatusAndGitDiffDelegateToGitWorkflowServiceWithFakeCommandExecutor() = runTest {
        var activeTermuxDir: String? = null
        val executor = FakeCommandExecutor { req ->
            when {
                req.arguments.firstOrNull() == "status" -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = "## main...origin/main [ahead 2, behind 1]\nM  src/App.kt\n M README.md\n?? notes.txt\n",
                    stderr = ""
                )
                req.arguments.firstOrNull() == "diff" -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = "diff --git a/src/App.kt b/src/App.kt\n@@ -1 +1 @@\n-old\n+new\n",
                    stderr = ""
                )
                else -> CommandExecutionResult(exitCode = 1, stdout = "", stderr = "unexpected command")
            }
        }
        val gitService = GitWorkflowService(executor)
        val registry = CoreCodingTools.createRegistry(
            fileSystemProvider = { null },
            commandExecutor = executor,
            gitWorkflowService = gitService,
            termuxDirProvider = { activeTermuxDir }
        )

        val noTermuxStatus = registry.invoke("git_status", buildJsonObject { })
        assertFalse(noTermuxStatus.success)
        assertEquals("TERMUX_WORKSPACE_REQUIRED", noTermuxStatus.errorCode)

        val noTermuxDiff = registry.invoke("git_diff", buildJsonObject { })
        assertFalse(noTermuxDiff.success)
        assertEquals("TERMUX_WORKSPACE_REQUIRED", noTermuxDiff.errorCode)

        activeTermuxDir = "/data/data/com.termux/files/home/cinchrt-workspaces/repo"

        val statusResult = registry.invoke("git_status", buildJsonObject { })
        assertTrue(statusResult.success)
        assertEquals("main", statusResult.metadata["branch"])
        assertEquals("2", statusResult.metadata["ahead"])
        assertEquals("1", statusResult.metadata["behind"])
        assertEquals("1", statusResult.metadata["stagedCount"])
        assertEquals("1", statusResult.metadata["unstagedCount"])
        assertEquals("1", statusResult.metadata["untrackedCount"])
        assertTrue(statusResult.output.contains("src/App.kt"))
        assertTrue(statusResult.output.contains("README.md"))
        assertTrue(statusResult.output.contains("notes.txt"))

        val diffResult = registry.invoke(
            "git_diff",
            buildJsonObject {
                put("staged", true)
                put("path", "src/App.kt")
            }
        )
        assertTrue(diffResult.success)
        assertEquals("true", diffResult.metadata["staged"])
        assertEquals("src/App.kt", diffResult.metadata["path"])
        assertEquals("true", diffResult.metadata["hasChanges"])
        assertTrue(diffResult.output.contains("+new"))
        assertEquals(
            listOf("diff", "--cached", "--", "src/App.kt"),
            executor.requests.last().arguments
        )
    }

    @Test
    fun dynamicFileSystemProviderSwitchesBetweenNullAndActiveWorkspaceAndResultSerializes() = runTest {
        var activeFs: WorkspaceFileSystem? = null
        val executor = FakeCommandExecutor()
        val registry = CoreCodingTools.createRegistry(
            fileSystemProvider = { activeFs },
            commandExecutor = executor,
            termuxDirProvider = { null }
        )

        val withoutFs = registry.invoke("list_files", buildJsonObject { })
        assertFalse(withoutFs.success)
        assertEquals("WORKSPACE_REQUIRED", withoutFs.errorCode)

        activeFs = InMemoryWorkspaceFileSystem(
            mapOf("README.md" to "# Hello\n".encodeToByteArray())
        )
        val withFs = registry.invoke("list_files", buildJsonObject { })
        assertTrue(withFs.success)
        assertTrue(withFs.output.contains("README.md"))

        val encoded = Json.encodeToString(withFs)
        val decoded = Json.decodeFromString<ToolExecutionResult>(encoded)
        assertEquals(withFs, decoded)
    }

    @Test
    fun listToolsAndDefaultAgentToolPropertiesRemainBackwardCompatible() = runTest {
        val simpleTool = object : AgentTool {
            override val name = "simple_tool"
            override val description = "Minimal tool using default properties"
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
                ToolExecutionResult(toolName = name, success = true, output = "ok")
        }

        assertNull(simpleTool.parameterSchemaSummary)
        assertEquals(ToolSource.BUILT_IN, simpleTool.source)
        assertFalse(simpleTool.requiresNetwork)
        assertNull(simpleTool.riskTierOverride)
        assertNull(simpleTool.mcpMetadata)
        assertEquals("OFFLINE", ToolErrorCodes.OFFLINE)

        val registry = ToolRegistry(listOf(simpleTool))
        assertEquals(listOf(simpleTool), registry.listTools())
    }
}
