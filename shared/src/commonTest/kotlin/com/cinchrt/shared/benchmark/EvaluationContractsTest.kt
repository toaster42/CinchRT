package com.cinchrt.shared.benchmark

import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.context.CapturedStream
import com.cinchrt.shared.agent.context.ExecutionResult
import com.cinchrt.shared.agent.context.ExecutionStatus
import com.cinchrt.shared.agent.context.ProducerCoverage
import com.cinchrt.shared.agent.context.StreamMode
import com.cinchrt.shared.agent.context.WorkspaceEffect
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal object FakeExecutionAdapter {
    private fun complete(text: String): CapturedStream {
        val bytes = text.encodeToByteArray().size.toLong()
        return CapturedStream(text, bytes, bytes, false, ProducerCoverage.COMPLETE)
    }

    private val empty = complete("")
    val success = ExecutionResult(
        callId = "a", status = ExecutionStatus.EXITED, exitCode = 0,
        streamMode = StreamMode.SEPARATE, stdout = complete("ok"), stderr = empty,
        workspaceEffect = WorkspaceEffect.ISOLATED
    )
    val nonzero = success.copy(callId = "b", exitCode = 2, stdout = empty, stderr = complete("error"))
    val timeout = success.copy(
        callId = "c", status = ExecutionStatus.TIMED_OUT, exitCode = null,
        stdout = CapturedStream("part", 4, null, true, ProducerCoverage.LIMITED_BY_PRODUCER)
    )
    val cancelled = ExecutionResult(
        callId = "d", status = ExecutionStatus.CANCELLED, exitCode = null,
        streamMode = StreamMode.NONE, workspaceEffect = WorkspaceEffect.UNKNOWN_MUTATION
    )
    val serial = ExecutionResult(
        callId = "e", status = ExecutionStatus.EXITED, exitCode = null,
        streamMode = StreamMode.COMBINED, workspaceEffect = WorkspaceEffect.ISOLATED,
        combined = CapturedStream("serial", 6, null, null, ProducerCoverage.UNKNOWN)
    )
    val clipped = serial.copy(
        callId = "f", combined = CapturedStream("é", 2, 5, true, ProducerCoverage.LIMITED_BY_PRODUCER)
    )
}

class EvaluationContractsTest {
    @Test
    fun executionFixtures() = with(FakeExecutionAdapter) {
        val json = ExecutionResult.wireJson
        val known = success.copy(workspaceEffect = WorkspaceEffect.KNOWN_PATHS, mutatedPaths = listOf("src/é"))
        val startup = cancelled.copy(status = ExecutionStatus.STARTUP_ERROR)
        val failure = timeout.copy(status = ExecutionStatus.ERROR)
        for (row in listOf(success, nonzero, timeout, cancelled, serial, clipped, known, startup, failure)) {
            assertEquals(row, json.decodeFromString<ExecutionResult>(json.encodeToString(row)))
        }
        assertEquals(
            """{"schemaVersion":1,"callId":"e","status":"EXITED","exitCode":null,"streamMode":"COMBINED","stdout":null,"stderr":null,"combined":{"text":"serial","capturedBytes":6,"totalBytes":null,"truncated":null,"coverage":"UNKNOWN"},"workspaceEffect":"ISOLATED","mutatedPaths":[]}""",
            json.encodeToString(serial)
        )
        assertFailsWith<IllegalArgumentException> { serial.copy(stderr = success.stderr) }
        assertFailsWith<IllegalArgumentException> { cancelled.copy(stdout = success.stdout) }
        assertFailsWith<IllegalArgumentException> { success.copy(stderr = null) }
        assertFailsWith<IllegalArgumentException> { known.copy(mutatedPaths = listOf("../src")) }
        assertFailsWith<IllegalArgumentException> { success.copy(mutatedPaths = listOf("src")) }
        assertFailsWith<IllegalArgumentException> { clipped.combined!!.copy(totalBytes = 2) }
        assertFailsWith<IllegalArgumentException> { clipped.combined!!.copy(capturedBytes = 1) }
        assertFailsWith<IllegalArgumentException> { serial.combined!!.copy(truncated = false) }
        assertFailsWith<IllegalArgumentException> { startup.copy(callId = " ") }
        assertFailsWith<IllegalArgumentException> { json.decodeFromString<ExecutionResult>(
            json.encodeToString(serial).replace("UNKNOWN", "COMPLETE")
        ) }
        Unit
    }

    @Test
    fun evaluationRows() {
        val native = EvaluationRecord(
            runId = "r1", taskId = "build", fixtureRevision = "1", runtimeId = "N",
            result = EvaluationVerdict.INCONCLUSIVE, elapsedMs = 100, firstCallMs = 0.25,
            livePssMiB = 12.5, liveVsNativePssMiB = -0.5, modelResumed = false
        )
        val script = EvaluationRecord(
            runId = "r2", taskId = "build", fixtureRevision = "1", runtimeId = "fake",
            strategy = AgentStrategy.Bounded, modelId = "fixture", inferenceBackendId = "CPU",
            contextWindowRequested = 8192, contextWindowSimulated = 4096,
            approvalMode = HitlApprovalMode.STRICT_ASK_ALL, limits = TurnLimits(),
            result = EvaluationVerdict.FAIL, stopReason = StopReason(StopCode.FINAL_ANSWER),
            usage = TurnUsage(generations = 1, prefillTokens = 31, prefillProvenance = TokenProvenance.ESTIMATED),
            elapsedMs = 40
        )
        val rows = listOf(native, script)
        val lines = rows.joinToString("\n") { it.toJsonLine() }
        assertEquals(rows, lines.lines().map { EvaluationRecord.fromJsonLine(it) })
        assertTrue(native.toJsonLine().contains(""""modelId":null"""))
        assertTrue(script.toJsonLine().contains(""""maxCumulativeTokens":28672"""))
        assertTrue(script.toJsonLine().contains(""""prefillProvenance":"estimated","decodeTokens":null,"decodeProvenance":"unavailable""""))
        assertTrue(script.toJsonLine().contains(""""livePssMiB":null"""))
        assertFailsWith<IllegalArgumentException> { script.copy(modelId = "/private/file") }
        assertFailsWith<IllegalArgumentException> { script.copy(runtimeId = "Bearer secret") }
        assertFailsWith<IllegalArgumentException> { script.copy(usage = null) }
        assertFailsWith<IllegalArgumentException> { TurnUsage(decodeTokens = 0) }
        assertFailsWith<IllegalArgumentException> { StopReason(StopCode.BUDGET_EXHAUSTED) }
    }
}
