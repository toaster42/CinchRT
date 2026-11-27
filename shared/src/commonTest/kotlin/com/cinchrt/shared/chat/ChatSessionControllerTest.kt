package com.cinchrt.shared.chat

import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
        engine.failBackend(HardwareBackend.NPU, "NPU_OFFLINE", "NPU delegate disabled")
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 1000L })

        val result = controller.loadModel(loadRequest())

        assertTrue(result.isSuccess)
        assertEquals(HardwareBackend.GPU, result.getOrThrow())
        val state = controller.uiState.value
        assertEquals("qwen-2.5-coder-3b-int4", state.loadedModelId)
        assertEquals(HardwareBackend.GPU, state.activeBackend)
        assertEquals(1, state.fallbackHistory.size)
        assertEquals(HardwareBackend.NPU, state.fallbackHistory.single().backend)
        assertEquals("NPU_OFFLINE", state.fallbackHistory.single().errorCode)
        assertNull(state.errorMessage)
        assertFalse(state.isLoadingModel)

        engine.failBackend(HardwareBackend.GPU, "GPU_ERR", "GPU out of shaders")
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
                peakMemoryByBackend = mapOf(HardwareBackend.GPU to 2850L)
            )
        )
        engine.failBackend(HardwareBackend.NPU, "NPU_UNSUPPORTED", "No NPU")

        var clock = 10_000L
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { clock++ })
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
        assertEquals(HardwareBackend.GPU, telemetry.activeBackend)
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
        val controller = ChatSessionController(engine = engine, scope = this, clockMs = { 5000L })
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
}
