package com.cinchrt.shared.agent

import com.cinchrt.shared.agent.context.StoreCoverage
import com.cinchrt.shared.agent.context.TraceStore
import com.cinchrt.shared.benchmark.AgentStrategy
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BoundedCaptureTest {
    private val load = EngineLoadRequest("fixture", "fake", "cache", BackendPolicy.Strict(HardwareBackend.CPU))
    private val args = JsonObject(emptyMap())
    private val read = object : AgentTool {
        override val name = "read_file"
        override val description = "Fixture input"
        override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(name, true, "token=abc123\nOK")
    }

    @Test
    fun boundedBuildRetainsEvidenceAcrossPreviewAndClosesOnReturn() = runTest {
        val store = TraceStore()
        val run = scriptedBuild(false) { engine, tools ->
            AgentLoopController(engine, tools, strategy = AgentStrategy.Bounded, traceStoreFactory = { store })
        }
        assertTrue(run.verified)
        val calls = run.terminal.toolCalls
        assertEquals(listOf("T1", "T2", "T3"), calls.map { it.evidenceId })
        assertTrue(calls.first().previewShortened)
        assertEquals(StoreCoverage.COMPLETE, calls.first().storeCoverage)
        assertTrue(calls.first().output.contains("unresolved reference: total"))
        assertEquals(listOf(0L, 1L, 1L), calls.map { it.workspaceRevision })
        assertNull(store.describe("T1"))
    }

    @Test
    fun chatSnapshotsStrategyOnlyForLocalAgentTurns() = runTest {
        val prompts = mutableListOf<String>()
        val engine = FakeInferenceEngine(FakeInferenceConfig(chunkMatcher = { prompt ->
            prompts.add(prompt)
            if (prompts.size == 2) listOf(FakeStreamChunk.ToolCall(read.name, args))
            else listOf(FakeStreamChunk.Answer("done"))
        }))
        var selected = AgentStrategy.Bounded
        var selections = 0
        val chat = ChatSessionController(
            engine, this, toolRegistryProvider = { ToolRegistry(listOf(read)) },
            agentStrategyProvider = { selections++; selected }
        )
        chat.loadModel(load).getOrThrow()
        assertNotNull(chat.sendMessage("plain")).join()
        assertEquals(0, selections)
        chat.setAgentMode(true)
        val job = assertNotNull(chat.sendMessage("inspect"))
        selected = AgentStrategy.Legacy
        job.join()
        assertEquals(1, selections)
        val trace = chat.uiState.value.messages.last().toolCalls.single()
        assertEquals("T1", trace.evidenceId)
        assertFalse(trace.output.contains("abc123"))
        assertFalse(prompts.last().contains("abc123"))
    }

    @Test
    fun replacingWorkspaceWhileWaitingCancelsAndDropsEarlierEvidence() = runTest {
        val workspace = WorkspaceRecord("a", "same", WorkspaceBacking.SAF_TREE, createdAtUtc = "", lastOpenedAtUtc = "")
        val active = MutableStateFlow<WorkspaceRecord?>(workspace)
        val engine = FakeInferenceEngine(FakeInferenceConfig(chunkMatcher = {
            listOf(FakeStreamChunk.ToolCall(read.name, args), FakeStreamChunk.ToolCall("run_command", args))
        }))
        engine.load(load).getOrThrow()
        val store = TraceStore()
        val loop = AgentLoopController(
            engine, ToolRegistry(listOf(read)), strategy = AgentStrategy.Bounded,
            activeWorkspace = active, traceStoreFactory = { store }
        )
        val waiting = CompletableDeferred<String>()
        val result = async {
            loop.runTurn("inspect", callbacks = object : AgentTurnCallbacks {
                override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                    if (pendingApprovalCallId != null) waiting.complete(pendingApprovalCallId)
                }
            })
        }
        val id = waiting.await()
        assertNotNull(store.describe("T1"))
        active.value = workspace.copy(id = "b")
        assertFailsWith<CancellationException> { result.await() }
        assertFalse(loop.approveToolCall(id))
        assertNull(store.describe("T1"))
    }
}
