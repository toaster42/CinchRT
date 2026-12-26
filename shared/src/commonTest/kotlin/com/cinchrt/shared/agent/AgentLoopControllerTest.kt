package com.cinchrt.shared.agent

import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.benchmark.AgentStrategy
import com.cinchrt.shared.benchmark.TurnLimits
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.CoreCodingTools
import com.cinchrt.shared.tools.McpToolDisplayMetadata
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.tools.ToolSource
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AgentLoopControllerTest {

    private class InMemoryWorkspaceFileSystem(
        initialFiles: Map<String, String> = emptyMap()
    ) : WorkspaceFileSystem {
        val files = initialFiles.mapValues { (_, v) -> v.encodeToByteArray() }.toMutableMap()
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
            files[normalized] ?: error("File not found: $normalized")
        }

        override suspend fun writeFileBytes(relativePath: String, bytes: ByteArray): Result<Unit> = runCatching {
            val normalized = WorkspacePathConfiner.normalizeRelativePath(relativePath, allowRoot = false)
                .getOrThrow()
            files[normalized] = bytes
            writeCount += 1
        }

        override suspend fun exists(relativePath: String): Boolean = relativePath in files

        fun readText(path: String): String = files[path]?.decodeToString().orEmpty()
    }

    private class NoOpCommandExecutor : CommandExecutor {
        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Ready"
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult =
            CommandExecutionResult(exitCode = 0, stdout = "ok", stderr = "")
    }

    private suspend fun loadEngine(engine: FakeInferenceEngine) {
        assertTrue(
            engine.load(
                EngineLoadRequest(
                    modelId = "qwen-2.5-coder-3b-int4",
                    modelPath = "/models/qwen.litertlm",
                    cacheDir = "/cache",
                    backendPolicy = BackendPolicy.Strict(HardwareBackend.CPU)
                )
            ).isSuccess
        )
    }

    @Test
    fun boundedPatchConsumesOneActionAndRejectsChangedPreviewBytes() = runTest {
        for (outcome in listOf("approve", "stale", "reject", "trust")) {
            val fs = InMemoryWorkspaceFileSystem(mapOf("a.txt" to "old\n"))
            var step = 0
            val engine = FakeInferenceEngine(FakeInferenceConfig(chunkMatcher = {
                if (step++ == 0) listOf(FakeStreamChunk.ToolCall("apply_patch", buildJsonObject {
                    put("path", "a.txt")
                    put("patch", "@@ -1 +1 @@\n-old\n+new\n")
                    put("dryRun", outcome == "trust")
                })) else listOf(FakeStreamChunk.Answer("done"))
            }))
            loadEngine(engine)
            val loop = AgentLoopController(engine, CoreCodingTools.createRegistry(fs, NoOpCommandExecutor()),
                strategy = AgentStrategy.Bounded, limits = TurnLimits(maxExternalActions = 1))
            val mode = if (outcome == "trust") HitlApprovalMode.SESSION_TRUST else HitlApprovalMode.AUTO_READ_GATE_MUTATING
            val result = loop.runTurn("patch", hitlModeProvider = { mode }, callbacks = object : AgentTurnCallbacks {
                override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                    val id = pendingApprovalCallId ?: return
                    assertEquals(0, fs.writeCount)
                    assertEquals("old\n", fs.readText("a.txt"))
                    if (outcome == "stale") fs.files["a.txt"] = "old\nother\n".encodeToByteArray()
                    assertTrue(if (outcome == "reject") loop.rejectToolCall(id) else loop.approveToolCall(id))
                }
            })
            assertEquals(2, result.usage.generations)
            assertEquals(1, result.usage.externalActions)
            assertEquals(if (outcome == "reject") 1 else 0, result.usage.rejections)
            val expected = when (outcome) {
                "reject" -> "old\n"
                "stale" -> "old\nother\n"
                else -> "new\n"
            }
            assertEquals(expected, fs.readText("a.txt"))
            assertEquals(if (expected == "new\n") 1 else 0, fs.writeCount)
            if (outcome == "stale") assertEquals("PATCH_CONFLICT", result.toolCalls.single().errorCode)
            engine.unload()
        }
    }

    @Test
    fun multiStepReadThenApplyPatchWithDryRunPreviewAndApprovalUpdatesFile() = runTest {
        val fs = InMemoryWorkspaceFileSystem(
            mapOf("src/Main.kt" to "fun greet() = \"hi\"\n")
        )
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpCommandExecutor()
        )

        var step = 0
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = { prompt ->
                    when (step++) {
                        0 -> listOf(
                            FakeStreamChunk.Thinking("Inspect Main.kt first."),
                            FakeStreamChunk.ToolCall(
                                toolName = "read_file",
                                arguments = buildJsonObject { put("path", "src/Main.kt") }
                            )
                        )
                        1 -> {
                            assertTrue(prompt.contains("fun greet() = \"hi\""))
                            listOf(
                                FakeStreamChunk.Answer(
                                    """```json
                                    |{"tool": "apply_patch", "arguments": {"path": "src/Main.kt", "patch": "@@ -1 +1 @@\n-fun greet() = \"hi\"\n+fun greet() = \"hello\"\n"}}
                                    |```""".trimMargin()
                                )
                            )
                        }
                        else -> {
                            assertTrue(prompt.contains("Applied patch on 'src/Main.kt'"))
                            listOf(
                                FakeStreamChunk.Answer("<think>Patch applied cleanly.</think>Updated greet() to return hello.")
                            )
                        }
                    }
                },
                ttftMs = 10L,
                perTokenDelayMs = 5L
            )
        )
        loadEngine(engine)

        var clock = 1000L
        val loop = AgentLoopController(
            engine = engine,
            toolRegistry = registry,
            clockMs = { clock += 10L; clock }
        )

        var latestTraces: List<ToolCallTrace> = emptyList()
        var pendingCallId: String? = null
        val callbacks = object : AgentTurnCallbacks {
            override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                latestTraces = toolCalls
                pendingCallId = pendingApprovalCallId
            }
        }

        val deferredResult = async {
            loop.runTurn(
                userPrompt = "Update greet() in src/Main.kt",
                hitlModeProvider = { HitlApprovalMode.AUTO_READ_GATE_MUTATING },
                callbacks = callbacks
            )
        }

        // Let step 0 auto-run read_file and step 1 pause at apply_patch HITL gate
        advanceUntilIdle()

        val callIdToApprove = assertNotNull(pendingCallId)
        assertEquals(2, latestTraces.size)
        assertEquals(ToolApprovalState.AUTO_APPROVED, latestTraces[0].approvalState)
        assertEquals(ToolCallStatus.SUCCEEDED, latestTraces[0].status)

        val pendingPatch = latestTraces[1]
        assertEquals("apply_patch", pendingPatch.toolName)
        assertEquals(ToolApprovalState.PENDING, pendingPatch.approvalState)
        assertEquals(ToolCallStatus.PENDING_APPROVAL, pendingPatch.status)
        val preview = assertNotNull(pendingPatch.diffPreview)
        assertEquals("src/Main.kt", preview.path)
        assertEquals(1, preview.linesAdded)
        assertEquals(1, preview.linesRemoved)
        assertEquals(1, preview.hunksCount)
        assertNull(preview.dryRunError)
        assertTrue(preview.unifiedDiffText.contains("+fun greet() = \"hello\""))
        // Disk MUST remain untouched before approval
        assertEquals(0, fs.writeCount)
        assertEquals("fun greet() = \"hi\"\n", fs.readText("src/Main.kt"))

        assertTrue(loop.approveToolCall(callIdToApprove))
        val result = deferredResult.await()

        assertEquals("Updated greet() to return hello.", result.finalText)
        assertTrue(result.thinkingText.contains("Inspect Main.kt first."))
        assertTrue(result.thinkingText.contains("Patch applied cleanly."))
        assertEquals(1, fs.writeCount)
        assertEquals("fun greet() = \"hello\"\n", fs.readText("src/Main.kt"))
        assertEquals(ToolApprovalState.APPROVED, result.toolCalls[1].approvalState)
        assertEquals(ToolCallStatus.SUCCEEDED, result.toolCalls[1].status)
        assertNotNull(result.toolCalls[1].diffPreview)
    }

    @Test
    fun rejectApplyPatchLeavesDiskUntouchedAndFeedsUserRejectedObservation() = runTest {
        val original = "val version = 1\n"
        val fs = InMemoryWorkspaceFileSystem(mapOf("Config.kt" to original))
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpCommandExecutor()
        )

        val observedPrompts = mutableListOf<String>()
        var step = 0
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = { prompt ->
                    observedPrompts.add(prompt)
                    when (step++) {
                        0 -> listOf(
                            FakeStreamChunk.ToolCall(
                                toolName = "apply_patch",
                                arguments = buildJsonObject {
                                    put("path", "Config.kt")
                                    put("patch", "@@ -1 +1 @@\n-val version = 1\n+val version = 2\n")
                                }
                            )
                        )
                        else -> listOf(
                            FakeStreamChunk.Answer("Okay, I cancelled the patch as requested.")
                        )
                    }
                }
            )
        )
        loadEngine(engine)

        val loop = AgentLoopController(engine = engine, toolRegistry = registry)
        var pendingCallId: String? = null
        val deferred = async {
            loop.runTurn(
                userPrompt = "Bump version",
                callbacks = object : AgentTurnCallbacks {
                    override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                        pendingCallId = pendingApprovalCallId
                    }
                }
            )
        }

        advanceUntilIdle()
        val callId = assertNotNull(pendingCallId)
        assertTrue(loop.rejectToolCall(callId))
        val result = deferred.await()

        assertEquals(0, fs.writeCount)
        assertEquals(original, fs.readText("Config.kt"))
        assertEquals("Okay, I cancelled the patch as requested.", result.finalText)
        assertEquals(1, result.toolCalls.size)
        assertEquals(ToolApprovalState.REJECTED, result.toolCalls.single().approvalState)
        assertEquals(ToolCallStatus.REJECTED, result.toolCalls.single().status)
        assertEquals(AgentLoopController.USER_REJECTED_ERROR_CODE, result.toolCalls.single().errorCode)
        assertTrue(observedPrompts.last().contains("USER_REJECTED"))
    }

    @Test
    fun strictAskAllGatesReadFileWhileSessionTrustAutoAppliesPatch() = runTest {
        val fs = InMemoryWorkspaceFileSystem(mapOf("a.txt" to "old\n"))
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpCommandExecutor()
        )

        // 1) STRICT_ASK_ALL gates read_file
        var strictStep = 0
        val strictEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = {
                    when (strictStep++) {
                        0 -> listOf(
                            FakeStreamChunk.ToolCall(
                                toolName = "read_file",
                                arguments = buildJsonObject { put("path", "a.txt") }
                            )
                        )
                        else -> listOf(FakeStreamChunk.Answer("Read complete."))
                    }
                }
            )
        )
        loadEngine(strictEngine)
        val strictLoop = AgentLoopController(engine = strictEngine, toolRegistry = registry)
        var strictPendingId: String? = null
        val strictDeferred = async {
            strictLoop.runTurn(
                userPrompt = "Read a.txt",
                hitlModeProvider = { HitlApprovalMode.STRICT_ASK_ALL },
                callbacks = object : AgentTurnCallbacks {
                    override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                        strictPendingId = pendingApprovalCallId
                    }
                }
            )
        }
        advanceUntilIdle()
        val readCallId = assertNotNull(strictPendingId)
        assertTrue(strictLoop.approveToolCall(readCallId))
        val strictResult = strictDeferred.await()
        assertEquals(ToolApprovalState.APPROVED, strictResult.toolCalls.single().approvalState)
        assertEquals("Read complete.", strictResult.finalText)

        // 2) SESSION_TRUST auto-runs apply_patch without pausing and still attaches diffPreview
        var trustStep = 0
        val trustEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = {
                    when (trustStep++) {
                        0 -> listOf(
                            FakeStreamChunk.ToolCall(
                                toolName = "apply_patch",
                                arguments = buildJsonObject {
                                    put("path", "a.txt")
                                    put("patch", "@@ -1 +1 @@\n-old\n+new\n")
                                }
                            )
                        )
                        else -> listOf(FakeStreamChunk.Answer("Auto patched."))
                    }
                }
            )
        )
        loadEngine(trustEngine)
        val trustLoop = AgentLoopController(engine = trustEngine, toolRegistry = registry)
        val trustResult = trustLoop.runTurn(
            userPrompt = "Patch a.txt",
            hitlModeProvider = { HitlApprovalMode.SESSION_TRUST }
        )
        assertEquals("Auto patched.", trustResult.finalText)
        assertEquals("new\n", fs.readText("a.txt"))
        assertEquals(ToolApprovalState.AUTO_APPROVED, trustResult.toolCalls.single().approvalState)
        assertEquals(ToolCallStatus.SUCCEEDED, trustResult.toolCalls.single().status)
        assertEquals(1, trustResult.toolCalls.single().diffPreview?.linesAdded)
    }

    @Test
    fun enforcesMaxToolStepsAndStopsCleanlyWithoutInvokingFurtherTools() = runTest {
        val fs = InMemoryWorkspaceFileSystem(mapOf("a.txt" to "hello\n"))
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpCommandExecutor()
        )
        var modelCalls = 0
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = {
                    modelCalls += 1
                    listOf(
                        FakeStreamChunk.Answer("""{"tool": "read_file", "arguments": {"path": "a.txt"}}""")
                    )
                }
            )
        )
        loadEngine(engine)

        val loop = AgentLoopController(
            engine = engine,
            toolRegistry = registry,
            maxToolSteps = 2
        )
        val result = loop.runTurn(
            userPrompt = "Keep reading",
            hitlModeProvider = { HitlApprovalMode.AUTO_READ_GATE_MUTATING }
        )

        assertEquals(2, result.toolCalls.size)
        assertEquals(3, modelCalls) // step 0, step 1, step 2 (blocked from invoking tool #3)
        assertTrue(result.finalText.contains("maximum of 2 tool steps"))
    }

    @Test
    fun cancelsPendingApprovalCleanlyAsCancelled() = runTest {
        val fs = InMemoryWorkspaceFileSystem(mapOf("a.txt" to "hello\n"))
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpCommandExecutor()
        )
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = {
                    listOf(
                        FakeStreamChunk.ToolCall(
                            toolName = "run_command",
                            arguments = buildJsonObject { put("command", "echo hi") }
                        )
                    )
                }
            )
        )
        loadEngine(engine)

        val loop = AgentLoopController(engine = engine, toolRegistry = registry)
        var latestTraces: List<ToolCallTrace> = emptyList()
        var pendingId: String? = null
        val deferred = async {
            loop.runTurn(
                userPrompt = "Run echo",
                callbacks = object : AgentTurnCallbacks {
                    override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                        latestTraces = toolCalls
                        pendingId = pendingApprovalCallId
                    }
                }
            )
        }

        runCurrent()
        advanceUntilIdle()
        assertNotNull(pendingId)
        assertEquals(ToolCallStatus.PENDING_APPROVAL, latestTraces.single().status)

        loop.cancelPendingApprovals()
        deferred.cancel()
        assertFailsWith<CancellationException> {
            deferred.await()
        }
        assertEquals(ToolApprovalState.CANCELLED, latestTraces.single().approvalState)
        assertEquals(ToolCallStatus.CANCELLED, latestTraces.single().status)
        assertNull(pendingId)
    }

    @Test
    fun gatesUntrustedMcpAndCustomToolsWhileAutoApprovingTrustedReadOnlyOverride() = runTest {
        val executedTools = mutableListOf<String>()
        val untrustedMcpTool = object : AgentTool {
            override val name = "mcp__docs__fetch_page"
            override val description = "Fetch docs page"
            override val source = ToolSource.MCP
            override val mcpMetadata = McpToolDisplayMetadata(
                serverId = "docs",
                serverName = "Docs",
                remoteToolName = "fetch_page",
                readOnlyHint = true
            )
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                executedTools.add(name)
                return ToolExecutionResult(toolName = name, success = true, output = "doc body")
            }
        }
        val untrustedCustomTool = object : AgentTool {
            override val name = "custom__deploy_check"
            override val description = "Run deploy check"
            override val source = ToolSource.CUSTOM
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                executedTools.add(name)
                return ToolExecutionResult(toolName = name, success = true, output = "deployed")
            }
        }
        val trustedMcpTool = object : AgentTool {
            override val name = "mcp__docs__list_topics"
            override val description = "List topics"
            override val source = ToolSource.MCP
            override val riskTierOverride = ToolRiskTier.READ_ONLY
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                executedTools.add(name)
                return ToolExecutionResult(toolName = name, success = true, output = "topic1, topic2")
            }
        }

        val registry = ToolRegistry(listOf(trustedMcpTool, untrustedMcpTool, untrustedCustomTool))

        var step = 0
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = {
                    when (step++) {
                        0 -> listOf(
                            FakeStreamChunk.ToolCall(
                                toolName = "mcp__docs__list_topics",
                                arguments = buildJsonObject { }
                            )
                        )
                        1 -> listOf(
                            FakeStreamChunk.ToolCall(
                                toolName = "mcp__docs__fetch_page",
                                arguments = buildJsonObject { put("slug", "intro") }
                            )
                        )
                        2 -> listOf(
                            FakeStreamChunk.ToolCall(
                                toolName = "custom__deploy_check",
                                arguments = buildJsonObject { }
                            )
                        )
                        else -> listOf(FakeStreamChunk.Answer("Done."))
                    }
                }
            )
        )
        loadEngine(engine)

        val loop = AgentLoopController(engine = engine, toolRegistry = registry)
        var latestTraces: List<ToolCallTrace> = emptyList()
        var pendingCallId: String? = null
        val deferred = async {
            loop.runTurn(
                userPrompt = "Check docs and deploy",
                hitlModeProvider = { HitlApprovalMode.AUTO_READ_GATE_MUTATING },
                callbacks = object : AgentTurnCallbacks {
                    override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                        latestTraces = toolCalls
                        pendingCallId = pendingApprovalCallId
                    }
                }
            )
        }

        // Step 0 auto-approves trustedMcpTool (riskTierOverride = READ_ONLY), then step 1 pauses at untrustedMcpTool
        advanceUntilIdle()
        assertEquals(2, latestTraces.size)
        assertEquals(ToolRiskTier.READ_ONLY, latestTraces[0].riskTier)
        assertEquals(ToolApprovalState.AUTO_APPROVED, latestTraces[0].approvalState)
        assertEquals(ToolCallStatus.SUCCEEDED, latestTraces[0].status)

        val mcpPendingId = assertNotNull(pendingCallId)
        assertEquals(ToolRiskTier.MCP_EXTERNAL, latestTraces[1].riskTier)
        assertEquals(ToolCallStatus.PENDING_APPROVAL, latestTraces[1].status)
        assertFalse("mcp__docs__fetch_page" in executedTools)

        // Approve MCP tool -> step 2 pauses at untrustedCustomTool
        assertTrue(loop.approveToolCall(mcpPendingId))
        advanceUntilIdle()

        assertEquals(3, latestTraces.size)
        assertEquals(ToolApprovalState.APPROVED, latestTraces[1].approvalState)
        assertEquals(ToolCallStatus.SUCCEEDED, latestTraces[1].status)

        val customPendingId = assertNotNull(pendingCallId)
        assertEquals(ToolRiskTier.CUSTOM_TOOL, latestTraces[2].riskTier)
        assertEquals(ToolCallStatus.PENDING_APPROVAL, latestTraces[2].status)

        // Reject custom tool
        assertTrue(loop.rejectToolCall(customPendingId))
        val result = deferred.await()

        assertEquals("Done.", result.finalText)
        assertEquals(listOf("mcp__docs__list_topics", "mcp__docs__fetch_page"), executedTools)
        assertEquals(ToolApprovalState.REJECTED, result.toolCalls[2].approvalState)
        assertEquals(ToolCallStatus.REJECTED, result.toolCalls[2].status)
        assertEquals(AgentLoopController.USER_REJECTED_ERROR_CODE, result.toolCalls[2].errorCode)
    }
}
