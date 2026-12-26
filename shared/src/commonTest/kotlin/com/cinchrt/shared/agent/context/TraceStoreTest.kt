package com.cinchrt.shared.agent.context

import com.cinchrt.shared.agent.ToolCallStatus
import com.cinchrt.shared.tools.ToolExecutionResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceStoreTest {
    private fun output(text: String, metadata: Map<String, String> = emptyMap()) =
        ToolExecutionResult("read_file", true, text, metadata = metadata)

    @Test
    fun byteAndRecordLimitsPreserveAcceptedText() {
        val store = TraceStore(maxBytes = 8, maxRecords = 3)
        val first = store.append("a", output("🙂é🙂"))
        assertEquals("🙂é", first.text)
        assertEquals(6L, first.stored.retainedBytes)
        assertEquals(ProducerCoverage.UNKNOWN, first.coverage)
        assertEquals(StoreCoverage.LIMITED_BY_STORE, first.stored.storeCoverage)
        assertFailsWith<IllegalArgumentException> { store.append("a", output("x")) }
        assertEquals("xy", store.append("b", output("xy")).text)
        val third = store.append("c", output("z", mapOf("truncated" to "false")))
        assertEquals(ProducerCoverage.COMPLETE, third.coverage)
        assertEquals(StoreCoverage.LIMITED_BY_STORE, third.stored.storeCoverage)
        val refused = store.append("d", output("extra"), ToolCallStatus.REJECTED)
        assertEquals(ToolCallStatus.REJECTED, refused.status)
        assertNull(refused.id)
        assertEquals("", refused.text)
        assertEquals(first, store.describe("T1"))
        assertEquals("a", TraceStore(2).append("x", output("a🙂")).text)
        assertEquals(1_048_576L, TraceStore().append("x", output("é".repeat(524289))).stored.retainedBytes)
    }

    @Test
    fun sanitizesBeforeRetentionAndKeepsOnlyValidatedMetadata() {
        val metadata = mutableMapOf(
            "path" to "../unsafe", "exitCode" to "7", "startLine" to "-1", "stdout" to "private",
            "approval" to "private", "count" to "private"
        )
        val store = TraceStore(secretRedactor = { it.replace("known-value", "[REDACTED]") })
        val record = store.append("a", output(
            "HF_TOKEN=private\nOPENAI_API_KEY=private\nDB_PASSWORD=private\n" +
                "<|thought|>private<|/thought|>\nknown-value <think>private\nreason</think> Authorization: Bearer private\n" +
                "https://me:private@example.org/\n<approval>private</approval>hf_private",
            metadata
        ))
        metadata["exitCode"] = "2"
        assertEquals(mapOf("exitCode" to "7"), record.metadata)
        assertFalse("known-value" in record.text)
        assertFalse("private" in record.text)
        assertTrue("example.org" in record.text)
        assertEquals(record.text.encodeToByteArray().size.toLong(), record.stored.retainedBytes)
    }

    @Test
    fun revisionsAndCloseAreLocalToTheTurn() {
        val store = TraceStore()
        val first = store.append("a", output("old", mapOf("path" to "src/a")))
        store.append("b", output("keep", mapOf("path" to "src/b")))
        store.applyEffect(WorkspaceEffect.ISOLATED)
        assertEquals(0L, store.revision)
        assertFalse(store.isStale("T1"))
        store.applyEffect(WorkspaceEffect.KNOWN_PATHS, listOf("src/a"))
        assertTrue(store.isStale("T1"))
        assertFalse(store.isStale("T2"))
        assertEquals(first, store.describe("T1"))
        store.applyEffect(WorkspaceEffect.UNKNOWN_MUTATION)
        assertTrue(store.isStale("T2"))
        assertEquals(2L, store.revision)
        store.close()
        assertNull(store.describe("T1"))
        assertFailsWith<IllegalStateException> { store.append("late", output("late")) }
        val next = TraceStore()
        assertNull(next.describe("T1"))
        assertEquals("T1", next.append("a", output("new")).id)
        assertEquals("new", next.describe("T1")?.text)
    }

    @Test
    fun streamClippingRemainsIndependentOfStoreAndPreview() {
        val store = TraceStore(0)
        val clipped = CapturedStream("é", 2, 5, true, ProducerCoverage.LIMITED_BY_PRODUCER)
        val result = ExecutionResult(
            callId = "run", status = ExecutionStatus.EXITED, exitCode = 2,
            streamMode = StreamMode.COMBINED, combined = clipped, workspaceEffect = WorkspaceEffect.ISOLATED
        )
        val records = store.appendExecution(result)
        assertEquals(setOf("combined"), records.keys)
        val record = records.getValue("combined")
        assertEquals(ToolCallStatus.FAILED, record.status)
        assertEquals(ProducerCoverage.LIMITED_BY_PRODUCER, record.coverage)
        assertEquals(StoredStreamCoverage(0, StoreCoverage.LIMITED_BY_STORE, false), record.stored)
        assertFailsWith<IllegalArgumentException> { store.appendExecution(result) }
        val none = result.copy(callId = "none", streamMode = StreamMode.NONE, combined = null,
            status = ExecutionStatus.CANCELLED, exitCode = null, workspaceEffect = WorkspaceEffect.UNKNOWN_MUTATION)
        assertTrue(store.appendExecution(none).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.appendExecution(none) }
        assertFailsWith<IllegalArgumentException> { store.append("run", output("duplicate")) }
        assertEquals(1L, store.revision)
    }
}
