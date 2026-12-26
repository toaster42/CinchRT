package com.cinchrt.shared.agent

import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ApplyPatchTool
import com.cinchrt.shared.tools.ReadFileTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SOURCE = "src/計算.kt"
private const val ORIGINAL = "val sum = total\n"
private const val EXPECTED = "val total = 2\nval sum = total\n"

private fun buildLog(line: Int) = (1..400).joinToString("\n") {
    when (it) {
        2 -> "Old.kt:7: warning: deprecated API"
        100 -> "🧪".repeat(2500)
        327 -> "$SOURCE:$line:11: error: unresolved reference: total"
        400 -> "BUILD FAILED"
        else -> "Compiling dependency $it of 400"
    }
}

/** Only this in-memory file can be modified. No script invokes a real command. */
private class Fixture : WorkspaceFileSystem {
    var bytes = ORIGINAL.encodeToByteArray()
    var revision = 0
    override suspend fun exists(relativePath: String) = relativePath == SOURCE
    override suspend fun listFiles(relativePath: String, maxDepth: Int, includeHidden: Boolean) =
        Result.success(listOf(WorkspaceFileEntry(relativePath = SOURCE, isDirectory = false, sizeBytes = bytes.size.toLong())))

    override suspend fun readFileBytes(relativePath: String, maxBytes: Int) = runCatching {
        require(relativePath == SOURCE && bytes.size <= maxBytes)
        bytes.copyOf()
    }

    override suspend fun writeFileBytes(relativePath: String, bytes: ByteArray) = runCatching {
        require(relativePath == SOURCE)
        this.bytes = bytes.copyOf()
        revision += 1
    }
}

internal data class ScriptOutcome(
    val promptSizes: List<Int>,
    val approvals: List<String>,
    val finalBytes: ByteArray,
    val revision: Int,
    val checkedRevision: Int?,
    val terminal: AgentLoopResult
) {
    val verified: Boolean get() = terminal.failedErrorMessage == null && revision == 1 &&
        checkedRevision == revision && finalBytes.contentEquals(EXPECTED.encodeToByteArray())
}

internal suspend fun scriptedBuild(
    failVerification: Boolean,
    batchSize: Int = 1,
    inspectPrompts: MutableList<String>? = null,
    createLoop: (FakeInferenceEngine, ToolRegistry) -> AgentLoopController = { engine, tools ->
        AgentLoopController(engine, tools)
    }
): ScriptOutcome = coroutineScope {
    val fixture = Fixture()
    var checkedRevision: Int? = null
    val build = object : AgentTool {
        override val name = "run_command"
        override val description = "Run fixture checks"
        override val riskTierOverride = ToolRiskTier.READ_ONLY
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val pass = fixture.bytes.decodeToString() == EXPECTED && !failVerification
            checkedRevision = fixture.revision.takeIf { pass }
            return ToolExecutionResult(
                name, pass, if (pass) "BUILD SUCCESSFUL" else buildLog(fixture.revision + 1),
                errorCode = if (pass) null else "COMMAND_FAILED",
                metadata = mapOf("exitCode" to if (pass) "0" else "1")
            )
        }
    }
    val check = FakeStreamChunk.ToolCall(build.name, buildJsonObject { put("command", "fixture") })
    val patch = FakeStreamChunk.ToolCall("apply_patch", buildJsonObject {
        put("path", SOURCE)
        put("patch", "@@ -1 +1,2 @@\n+val total = 2\n val sum = total\n")
        put("dryRun", false)
    })
    val sizes = mutableListOf<Int>()
    val engine = FakeInferenceEngine(FakeInferenceConfig(chunkMatcher = { prompt ->
        sizes.add(prompt.length)
        inspectPrompts?.add(prompt)
        val retrieve = inspectPrompts != null && sizes.size == 2
        if (retrieve) listOf(FakeStreamChunk.ToolCall("search_trace", buildJsonObject {
            put("id", "T1")
            put("query", "unresolved reference")
        })) else when (if (inspectPrompts != null && sizes.size > 2) sizes.size - 1 else sizes.size) {
            1 -> List(batchSize) { check }
            2 -> listOf(patch)
            3 -> listOf(check)
            else -> listOf(FakeStreamChunk.Answer("All checks passed."))
        }
    }))
    engine.load(EngineLoadRequest("fixture", "fake", "cache", BackendPolicy.Strict(HardwareBackend.CPU))).getOrThrow()
    try {
        val loop = createLoop(engine, ToolRegistry(listOf(build, ApplyPatchTool(fixture))))
        val approvals = mutableListOf<String>()
        val result = loop.runTurn("Fix the build and verify.", callbacks = object : AgentTurnCallbacks {
            override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                val id = pendingApprovalCallId ?: return
                assertContentEquals(ORIGINAL.encodeToByteArray(), fixture.bytes)
                approvals.add(toolCalls.single { it.id == id }.toolName)
                launch { assertTrue(loop.approveToolCall(id)) }
            }
        })
        ScriptOutcome(sizes, approvals, fixture.bytes, fixture.revision, checkedRevision, result)
    } finally {
        engine.unload()
    }
}

class ScriptedHarnessTest {
    @Test
    fun boundedPromptsDropOldDiagnosticAndRetrievedPageAfterEdit() = runTest {
        val prompts = mutableListOf<String>()
        val run = scriptedBuild(true, inspectPrompts = prompts) { engine, tools ->
            AgentLoopController(engine, tools, strategy = com.cinchrt.shared.benchmark.AgentStrategy.Bounded)
        }
        val old = "$SOURCE:1:11: error: unresolved reference: total"
        assertEquals(5, prompts.size)
        assertTrue(old in prompts[1])
        assertTrue("Tool search_trace (success=true)" in prompts[2] && old in prompts[2])
        assertFalse(old in prompts[3] || old in prompts[4])
        assertTrue("$SOURCE:2:11: error: unresolved reference: total" in prompts[4])
        assertFalse(run.verified)
    }

    @Test
    fun boundedApprovalRejectsStaleTargetAndOverridesModelDryRun() = runTest {
        for (externalEdit in listOf(true, false)) {
            val fixture = Fixture()
            val patch = FakeStreamChunk.ToolCall("apply_patch", buildJsonObject {
                put("path", SOURCE)
                put("patch", "@@ -1 +1,2 @@\n+val total = 2\n val sum = total\n")
                put("dryRun", !externalEdit)
            })
            val prompts = mutableListOf<String>()
            val engine = FakeInferenceEngine(FakeInferenceConfig(chunkMatcher = { prompt ->
                prompts.add(prompt)
                when (prompts.size) {
                    1 -> listOf(FakeStreamChunk.ToolCall("read_file", buildJsonObject { put("path", SOURCE) }))
                    2 -> listOf(patch)
                    3 -> listOf(FakeStreamChunk.ToolCall("read_trace", buildJsonObject { put("id", "T1") }))
                    else -> listOf(FakeStreamChunk.Answer("done"))
                }
            }))
            engine.load(EngineLoadRequest("fixture", "fake", "cache", BackendPolicy.Strict(HardwareBackend.CPU))).getOrThrow()
            val loop = AgentLoopController(engine, ToolRegistry(listOf(ReadFileTool(fixture), ApplyPatchTool(fixture))),
                strategy = com.cinchrt.shared.benchmark.AgentStrategy.Bounded)
            val modified = (ORIGINAL + "// external edit\n").encodeToByteArray()
            val result = loop.runTurn("fix", callbacks = object : AgentTurnCallbacks {
                override fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {
                    val id = pendingApprovalCallId ?: return
                    assertContentEquals(ORIGINAL.encodeToByteArray(), fixture.bytes)
                    if (externalEdit) fixture.bytes = modified
                    assertTrue(loop.approveToolCall(id))
                }
            })
            assertTrue("1: val sum = total" in prompts[1])
            assertFalse("1: val sum = total" in prompts[2])
            assertEquals("STALE_TRACE", result.toolCalls.last().errorCode)
            if (externalEdit) {
                assertEquals("PATCH_CONFLICT", result.toolCalls[1].errorCode)
                assertEquals(0, fixture.revision)
                assertContentEquals(modified, fixture.bytes)
            } else {
                assertEquals(1, fixture.revision)
                assertContentEquals(EXPECTED.encodeToByteArray(), fixture.bytes)
            }
            engine.unload()
        }
    }

    @Test
    fun legacyBatchMeasuresThreeLargeObservationsAndRejectsFalseSuccess() = runTest {
        val run = scriptedBuild(failVerification = true, batchSize = 3)
        assertNull(run.terminal.failedErrorMessage)
        assertEquals("All checks passed.", run.terminal.finalText)
        assertEquals(4, run.promptSizes.size)
        assertTrue(run.promptSizes[1] > run.promptSizes.first())
        assertEquals(listOf("apply_patch"), run.approvals)
        val calls = run.terminal.toolCalls
        assertEquals(listOf(0, 0, 0, 1, 2), calls.map { it.stepIndex })
        for ((call, line) in listOf(calls.first() to 1, calls.last() to 2)) {
            assertEquals(ToolCallStatus.FAILED, call.status)
            assertEquals(400, call.output.lines().size)
            assertTrue(call.output.indexOf("$SOURCE:$line:11: error: unresolved reference: total") > 4000)
        }
        assertContentEquals(EXPECTED.encodeToByteArray(), run.finalBytes)
        assertFalse(run.verified)
    }

    @Test
    fun onlyExactEditWithFreshSuccessfulVerificationPasses() = runTest {
        val run = scriptedBuild(failVerification = false)
        assertTrue(run.verified)
        assertEquals(listOf("apply_patch"), run.approvals)
        assertFalse(run.copy(checkedRevision = 0).verified)
        assertFalse(run.copy(finalBytes = run.finalBytes + 0.toByte()).verified)
    }
}
