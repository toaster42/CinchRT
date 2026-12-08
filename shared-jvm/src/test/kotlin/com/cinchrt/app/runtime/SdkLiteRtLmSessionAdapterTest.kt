package com.cinchrt.app.runtime

import com.cinchrt.shared.engine.EngineException
import com.cinchrt.shared.engine.GenerationConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SdkLiteRtLmSessionAdapterTest {

    private class FakeConversationHandle(
        private val streamAction: suspend (FlowCollector<LiteRtLmStreamChunk>) -> Unit,
        private val benchmarkLookup: () -> LiteRtLmBenchmarkSnapshot? = { null },
        private val onCancelHook: () -> Unit = {},
        private val onCloseHook: () -> Unit = {},
    ) : LiteRtLmConversationHandle {

        private val inFlightJni = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        val closeCount = AtomicInteger(0)
        val cancelCount = AtomicInteger(0)
        val cancelAfterClose = AtomicBoolean(false)
        val concurrentJniDetected = AtomicBoolean(false)

        override fun sendMessageChunks(prompt: String): Flow<LiteRtLmStreamChunk> = flow {
            streamAction(this)
        }

        override fun readBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot? {
            if (inFlightJni.incrementAndGet() != 1) {
                concurrentJniDetected.set(true)
            }
            try {
                if (closed.get()) {
                    cancelAfterClose.set(true)
                }
                return benchmarkLookup()
            } finally {
                inFlightJni.decrementAndGet()
            }
        }

        override fun cancelProcess() {
            if (inFlightJni.incrementAndGet() != 1) {
                concurrentJniDetected.set(true)
            }
            try {
                if (closed.get()) {
                    cancelAfterClose.set(true)
                }
                cancelCount.incrementAndGet()
                onCancelHook()
            } finally {
                inFlightJni.decrementAndGet()
            }
        }

        override fun close() {
            if (inFlightJni.incrementAndGet() != 1) {
                concurrentJniDetected.set(true)
            }
            try {
                closed.set(true)
                closeCount.incrementAndGet()
                onCloseHook()
            } finally {
                inFlightJni.decrementAndGet()
            }
        }
    }

    private class FakeEngineHandle(
        private val conversationFactory: () -> LiteRtLmConversationHandle,
    ) : LiteRtLmEngineHandle {

        val createdHandles = mutableListOf<LiteRtLmConversationHandle>()
        val capturedConfigs = mutableListOf<GenerationConfig>()
        val closed = AtomicBoolean(false)

        override fun createConversation(config: GenerationConfig): LiteRtLmConversationHandle {
            capturedConfigs += config
            return conversationFactory().also { createdHandles += it }
        }

        override fun close() {
            closed.set(true)
        }
    }

    @Test
    fun resetsLatestBenchmarkBetweenTurnsWhenLookupFailsOrTurnErrors() = runTest {
        val turnIndex = AtomicInteger(0)
        val expectedSnapshot = LiteRtLmBenchmarkSnapshot(
            timeToFirstTokenMs = 25L,
            prefillTokens = 10,
            prefillTokensPerSec = 400.0,
            decodeTokens = 3,
            decodeTokensPerSec = 60.0,
        )

        val engineHandle = FakeEngineHandle {
            when (turnIndex.getAndIncrement()) {
                0 -> FakeConversationHandle(
                    streamAction = { collector -> collector.emit(LiteRtLmStreamChunk.Text("ok")) },
                    benchmarkLookup = { expectedSnapshot },
                )
                1 -> FakeConversationHandle(
                    streamAction = { collector -> collector.emit(LiteRtLmStreamChunk.Text("turn2")) },
                    benchmarkLookup = { throw IllegalStateException("Benchmark unavailable") },
                )
                2 -> FakeConversationHandle(
                    streamAction = { collector -> collector.emit(LiteRtLmStreamChunk.Text("turn3")) },
                    benchmarkLookup = { expectedSnapshot },
                )
                else -> FakeConversationHandle(
                    streamAction = { _ -> throw LiteRtLmSdkException("Decode failure") },
                    benchmarkLookup = { expectedSnapshot },
                )
            }
        }

        val adapter = SdkLiteRtLmSessionAdapter(engineHandle)

        assertEquals(listOf("ok"), adapter.streamResponse("p1", GenerationConfig()).toList())
        assertEquals(expectedSnapshot, adapter.lastBenchmarkSnapshot())

        assertEquals(listOf("turn2"), adapter.streamResponse("p2", GenerationConfig()).toList())
        assertNull(adapter.lastBenchmarkSnapshot())

        assertEquals(listOf("turn3"), adapter.streamResponse("p3", GenerationConfig()).toList())
        assertEquals(expectedSnapshot, adapter.lastBenchmarkSnapshot())

        val failure = runCatching {
            adapter.streamResponse("p4", GenerationConfig()).toList()
        }.exceptionOrNull()
        assertTrue(failure is LiteRtLmSdkException)
        assertNull(adapter.lastBenchmarkSnapshot())
    }

    @Test
    fun cancelProcessAndCloseAreMutuallyExclusiveAndCancelNeverRunsAfterClose() = runBlocking {
        repeat(25) {
            val streamStarted = CompletableDeferred<Unit>()
            lateinit var handle: FakeConversationHandle
            val engineHandle = FakeEngineHandle {
                handle = FakeConversationHandle(
                    streamAction = { collector ->
                        collector.emit(LiteRtLmStreamChunk.Thought("thinking..."))
                        collector.emit(LiteRtLmStreamChunk.Text("chunk"))
                        streamStarted.complete(Unit)
                        awaitCancellation()
                    },
                    onCancelHook = { Thread.sleep(2) },
                    onCloseHook = { Thread.sleep(2) },
                )
                handle
            }

            val adapter = SdkLiteRtLmSessionAdapter(engineHandle)
            val streamJob = launch(Dispatchers.IO) {
                runCatching {
                    adapter.streamChunks("prompt", GenerationConfig()).collect { }
                }
            }
            streamStarted.await()

            val cancelJob = launch(Dispatchers.Default) {
                streamJob.cancel()
            }
            val closeJob = launch(Dispatchers.IO) {
                adapter.close()
            }

            cancelJob.join()
            closeJob.join()
            streamJob.join()

            assertFalse("cancelProcess() ran concurrently with close()", handle.concurrentJniDetected.get())
            assertFalse("cancelProcess() ran after close()", handle.cancelAfterClose.get())
            assertEquals("close() must run at most once", 1, handle.closeCount.get())
            assertTrue(engineHandle.closed.get())
        }
    }

    @Test
    fun streamResponseAfterCloseThrowsEngineClosedWithoutCreatingConversation() = runTest {
        val engineHandle = FakeEngineHandle {
            FakeConversationHandle(streamAction = { collector -> collector.emit(LiteRtLmStreamChunk.Text("unused")) })
        }
        val adapter = SdkLiteRtLmSessionAdapter(engineHandle)
        adapter.close()

        val error = runCatching {
            adapter.streamResponse("hello", GenerationConfig()).toList()
        }.exceptionOrNull() as? EngineException

        assertEquals("ENGINE_CLOSED", error?.errorCode)
        assertTrue(engineHandle.createdHandles.isEmpty())
    }

    @Test
    fun streamChunksEmitsThoughtTextAndToolCallAndFiltersEmptyChunks() = runTest {
        val toolCall = LiteRtLmToolCallDto(
            name = "read_file",
            arguments = buildJsonObject { put("path", JsonPrimitive("src/Main.kt")) },
        )
        val expectedSnapshot = LiteRtLmBenchmarkSnapshot(
            timeToFirstTokenMs = 18L,
            prefillTokens = 14,
            prefillTokensPerSec = 500.0,
            decodeTokens = 4,
            decodeTokensPerSec = 80.0,
        )
        val engineHandle = FakeEngineHandle {
            FakeConversationHandle(
                streamAction = { collector ->
                    collector.emit(LiteRtLmStreamChunk.Thought(""))
                    collector.emit(LiteRtLmStreamChunk.Thought("Inspecting Main.kt"))
                    collector.emit(LiteRtLmStreamChunk.Text(""))
                    collector.emit(LiteRtLmStreamChunk.ToolCall(toolCall))
                    collector.emit(LiteRtLmStreamChunk.Text("Reading file..."))
                },
                benchmarkLookup = { expectedSnapshot },
            )
        }

        val adapter = SdkLiteRtLmSessionAdapter(engineHandle)
        val config = GenerationConfig(
            maxOutputTokens = 256,
            temperature = 0.1f,
            topK = 20,
            enableThinking = true,
            thinkingTokenBudget = 1024,
        )

        val emitted = adapter.streamChunks("check Main.kt", config).toList()

        assertEquals(
            listOf(
                LiteRtLmStreamChunk.Thought("Inspecting Main.kt"),
                LiteRtLmStreamChunk.ToolCall(toolCall),
                LiteRtLmStreamChunk.Text("Reading file..."),
            ),
            emitted,
        )
        assertEquals(listOf(config), engineHandle.capturedConfigs)
        assertEquals(expectedSnapshot, adapter.lastBenchmarkSnapshot())
    }

    @Test
    fun streamChunksAfterCloseThrowsEngineClosedWithoutCreatingConversation() = runTest {
        val engineHandle = FakeEngineHandle {
            FakeConversationHandle(streamAction = { collector -> collector.emit(LiteRtLmStreamChunk.Text("unused")) })
        }
        val adapter = SdkLiteRtLmSessionAdapter(engineHandle)
        adapter.close()

        val error = runCatching {
            adapter.streamChunks("hello", GenerationConfig()).toList()
        }.exceptionOrNull() as? EngineException

        assertEquals("ENGINE_CLOSED", error?.errorCode)
        assertTrue(engineHandle.createdHandles.isEmpty())
    }
}
