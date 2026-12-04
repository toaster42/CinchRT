package com.cinchrt.shared.chat

import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.ToolApprovalState
import com.cinchrt.shared.agent.ToolCallStatus
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.CoreCodingTools
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionControllerTest {

    private fun loadRequest(
        modelId: String = "qwen-2.5-coder-3b-int4",
        policy: BackendPolicy = BackendPolicy.Auto()
    ): EngineLoadRequest = EngineLoadRequest(
        modelId = modelId,
        modelPath = "/models/$modelId.litertlm",
        cacheDir = "/cache",
        backendPolicy = policy
    )

    @Test
    fun loadModelRecordsFallbackHistoryAndErrorStates() = runTest {
        val engine = FakeInferenceEngine()
        engine.failBackend(HardwareBackend.GPU, "GPU_OFFLINE", "GPU delegate disabled")
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 1000L })

        val result = controller.loadModel(loadRequest())

        assertTrue(result.isSuccess)
        assertEquals(HardwareBackend.NPU, result.getOrThrow())
        val state = controller.uiState.value
        assertEquals("qwen-2.5-coder-3b-int4", state.loadedModelId)
        assertEquals(HardwareBackend.NPU, state.activeBackend)
        assertEquals(1, state.fallbackHistory.size)
        assertEquals(HardwareBackend.GPU, state.fallbackHistory.single().backend)
        assertEquals("GPU_OFFLINE", state.fallbackHistory.single().errorCode)
        assertNull(state.errorMessage)
        assertFalse(state.isLoadingModel)

        engine.failBackend(HardwareBackend.NPU, "NPU_ERR", "NPU delegate unavailable")
        engine.failBackend(HardwareBackend.CPU, "CPU_ERR", "Bad model header")
        val failureResult = controller.loadModel(loadRequest(modelId = "broken-model"))

        assertTrue(failureResult.isFailure)
        val failedState = controller.uiState.value
        assertNull(failedState.loadedModelId)
        assertNull(failedState.activeBackend)
        assertEquals(3, failedState.fallbackHistory.size)
        assertNotNull(failedState.errorMessage)
        assertFalse(failedState.isLoadingModel)
    }

    @Test
    fun streamsTokensIncrementallyAndPersistsTelemetryOnCompletion() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf("Explain binary search" to listOf("Binary", " search", " halves.")),
                ttftMs = 50L,
                perTokenDelayMs = 25L,
                prefillTokensOverride = 10,
                peakMemoryByBackend = mapOf(HardwareBackend.NPU to 2850L)
            )
        )
        engine.failBackend(HardwareBackend.GPU, "GPU_UNSUPPORTED", "No GPU")

        var clock = 10_000L
        val controller = ChatSessionController(
            engine = engine,
            scope = this,
            clockMs = { clock++ },
            tokenBatchIntervalMs = 0L
        )
        assertTrue(controller.loadModel(loadRequest()).isSuccess)

        val job = controller.sendMessage("Explain binary search")
        assertNotNull(job)

        // Initial turns created before virtual time advances
        assertTrue(controller.uiState.value.isGenerating)
        assertEquals(2, controller.uiState.value.messages.size)
        assertEquals(ChatRole.USER, controller.uiState.value.messages[0].role)
        assertEquals("Explain binary search", controller.uiState.value.messages[0].text)
        assertEquals(ChatRole.ASSISTANT, controller.uiState.value.messages[1].role)
        assertEquals("", controller.uiState.value.messages[1].text)
        assertTrue(controller.uiState.value.messages[1].isStreaming)

        // First token arrives at 50ms
        advanceTimeBy(55L)
        runCurrent()
        assertEquals("Binary", controller.uiState.value.messages[1].text)
        assertTrue(controller.uiState.value.messages[1].isStreaming)

        // Second token arrives at 75ms
        advanceTimeBy(25L)
        runCurrent()
        assertEquals("Binary search", controller.uiState.value.messages[1].text)
        assertTrue(controller.uiState.value.messages[1].isStreaming)

        // Final token + Completed arrives at 100ms
        advanceUntilIdle()
        val finalState = controller.uiState.value
        assertFalse(finalState.isGenerating)
        assertNull(finalState.errorMessage)

        val assistantTurn = finalState.messages[1]
        assertEquals("Binary search halves.", assistantTurn.text)
        assertFalse(assistantTurn.isStreaming)
        assertFalse(assistantTurn.wasCancelled)

        val telemetry = assertNotNull(assistantTurn.telemetry)
        assertEquals(telemetry, finalState.latestTelemetry)
        assertEquals(HardwareBackend.NPU, telemetry.activeBackend)
        assertEquals(1, telemetry.fallbackHistory.size)
        assertEquals(50L, telemetry.ttftMs)
        assertEquals(200.0, telemetry.prefillTokensPerSec)
        assertEquals(3, telemetry.decodeTokens)
        assertEquals(60.0, telemetry.decodeTokensPerSec)
        assertEquals(2850L, telemetry.peakMemoryMb)
    }

    @Test
    fun stopGenerationCancelsJobAndPreservesPartialText() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf(
                    "Generate long function" to listOf("fun ", "compute(", "x: Int", "): Int", " = x * 2")
                ),
                ttftMs = 20L,
                perTokenDelayMs = 20L
            )
        )
        val controller = ChatSessionController(
            engine = engine,
            scope = this,
            clockMs = { 5000L },
            tokenBatchIntervalMs = 0L
        )
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        controller.sendMessage("Generate long function")
        advanceTimeBy(45L) // Token 0 (20ms) and Token 1 (40ms) delivered, before Token 2 (60ms)
        runCurrent()

        assertEquals("fun compute(", controller.uiState.value.messages.last().text)
        assertTrue(controller.uiState.value.isGenerating)

        controller.stopGeneration()

        val immediateState = controller.uiState.value
        assertFalse(immediateState.isGenerating)
        val stoppedTurn = immediateState.messages.last()
        assertFalse(stoppedTurn.isStreaming)
        assertTrue(stoppedTurn.wasCancelled)
        assertEquals("fun compute(", stoppedTurn.text)
        assertNull(stoppedTurn.telemetry)

        advanceUntilIdle()
        val settledState = controller.uiState.value
        assertFalse(settledState.isGenerating)
        assertEquals("fun compute(", settledState.messages.last().text)
        assertTrue(settledState.messages.last().wasCancelled)
        assertEquals(1, engine.factory.createdEngines.single().cancelledStreams)
    }

    @Test
    fun generationFailureSurfacesErrorAndPreservesPartialTokens() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf("oom prompt" to listOf("part1", "part2", "part3")),
                ttftMs = 10L,
                perTokenDelayMs = 10L,
                oomOnGenerationAfterTokens = 2
            )
        )
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 1000L })
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        controller.sendMessage("oom prompt")
        advanceUntilIdle()

        val state = controller.uiState.value
        assertFalse(state.isGenerating)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("out-of-memory", ignoreCase = true))

        val assistantTurn = state.messages.last()
        assertEquals("part1part2", assistantTurn.text)
        assertFalse(assistantTurn.isStreaming)
        assertFalse(assistantTurn.wasCancelled)
        assertNull(assistantTurn.telemetry)
    }

    @Test
    fun updateGenerationConfigAndClearMessagesWorkAsExpected() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf("count" to listOf("1", "2", "3", "4")),
                ttftMs = 10L,
                perTokenDelayMs = 10L
            )
        )
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 2000L })
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        val updatedConfig = GenerationConfig(maxOutputTokens = 2, temperature = 0.7f, topK = 20)
        controller.updateGenerationConfig(updatedConfig)
        assertEquals(updatedConfig, controller.uiState.value.generationConfig)

        controller.sendMessage("count")
        advanceUntilIdle()

        assertEquals("12", controller.uiState.value.messages.last().text)
        assertNotNull(controller.uiState.value.latestTelemetry)

        controller.clearMessages()
        assertTrue(controller.uiState.value.messages.isEmpty())
        assertNull(controller.uiState.value.latestTelemetry)
        assertNull(controller.uiState.value.errorMessage)
        assertFalse(controller.uiState.value.isGenerating)
    }

    @Test
    fun firstTokenFlushesImmediatelyAndRapidBurstIsBatched() = runTest {
        assertEquals(50L, ChatSessionController.DEFAULT_TOKEN_BATCH_INTERVAL_MS)

        val burstTokens = (1..12).map { index -> "tok$index " }
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf("burst prompt" to burstTokens),
                ttftMs = 10L,
                perTokenDelayMs = 5L,
                prefillTokensOverride = 8
            )
        )
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 5000L })
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        val observedAssistantTexts = mutableListOf<String>()
        val collectorJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.uiState.collect { state ->
                val lastTurn = state.messages.lastOrNull()
                if (lastTurn?.role == ChatRole.ASSISTANT) {
                    observedAssistantTexts.add(lastTurn.text)
                }
            }
        }

        controller.sendMessage("burst prompt")

        // First token arrives at 10ms and must flush immediately without waiting for the 50ms window
        advanceTimeBy(10L)
        runCurrent()
        assertEquals("tok1 ", controller.uiState.value.messages.last().text)
        assertTrue(controller.uiState.value.messages.last().isStreaming)

        advanceUntilIdle()
        collectorJob.cancel()

        val finalState = controller.uiState.value
        assertFalse(finalState.isGenerating)
        val assistantTurn = finalState.messages.last()
        assertEquals(burstTokens.joinToString(""), assistantTurn.text)
        assertFalse(assistantTurn.isStreaming)
        assertFalse(assistantTurn.wasCancelled)

        val telemetry = assertNotNull(assistantTurn.telemetry)
        assertEquals(10L, telemetry.ttftMs)
        assertEquals(12, telemetry.decodeTokens)
        assertTrue(telemetry.decodeTokensPerSec > 0.0)

        // Initial empty turn + first token + ~1 batch flush + Completed << 13 unbatched updates
        val nonEmptyEmissions = observedAssistantTexts.filter { it.isNotEmpty() }
        assertEquals("tok1 ", nonEmptyEmissions.first())
        assertTrue(
            nonEmptyEmissions.size < burstTokens.size,
            "Expected batched emissions (< ${burstTokens.size}), got ${nonEmptyEmissions.size}: $nonEmptyEmissions"
        )
    }

    @Test
    fun bufferedTokensFlushAfterBatchIntervalDuringStreamPause() = runTest {
        val pausedEngine = object : InferenceEngine {
            override val activeBackend: HardwareBackend = HardwareBackend.GPU
            override val fallbackHistory: List<FallbackAttempt> = emptyList()

            override suspend fun load(request: EngineLoadRequest): Result<HardwareBackend> =
                Result.success(HardwareBackend.GPU)

            override fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent> = flow {
                delay(10L)
                emit(TokenStreamEvent.Token(text = "Hello", elapsedMs = 10L))
                delay(10L)
                emit(TokenStreamEvent.Token(text = " world", elapsedMs = 20L))
                delay(200L)
                emit(TokenStreamEvent.Token(text = "!", elapsedMs = 220L))
                emit(
                    TokenStreamEvent.Completed(
                        fullText = "Hello world!",
                        telemetry = GenerationTelemetry(
                            activeBackend = HardwareBackend.GPU,
                            fallbackHistory = emptyList(),
                            ttftMs = 10L,
                            prefillTokens = 2,
                            prefillTokensPerSec = 200.0,
                            decodeTokens = 3,
                            decodeTokensPerSec = 14.2,
                            totalLatencyMs = 220L,
                            peakMemoryMb = 1024L
                        )
                    )
                )
            }

            override suspend fun unload() = Unit
        }

        // Fixed clockMs verifies batch flush relies on coroutine delay rather than wall-clock diffs
        val controller = ChatSessionController(engine = pausedEngine, scope = this, clockMs = { 5000L })
        assertTrue(controller.loadModel(loadRequest()).isSuccess)

        controller.sendMessage("pause test")

        // 10ms: Token 0 flushes immediately
        advanceTimeBy(10L)
        runCurrent()
        assertEquals("Hello", controller.uiState.value.messages.last().text)

        // 25ms: Token 1 emitted at 20ms, still inside 50ms batch window (until 70ms)
        advanceTimeBy(15L)
        runCurrent()
        assertEquals("Hello", controller.uiState.value.messages.last().text)
        assertTrue(controller.uiState.value.messages.last().isStreaming)

        // 75ms: 50ms batch timer has elapsed during the 200ms pause; Token 1 is flushed automatically
        advanceTimeBy(50L)
        runCurrent()
        assertEquals("Hello world", controller.uiState.value.messages.last().text)
        assertTrue(controller.uiState.value.messages.last().isStreaming)

        advanceUntilIdle()
        val finalState = controller.uiState.value
        assertFalse(finalState.isGenerating)
        assertEquals("Hello world!", finalState.messages.last().text)
        assertFalse(finalState.messages.last().isStreaming)
    }

    @Test
    fun stopGenerationSynchronouslyFlushesBufferedTokensWithZeroDrop() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf("stop mid batch" to listOf("alpha", " beta", " gamma", " delta")),
                ttftMs = 10L,
                perTokenDelayMs = 10L
            )
        )
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 5000L })
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        controller.sendMessage("stop mid batch")

        // Token 0 at 10ms (flushed), Token 1 at 20ms (buffered inside 50ms batch window)
        advanceTimeBy(25L)
        runCurrent()
        assertEquals("alpha", controller.uiState.value.messages.last().text)
        assertTrue(controller.uiState.value.isGenerating)

        // Stop mid-batch and verify immediate synchronous flush BEFORE advanceUntilIdle()
        controller.stopGeneration()

        val immediateState = controller.uiState.value
        assertFalse(immediateState.isGenerating)
        val stoppedTurn = immediateState.messages.last()
        assertEquals("alpha beta", stoppedTurn.text)
        assertFalse(stoppedTurn.isStreaming)
        assertTrue(stoppedTurn.wasCancelled)

        advanceUntilIdle()
        val settledState = controller.uiState.value
        assertFalse(settledState.isGenerating)
        assertEquals("alpha beta", settledState.messages.last().text)
        assertFalse(settledState.messages.last().isStreaming)
        assertTrue(settledState.messages.last().wasCancelled)
        assertEquals(1, engine.factory.createdEngines.single().cancelledStreams)
    }

    @Test
    fun failureFlushesBufferedTokensBeforeRecordingError() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf("oom mid batch" to listOf("one", " two", " three", " four")),
                ttftMs = 10L,
                perTokenDelayMs = 10L,
                oomOnGenerationAfterTokens = 3
            )
        )
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 1000L })
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        controller.sendMessage("oom mid batch")

        // At 25ms, Token 0 ("one") flushed and Token 1 (" two") is buffered
        advanceTimeBy(25L)
        runCurrent()
        assertEquals("one", controller.uiState.value.messages.last().text)

        // At 30ms, Token 2 (" three") + OOM Failed arrive before the 50ms batch window expires
        advanceUntilIdle()

        val state = controller.uiState.value
        assertFalse(state.isGenerating)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("out-of-memory", ignoreCase = true))

        val assistantTurn = state.messages.last()
        assertEquals("one two three", assistantTurn.text)
        assertFalse(assistantTurn.isStreaming)
        assertFalse(assistantTurn.wasCancelled)
        assertNull(assistantTurn.telemetry)
    }

    private class InMemoryChatWorkspaceFs(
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
                    WorkspaceFileEntry(relativePath = path, isDirectory = false, sizeBytes = bytes.size.toLong())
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

    private class NoOpChatCommandExecutor : CommandExecutor {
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

    @Test
    fun standardModeStreamsNativeThinkingTokensAndInlineThinkTagsSeparatelyFromAnswer() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedChunks = mapOf(
                    "native thought" to listOf(
                        FakeStreamChunk.Thinking("Check invariant 1."),
                        FakeStreamChunk.Thinking(" Check invariant 2."),
                        FakeStreamChunk.Answer("Final "),
                        FakeStreamChunk.Answer("answer.")
                    ),
                    "inline think" to listOf(
                        FakeStreamChunk.Answer("<th"),
                        FakeStreamChunk.Answer("ink>Plan step"),
                        FakeStreamChunk.Answer("s</th"),
                        FakeStreamChunk.Answer("ink>Clean output.")
                    )
                ),
                ttftMs = 15L,
                perTokenDelayMs = 10L
            )
        )
        val controller = ChatSessionController(
            engine = engine,
            scope = this,
            clockMs = { 5000L },
            tokenBatchIntervalMs = 0L
        )
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        // 1) Native ThinkingToken stream
        controller.sendMessage("native thought")
        advanceTimeBy(16L)
        runCurrent()
        val midTurn = controller.uiState.value.messages.last()
        assertTrue(midTurn.isThinking)
        assertEquals("Check invariant 1.", midTurn.thinkingText)
        assertEquals("", midTurn.text)

        advanceUntilIdle()
        val nativeDone = controller.uiState.value.messages.last()
        assertFalse(nativeDone.isThinking)
        assertEquals("Check invariant 1. Check invariant 2.", nativeDone.thinkingText)
        assertTrue(nativeDone.thinkingDurationMs > 0L)
        assertEquals("Final answer.", nativeDone.text)

        // 2) Inline <think>...</think> split across partial tag boundaries
        controller.sendMessage("inline think")
        advanceUntilIdle()
        val inlineDone = controller.uiState.value.messages.last()
        assertFalse(inlineDone.isThinking)
        assertEquals("Plan steps", inlineDone.thinkingText)
        assertEquals("Clean output.", inlineDone.text)
    }

    @Test
    fun agentModeExecutesMultiStepReadAndHitlApproveAndRejectFlows() = runTest {
        val fs = InMemoryChatWorkspaceFs(mapOf("App.kt" to "val count = 1\n"))
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpChatCommandExecutor()
        )
        var step = 0
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = { _ ->
                    when (step++) {
                        0 -> listOf(
                            FakeStreamChunk.Thinking("Reading App.kt"),
                            FakeStreamChunk.ToolCall(
                                toolName = "read_file",
                                arguments = buildJsonObject { put("path", "App.kt") }
                            )
                        )
                        1 -> listOf(
                            FakeStreamChunk.Answer(
                                """{"tool": "apply_patch", "arguments": {"path": "App.kt", "patch": "@@ -1 +1 @@\n-val count = 1\n+val count = 2\n"}}"""
                            )
                        )
                        2 -> listOf(FakeStreamChunk.Answer("Updated count to 2."))
                        3 -> listOf(
                            FakeStreamChunk.ToolCall(
                                toolName = "apply_patch",
                                arguments = buildJsonObject {
                                    put("path", "App.kt")
                                    put("patch", "@@ -1 +1 @@\n-val count = 2\n+val count = 99\n")
                                }
                            )
                        )
                        else -> listOf(FakeStreamChunk.Answer("Left count at 2 after rejection."))
                    }
                },
                ttftMs = 10L,
                perTokenDelayMs = 5L
            )
        )

        var clock = 10_000L
        val controller = ChatSessionController(
            engine = engine,
            scope = this,
            clockMs = { clock += 10L; clock },
            tokenBatchIntervalMs = 0L,
            toolRegistryProvider = { registry }
        )
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)
        controller.setAgentMode(true)
        controller.setHitlApprovalMode(HitlApprovalMode.AUTO_READ_GATE_MUTATING)
        assertTrue(controller.uiState.value.agentModeEnabled)
        assertEquals(HitlApprovalMode.AUTO_READ_GATE_MUTATING, controller.uiState.value.hitlApprovalMode)

        // Turn 1: read_file auto-runs -> apply_patch pauses for approval -> Approve
        controller.sendMessage("Increment count")
        advanceUntilIdle()

        val pendingCallId = assertNotNull(controller.uiState.value.pendingApprovalCallId)
        assertTrue(controller.uiState.value.isGenerating)
        assertEquals(0, fs.writeCount)

        controller.approveToolCall(pendingCallId)
        advanceUntilIdle()

        assertFalse(controller.uiState.value.isGenerating)
        assertNull(controller.uiState.value.pendingApprovalCallId)
        assertEquals("val count = 2\n", fs.readText("App.kt"))
        assertEquals(1, fs.writeCount)
        val turn1 = controller.uiState.value.messages.last()
        assertEquals("Updated count to 2.", turn1.text)
        assertEquals("Reading App.kt", turn1.thinkingText)
        assertEquals(2, turn1.toolCalls.size)
        assertEquals(ToolApprovalState.AUTO_APPROVED, turn1.toolCalls[0].approvalState)
        assertEquals(ToolApprovalState.APPROVED, turn1.toolCalls[1].approvalState)
        assertEquals(ToolCallStatus.SUCCEEDED, turn1.toolCalls[1].status)

        // Turn 2: apply_patch pauses for approval -> Reject leaves disk untouched
        controller.sendMessage("Change count to 99")
        advanceUntilIdle()

        val rejectCallId = assertNotNull(controller.uiState.value.pendingApprovalCallId)
        controller.rejectToolCall(rejectCallId)
        advanceUntilIdle()

        assertFalse(controller.uiState.value.isGenerating)
        assertNull(controller.uiState.value.pendingApprovalCallId)
        assertEquals("val count = 2\n", fs.readText("App.kt"))
        assertEquals(1, fs.writeCount)
        val turn2 = controller.uiState.value.messages.last()
        assertEquals("Left count at 2 after rejection.", turn2.text)
        assertEquals(ToolApprovalState.REJECTED, turn2.toolCalls.single().approvalState)
        assertEquals(ToolCallStatus.REJECTED, turn2.toolCalls.single().status)
        assertEquals("USER_REJECTED", turn2.toolCalls.single().errorCode)
    }

    @Test
    fun stopGenerationMidHitlWaitCancelsPendingApprovalCleanly() = runTest {
        val fs = InMemoryChatWorkspaceFs(mapOf("App.kt" to "val x = 1\n"))
        val registry = CoreCodingTools.createRegistry(
            fileSystem = fs,
            commandExecutor = NoOpChatCommandExecutor()
        )
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = {
                    listOf(
                        FakeStreamChunk.Thinking("Preparing patch"),
                        FakeStreamChunk.ToolCall(
                            toolName = "apply_patch",
                            arguments = buildJsonObject {
                                put("path", "App.kt")
                                put("patch", "@@ -1 +1 @@\n-val x = 1\n+val x = 2\n")
                            }
                        )
                    )
                },
                ttftMs = 10L,
                perTokenDelayMs = 5L
            )
        )
        val controller = ChatSessionController(
            engine = engine,
            scope = this,
            clockMs = { 5000L },
            tokenBatchIntervalMs = 0L,
            toolRegistryProvider = { registry }
        )
        assertTrue(controller.loadModel(loadRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)
        controller.setAgentMode(true)

        controller.sendMessage("Patch App.kt")
        advanceUntilIdle()

        assertNotNull(controller.uiState.value.pendingApprovalCallId)
        assertTrue(controller.uiState.value.isGenerating)

        controller.stopGeneration()

        val immediate = controller.uiState.value
        assertFalse(immediate.isGenerating)
        assertNull(immediate.pendingApprovalCallId)
        val stoppedTurn = immediate.messages.last()
        assertFalse(stoppedTurn.isStreaming)
        assertFalse(stoppedTurn.isThinking)
        assertTrue(stoppedTurn.wasCancelled)
        assertEquals(ToolApprovalState.CANCELLED, stoppedTurn.toolCalls.single().approvalState)
        assertEquals(ToolCallStatus.CANCELLED, stoppedTurn.toolCalls.single().status)

        advanceUntilIdle()
        val settled = controller.uiState.value
        assertFalse(settled.isGenerating)
        assertNull(settled.pendingApprovalCallId)
        assertEquals(0, fs.writeCount)
        assertEquals("val x = 1\n", fs.readText("App.kt"))
    }
}
