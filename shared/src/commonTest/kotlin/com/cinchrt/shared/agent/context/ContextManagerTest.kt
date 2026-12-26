package com.cinchrt.shared.agent.context

import com.cinchrt.shared.agent.AgentLoopController
import com.cinchrt.shared.benchmark.AgentStrategy
import com.cinchrt.shared.benchmark.StopCode
import com.cinchrt.shared.benchmark.TokenProvenance
import com.cinchrt.shared.engine.ContextCapabilities
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.GenerationControl
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContextManagerTest {
    private val request = EngineLoadRequest("fixture", "fake", "cache", BackendPolicy.Strict(HardwareBackend.CPU))

    @Test
    fun onlyLoadedProfileCanAuthorizeADispatch() = runTest {
        val prompts = mutableListOf<String>()
        val engine = FakeInferenceEngine(FakeInferenceConfig(promptMatcher = {
            prompts.add(it)
            listOf("done")
        }))
        val loop = AgentLoopController(engine, ToolRegistry(emptyList()), strategy = AgentStrategy.Bounded)
        assertNull(engine.contextCapabilities)
        assertEquals(StopCode.UNSUPPORTED_CAPACITY, loop.runTurn("ping").stopReason.code)
        engine.failBackend(HardwareBackend.GPU)
        assertTrue(engine.load(request.copy(backendPolicy = BackendPolicy.Strict(HardwareBackend.GPU))).isFailure)
        assertNull(engine.contextCapabilities)
        engine.load(request.copy(backendPolicy = BackendPolicy.Auto())).getOrThrow()
        val old = assertNotNull(engine.contextCapabilities)
        assertEquals("NPU", old.inferenceBackendId)
        assertEquals("fake", old.runtimeId)
        assertNull(old.contextWindowVerified)
        engine.load(request.copy(modelId = "other", maxTokens = 4096)).getOrThrow()
        assertEquals("other", engine.contextCapabilities?.modelId)
        val stale = engine.generateStream("unsafe", GenerationConfig(plannedContext = old)).single()
        assertEquals("CONTEXT_CHANGED", assertIs<TokenStreamEvent.Failed>(stale).errorCode)
        val overflow = loop.runTurn("é".repeat(1500))
        assertEquals(StopCode.INPUT_TOO_LARGE, overflow.stopReason.code)
        assertTrue(assertNotNull(overflow.failedErrorMessage).contains("Shorten"))
        assertTrue(prompts.isEmpty())
        for (window in listOf(2048, 4096, 8192)) {
            engine.load(request.copy(maxTokens = window)).getOrThrow()
            val result = loop.runTurn("ping", listOf("x".repeat(9000) to "old"))
            assertEquals(StopCode.FINAL_ANSWER, result.stopReason.code)
            assertTrue(prompts.last().encodeToByteArray().size <= window - 1280)
            assertTrue(prompts.last().contains("User Request:\nping"))
        }
        assertEquals(3, prompts.size)
        engine.unload()
        assertNull(engine.contextCapabilities)
    }

    @Test
    fun pageFitsBesidePinnedDiagnosticOnSmallWindow() = runTest {
        val command = object : AgentTool {
            override val name = "run_command"
            override val description = "run fixture"
            override suspend fun execute(arguments: JsonObject) =
                ToolExecutionResult(name, false, "error: decisive\n" + "é".repeat(3700))
        }
        val prompts = mutableListOf<String>()
        val engine = FakeInferenceEngine(FakeInferenceConfig(chunkMatcher = {
            prompts.add(it)
            when (prompts.size) {
                1 -> listOf(FakeStreamChunk.ToolCall(command.name, JsonObject(emptyMap())))
                2 -> listOf(FakeStreamChunk.ToolCall("read_trace", buildJsonObject {
                    put("id", "T1")
                    put("startLine", 2)
                }))
                else -> listOf(FakeStreamChunk.Answer("done"))
            }
        }))
        engine.load(request.copy(maxTokens = 4096)).getOrThrow()
        val result = AgentLoopController(engine, ToolRegistry(listOf(command)), strategy = AgentStrategy.Bounded)
            .runTurn("inspect", hitlModeProvider = { com.cinchrt.shared.agent.HitlApprovalMode.SESSION_TRUST })
        assertEquals(StopCode.FINAL_ANSWER, result.stopReason.code)
        assertEquals(3, prompts.size)
        assertTrue(prompts.all { it.encodeToByteArray().size <= 2816 })
        assertTrue(prompts.last().contains("error: decisive"))
        assertTrue(prompts.last().contains("ééé"))
        assertTrue(prompts.last().contains("\"next\":\""))
        engine.unload()
    }

    @Test
    fun recountsWholeSchemasAndReservesThinkingOnce() {
        fun tool(id: String, size: Int) = object : AgentTool {
            override val name = id
            override val description = "tool"
            override val parameterSchemaSummary = "start" + "x".repeat(size) + "end"
            override suspend fun execute(arguments: JsonObject) = error("never called")
        }
        val settings = GenerationConfig()
        val rejection = "Tool patch (success=false, errorCode=USER_REJECTED):\nDenied"
        val counted = mutableListOf<String>()
        fun plan(control: GenerationControl, size: Int): ContextPlan {
            val profile = ContextCapabilities(
                modelId = "model", runtimeId = "fixture", inferenceBackendId = "CPU",
                contextWindowRequested = 8192, contextWindowVerified = 4096,
                templateOverheadTokens = 128, generationControl = control,
                countingMethod = TokenProvenance.MEASURED, countTokens = { counted.add(it); it.length }
            )
            return ContextManager.plan(
                profile, settings, "use required", listOf("history" to "y".repeat(4000)),
                listOf(rejection, "observed", "observed"),
                listOf(tool("optional", 3000), tool("required", size)), true, "constraint"
            )
        }
        for (control in listOf(GenerationControl.COMBINED, GenerationControl.SEPARATE)) {
            val ready = assertIs<ContextPlan.Ready>(plan(control, 400))
            assertEquals(2816, ready.inputAllowance)
            assertEquals(1024, ready.generationReserve)
            assertEquals(if (control == GenerationControl.COMBINED) 1024 else 512, ready.config.maxOutputTokens)
            assertEquals(512, ready.config.thinkingTokenBudget)
            assertEquals(TokenProvenance.MEASURED, ready.provenance)
            assertEquals(counted.last(), ready.prompt)
            assertEquals(ready.prompt.length, ready.inputTokens)
            assertTrue(ready.prompt.contains("start" + "x".repeat(400) + "end"))
            assertTrue(ready.prompt.contains(rejection))
            assertTrue(ready.prompt.contains("constraint"))
            assertFalse(ready.prompt.contains("optional"))
            assertFalse(ready.prompt.contains("history"))
        }
        assertEquals(GenerationConfig(), settings)
        assertEquals(StopCode.INPUT_TOO_LARGE, assertIs<ContextPlan.Stop>(
            plan(GenerationControl.COMBINED, 3000)).code)
        assertEquals(StopCode.UNSUPPORTED_CAPACITY, assertIs<ContextPlan.Stop>(
            plan(GenerationControl.UNVERIFIED, 400)).code)
    }
}
