package com.cinchrt.shared.agent

import com.cinchrt.shared.benchmark.AgentStrategy
import com.cinchrt.shared.benchmark.BudgetDimension
import com.cinchrt.shared.benchmark.StopCode
import com.cinchrt.shared.benchmark.StopReason
import com.cinchrt.shared.benchmark.TokenProvenance
import com.cinchrt.shared.benchmark.TurnLimits
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TurnBudgetTest {
    private val request = EngineLoadRequest("fixture", "fake", "cache", BackendPolicy.Strict(HardwareBackend.CPU))
    private val read = FakeStreamChunk.ToolCall("read_file", JsonObject(emptyMap()))
    private val retrieve = FakeStreamChunk.ToolCall("read_trace", buildJsonObject { put("id", "T1") })
    private var runs = 0
    private var latency = 0L
    private val registry = ToolRegistry(listOf(object : AgentTool {
        override val name = "read_file"
        override val description = "Read fixture"
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            delay(latency)
            runs++
            return ToolExecutionResult(name, true, "ok")
        }
    }))

    private fun engine(batch: List<FakeStreamChunk>): FakeInferenceEngine {
        var step = 0
        return FakeInferenceEngine(FakeInferenceConfig(prefillTokensOverride = 17, chunkMatcher = {
            if (step++ == 0) batch else listOf(FakeStreamChunk.Answer("done"))
        }))
    }

    private suspend fun run(limits: TurnLimits, vararg calls: FakeStreamChunk): AgentLoopResult {
        val engine = engine(calls.toList())
        engine.load(request).getOrThrow()
        return AgentLoopController(engine, registry, strategy = AgentStrategy.Bounded, limits = limits)
            .runTurn("inspect")
    }

    @Test
    fun checksEveryBatchMemberAndReservesFinalGeneration() = runTest {
        val partial = run(TurnLimits(maxExternalActions = 1), read, read)
        assertEquals(1, partial.usage.generations)
        assertEquals(1, runs)
        assertEquals(1, partial.usage.externalActions)
        assertEquals(StopReason(StopCode.BUDGET_EXHAUSTED, BudgetDimension.EXTERNAL_ACTIONS), partial.stopReason)
        assertEquals(BudgetDimension.ROUNDS, run(TurnLimits(maxRounds = 0), read).stopReason.dimension)
        assertEquals(BudgetDimension.GENERATIONS, run(TurnLimits(maxGenerations = 1), read).stopReason.dimension)
        assertEquals(1, runs)
        val final = run(TurnLimits(maxRounds = 1, maxExternalActions = 1, maxGenerations = 2), read)
        assertEquals(StopCode.FINAL_ANSWER, final.stopReason.code)
        assertEquals(2, final.usage.generations)
        assertEquals(1, final.usage.rounds)
        assertEquals(34L, final.usage.prefillTokens)
        assertEquals(TokenProvenance.ESTIMATED, final.usage.prefillProvenance)
        assertEquals(17, final.telemetry?.prefillTokens)
    }

    @Test
    fun chargesRepeatedAndInvalidPagesSeparatelyFromActions() = runTest {
        val result = run(TurnLimits(maxRetrievals = 3), read, retrieve, retrieve,
            FakeStreamChunk.ToolCall("read_trace", buildJsonObject { put("id", "T99") }), retrieve)
        assertEquals(1, result.usage.generations)
        assertEquals(1, result.usage.externalActions)
        assertEquals(3, result.usage.retrievals)
        assertEquals(1, result.usage.duplicatePages)
        assertEquals(BudgetDimension.RETRIEVALS, result.stopReason.dimension)
        assertEquals(ToolCallStatus.FAILED, result.toolCalls.last().status)
    }

    @Test
    fun missingTelemetryRetainsReservationAndNeverFabricatesTotals() = runTest {
        val denied = run(TurnLimits(maxCumulativeTokens = 1), read)
        assertEquals(0, denied.usage.generations)
        assertEquals(BudgetDimension.CUMULATIVE_TOKENS, denied.stopReason.dimension)
        val fake = engine(listOf(read))
        fake.load(request).getOrThrow()
        var dispatches = 0
        val missing = object : InferenceEngine by fake {
            override fun generateStream(prompt: String, config: GenerationConfig) =
                fake.generateStream(prompt, config).filterNot { it is TokenStreamEvent.Completed }
                    .also { dispatches++ }
        }
        val result = AgentLoopController(missing, registry, strategy = AgentStrategy.Bounded,
            limits = TurnLimits(maxCumulativeTokens = 3000)).runTurn("inspect")
        assertEquals(1, result.usage.generations)
        assertEquals(1, dispatches)
        assertNull(result.usage.prefillTokens)
        assertNull(result.usage.decodeTokens)
        assertEquals(TokenProvenance.UNAVAILABLE, result.usage.decodeProvenance)
        assertEquals(BudgetDimension.CUMULATIVE_TOKENS, result.stopReason.dimension)
    }

    @Test
    fun cancelsInFlightToolAndExcludesHumanApprovalWait() = runTest {
        latency = 2000
        val engine = engine(listOf(read))
        engine.load(request).getOrThrow()
        var waitMs = 0L
        val loop = AgentLoopController(engine, registry, strategy = AgentStrategy.Bounded,
            limits = TurnLimits(maxActiveMs = 100), activeClockMs = { testScheduler.currentTime + waitMs })
        val result = loop.runTurn("inspect", hitlModeProvider = { HitlApprovalMode.STRICT_ASK_ALL },
            callbacks = object : AgentTurnCallbacks {
                override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                    if (pendingApprovalCallId == null) return
                    waitMs += 9000
                    assertTrue(loop.approveToolCall(pendingApprovalCallId))
                }
            })
        assertEquals(1, result.usage.generations)
        assertEquals(1, result.usage.approvals)
        assertEquals(100L, result.usage.activeMs)
        assertEquals(BudgetDimension.ACTIVE_TIME, result.stopReason.dimension)
        assertEquals(ToolCallStatus.CANCELLED, result.toolCalls.single().status)
        assertEquals(0, runs)
    }

    @Test
    fun cancelledChatPublishesUsageWithoutExecutingPendingAction() = runTest {
        val chat = ChatSessionController(engine(listOf(read)), this, toolRegistryProvider = { registry },
            agentStrategyProvider = { AgentStrategy.Bounded })
        chat.loadModel(request).getOrThrow()
        chat.setAgentMode(true)
        chat.setHitlApprovalMode(HitlApprovalMode.STRICT_ASK_ALL)
        val job = assertNotNull(chat.sendMessage("inspect"))
        advanceUntilIdle()
        assertNotNull(chat.uiState.value.pendingApprovalCallId)
        chat.stopGeneration()
        job.join()
        val turn = chat.uiState.value.messages.last()
        assertEquals(1, turn.usage?.generations)
        assertEquals(1, turn.usage?.externalActions)
        assertEquals(StopCode.CANCELLED, turn.stopReason?.code)
        assertTrue(job.isCancelled)
        assertEquals(0, runs)
    }
}
