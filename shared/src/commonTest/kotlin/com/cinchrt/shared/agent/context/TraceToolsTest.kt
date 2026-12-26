package com.cinchrt.shared.agent.context

import com.cinchrt.shared.agent.AgentLoopController
import com.cinchrt.shared.agent.AgentTurnCallbacks
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.ToolCallTrace
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.benchmark.AgentStrategy
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceToolsTest {
    private fun args(cursor: String? = null, query: String? = null, limit: Int = 1, id: String = "T1") =
        buildJsonObject {
            put("id", id)
            cursor?.let { put("cursor", it) }
            query?.let { put("query", it) }
            put("limit", limit)
        }

    @Test
    fun pagesReassembleAndRejectUnboundCursors() = runTest {
        val text = "one\r\n" + "🙂".repeat(500) + "\r\n[.*]\rplain\n.*"
        val store = TraceStore()
        store.append("a", ToolExecutionResult("read_file", true, text, metadata = mapOf("truncated" to "true")))
        store.append("b", ToolExecutionResult("read_file", true, ""))
        val tools = TraceTools(store, 270).overlay(ToolRegistry(emptyList()))
        var cursor: String? = null
        val rebuilt = StringBuilder()
        var count = 0
        do {
            val result = tools.invoke("read_trace", args(cursor))
            assertTrue(result.success)
            assertTrue(result.output.length <= 270)
            val page = Json.decodeFromString<TracePage>(result.output)
            assertEquals(ProducerCoverage.LIMITED_BY_PRODUCER, page.capture)
            assertTrue(page.text.isNotEmpty() && ++count < 100)
            page.text.encodeToByteArray(throwOnInvalidSequence = true)
            rebuilt.append(page.text)
            cursor = page.next
        } while (cursor != null)
        assertEquals(text, rebuilt.toString())
        val search = Json.decodeFromString<TracePage>(tools.invoke("search_trace", args(query = ".*")).output)
        assertEquals("[.*]\r", search.text)
        assertEquals(3, search.from)
        val token = assertNotNull(search.next)
        assertEquals("INVALID_CURSOR", tools.invoke("read_trace", args(token)).errorCode)
        assertEquals("INVALID_CURSOR", tools.invoke("search_trace", args(token, "plain")).errorCode)
        assertEquals("INVALID_CURSOR", tools.invoke("search_trace", args(token, ".*", id = "T2")).errorCode)
        assertEquals("INVALID_CURSOR", tools.invoke("read_trace", args("missing")).errorCode)
        val last = Json.decodeFromString<TracePage>(tools.invoke("search_trace", args(token, ".*")).output)
        assertEquals(".*", last.text)
        assertNull(last.next)
        assertFalse(tools.invoke("read_trace", args(limit = 61)).success)
        assertFalse(tools.invoke("search_trace", args(query = "🙂".repeat(257))).success)
        assertTrue(tools.invoke("search_trace", args(query = " ")).success)
        assertFalse(tools.invoke("search_trace", args(query = "\uDC00")).success)
        assertEquals("UNKNOWN_TRACE", tools.invoke("read_trace", args(id = "T3")).errorCode)
        assertEquals("", Json.decodeFromString<TracePage>(tools.invoke("read_trace", args(id = "T2")).output).text)
        val tiny = TraceTools(store, 10).overlay(ToolRegistry(emptyList()))
        assertEquals("PAGE_TOO_SMALL", tiny.invoke("read_trace", args()).errorCode)
        store.applyEffect(WorkspaceEffect.UNKNOWN_MUTATION)
        assertEquals("STALE_TRACE", tools.invoke("read_trace", args()).errorCode)
    }

    @Test
    fun summariesKeepDiagnosticsAndDoNotInferSuccess() {
        val store = TraceStore()
        fun summarize(tool: String, output: String, metadata: Map<String, String> = emptyMap()) =
            ToolResultSummarizer.summarize(store.append(tool, ToolExecutionResult(tool, true, output, metadata = metadata)), 250)
        val log = "noise\n".repeat(900) + "Main.kt:9: error: bad type\nBUILD FAILED\nBUILD SUCCESSFUL"
        val command = summarize("run_command", log)
        assertTrue(command.text.contains("Main.kt:9: error: bad type"))
        assertTrue(command.text.contains("BUILD FAILED") && command.text.contains("BUILD SUCCESSFUL"))
        assertFalse("exitCode" in command.facts)
        val read = summarize("read_file", "42: exact", mapOf("path" to "a.kt", "startLine" to "42",
            "endLine" to "42", "totalLines" to "99"))
        assertEquals("42: exact", read.text)
        assertEquals(43, read.sourceContinuation)
        assertTrue("lines=42..42" in read.facts)
        assertTrue("matches=2" in summarize("search_files", "a.kt\nb.kt", mapOf("matchCount" to "2")).facts)
        assertTrue("validated" in summarize("apply_patch", "ok", mapOf("dryRun" to "true")).facts)
        assertTrue("@@ -1" in summarize("git_diff", "noise\n".repeat(150) + "@@ -1 +1 @@").text)
        val opaque = summarize("mcp__tool", "x".repeat(500))
        assertTrue(opaque.text.length <= 250 && opaque.hasMore && "unknown" in opaque.facts)
    }

    @Test
    fun strictNativeAndTextRetrievalShareSourceWithoutReplay() = runTest {
        var runs = 0
        val command = object : AgentTool {
            override val name = "run_command"
            override val description = "fixture"
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                runs++
                return ToolExecutionResult(name, true, "a\n".repeat(2200) + "buried fact\nend")
            }
        }
        var step = 0
        val engine = FakeInferenceEngine(FakeInferenceConfig(chunkMatcher = { prompt ->
            assertTrue("read_trace" in prompt && "search_trace" in prompt)
            when (++step) {
                1 -> listOf(FakeStreamChunk.ToolCall(command.name, buildJsonObject {}))
                2 -> {
                    assertFalse("buried fact" in prompt)
                    listOf(FakeStreamChunk.ToolCall("search_trace", args(query = "buried")))
                }
                3 -> {
                    assertTrue("buried fact" in prompt)
                    listOf(FakeStreamChunk.Answer("""{"tool":"search_trace","arguments":{"id":"T1","query":"buried","limit":1}}"""))
                }
                4 -> listOf(FakeStreamChunk.ToolCall("read_trace", args(id = "T2")))
                else -> listOf(FakeStreamChunk.Answer("done"))
            }
        }))
        engine.load(EngineLoadRequest("fixture", "fake", "cache", BackendPolicy.Strict(HardwareBackend.CPU))).getOrThrow()
        val loop = AgentLoopController(engine, ToolRegistry(listOf(command)), strategy = AgentStrategy.Bounded)
        var approvals = 0
        val result = loop.runTurn("inspect", hitlModeProvider = { HitlApprovalMode.STRICT_ASK_ALL },
            callbacks = object : AgentTurnCallbacks {
                override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                    pendingApprovalCallId?.let { approvals++; assertTrue(loop.approveToolCall(it)) }
                }
            })
        assertEquals(1, runs)
        assertEquals(4, approvals)
        assertEquals(listOf("T1", "T1", "T1", null), result.toolCalls.map { it.evidenceId })
        assertTrue(result.toolCalls.drop(1).all { it.riskTier == ToolRiskTier.READ_ONLY })
        assertTrue(result.toolCalls[2].duplicatePage)
        assertEquals("UNKNOWN_TRACE", result.toolCalls.last().errorCode)
        engine.unload()
    }
}
