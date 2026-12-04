package com.cinchrt.shared.engine

import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FakeInferenceEngineTest {

    private fun request(policy: BackendPolicy = BackendPolicy.Auto()): EngineLoadRequest =
        EngineLoadRequest(
            modelId = "gemma-3-4b-it",
            modelPath = "/models/gemma.litertlm",
            cacheDir = "/cache",
            backendPolicy = policy
        )

    @Test
    fun streamsScriptedToolCallJsonWithDeterministicTelemetry() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                promptMatcher = { prompt ->
                    if ("read_file" in prompt) {
                        listOf("""{"tool":"read_file",""", """"path":"README.md"}""")
                    } else {
                        null
                    }
                },
                ttftMs = 50L,
                perTokenDelayMs = 25L,
                peakMemoryByBackend = mapOf(HardwareBackend.NPU to 3100L)
            )
        )
        engine.failBackend(HardwareBackend.GPU, "GPU_OFFLINE", "GPU busy")

        val loadResult = engine.load(request())
        assertEquals(HardwareBackend.NPU, loadResult.getOrThrow())

        val events = engine.generateStream(
            prompt = "Call read_file on README.md",
            config = GenerationConfig(maxOutputTokens = 64)
        ).toList()

        val tokens = events.filterIsInstance<TokenStreamEvent.Token>()
        assertEquals(2, tokens.size)
        assertEquals(50L, tokens[0].elapsedMs)
        assertEquals(75L, tokens[1].elapsedMs)

        val completed = events.filterIsInstance<TokenStreamEvent.Completed>().single()
        assertEquals("""{"tool":"read_file","path":"README.md"}""", completed.fullText)
        assertEquals(HardwareBackend.NPU, completed.telemetry.activeBackend)
        assertEquals(1, completed.telemetry.fallbackHistory.size)
        assertEquals(HardwareBackend.GPU, completed.telemetry.fallbackHistory.single().backend)
        assertEquals(50L, completed.telemetry.ttftMs)
        assertEquals(75L, completed.telemetry.totalLatencyMs)
        assertEquals(2, completed.telemetry.decodeTokens)
        assertEquals(3100L, completed.telemetry.peakMemoryMb)
    }

    @Test
    fun simulatesOomOnLoadAndDuringGeneration() = runTest {
        val engine = FakeInferenceEngine()
        engine.simulateOomOnLoad(HardwareBackend.NPU)

        val strictNpuResult = engine.load(request(BackendPolicy.Strict(HardwareBackend.NPU)))
        assertTrue(strictNpuResult.isFailure)
        val unavailable = assertIs<BackendUnavailableException>(strictNpuResult.exceptionOrNull())
        assertEquals("OUT_OF_MEMORY", unavailable.attempts.single().errorCode)

        engine.clearBackendFailure(HardwareBackend.NPU)
        engine.scriptResponse("oom", listOf("tok1", "tok2", "tok3"))
        engine.simulateOomDuringGeneration(afterTokens = 2)

        assertTrue(engine.load(request(BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)
        val events = engine.generateStream("oom", GenerationConfig()).toList()
        assertEquals(2, events.filterIsInstance<TokenStreamEvent.Token>().size)
        val failed = assertIs<TokenStreamEvent.Failed>(events.last())
        assertEquals("OUT_OF_MEMORY", failed.errorCode)
    }

    @Test
    fun supportsCooperativeCoroutineCancellationMidStream() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                scriptedResponses = mapOf("long" to listOf("a", "b", "c", "d", "e")),
                ttftMs = 20L,
                perTokenDelayMs = 20L
            )
        )
        assertTrue(engine.load(request(BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        val received = mutableListOf<String>()
        var caughtCancellation = false
        val job = launch {
            try {
                engine.generateStream("long", GenerationConfig()).collect { event ->
                    if (event is TokenStreamEvent.Token) {
                        received += event.text
                    }
                }
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }

        delay(45L) // Enough for token 0 (20ms) and token 1 (40ms), before token 2 (60ms)
        job.cancel()
        job.join()

        assertTrue(caughtCancellation)
        assertEquals(listOf("a", "b"), received)
        assertEquals(1, engine.factory.createdEngines.single().cancelledStreams)
    }

    @Test
    fun scriptChunksEmitsThinkingToolCallsAndTokensInOrderExcludingThinkingFromFullText() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(ttftMs = 30L, perTokenDelayMs = 10L)
        )
        val args = buildJsonObject {
            put("path", JsonPrimitive("README.md"))
        }
        engine.scriptChunks(
            "inspect",
            listOf(
                FakeStreamChunk.Thinking("Check repo files first."),
                FakeStreamChunk.Thinking(" Need README.md."),
                FakeStreamChunk.ToolCall("read_file", args),
                FakeStreamChunk.Answer("Here is "),
                FakeStreamChunk.Answer("the summary.")
            )
        )
        assertTrue(engine.load(request(BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        val events = engine.generateStream("inspect", GenerationConfig()).toList()
        assertEquals(6, events.size)

        val t0 = assertIs<TokenStreamEvent.ThinkingToken>(events[0])
        assertEquals("Check repo files first.", t0.text)
        assertEquals(30L, t0.elapsedMs)

        val t1 = assertIs<TokenStreamEvent.ThinkingToken>(events[1])
        assertEquals(" Need README.md.", t1.text)
        assertEquals(40L, t1.elapsedMs)

        val toolCall = assertIs<TokenStreamEvent.ToolCallEvent>(events[2])
        assertEquals("read_file", toolCall.toolName)
        assertEquals(args, toolCall.arguments)

        val a0 = assertIs<TokenStreamEvent.Token>(events[3])
        assertEquals("Here is ", a0.text)
        assertEquals(60L, a0.elapsedMs)

        val a1 = assertIs<TokenStreamEvent.Token>(events[4])
        assertEquals("the summary.", a1.text)
        assertEquals(70L, a1.elapsedMs)

        val completed = assertIs<TokenStreamEvent.Completed>(events[5])
        assertEquals("Here is the summary.", completed.fullText)
    }

    @Test
    fun chunkMatcherAndEnableThinkingFalseOmitThinkingTokens() = runTest {
        val toolArgs = buildJsonObject {
            put("query", JsonPrimitive("kotlin"))
        }
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                chunkMatcher = { prompt ->
                    if ("search" in prompt) {
                        listOf(
                            FakeStreamChunk.Thinking("Hidden reasoning."),
                            FakeStreamChunk.ToolCall("search_docs", toolArgs),
                            FakeStreamChunk.Answer("Found "),
                            FakeStreamChunk.Answer("results.")
                        )
                    } else {
                        null
                    }
                },
                ttftMs = 20L,
                perTokenDelayMs = 5L
            )
        )
        assertTrue(engine.load(request(BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        val events = engine.generateStream(
            prompt = "Please search docs",
            config = GenerationConfig(enableThinking = false)
        ).toList()

        assertTrue(events.none { it is TokenStreamEvent.ThinkingToken })
        assertEquals(4, events.size)
        val toolCall = assertIs<TokenStreamEvent.ToolCallEvent>(events[0])
        assertEquals("search_docs", toolCall.toolName)
        assertEquals(toolArgs, toolCall.arguments)

        val tok0 = assertIs<TokenStreamEvent.Token>(events[1])
        assertEquals("Found ", tok0.text)
        val tok1 = assertIs<TokenStreamEvent.Token>(events[2])
        assertEquals("results.", tok1.text)

        val completed = assertIs<TokenStreamEvent.Completed>(events[3])
        assertEquals("Found results.", completed.fullText)
    }

    @Test
    fun maxOutputTokensCapsAnswerTokensAndOomCountsEmittedTokens() = runTest {
        val engine = FakeInferenceEngine()
        engine.scriptChunks(
            "capped",
            listOf(
                FakeStreamChunk.Thinking("plan"),
                FakeStreamChunk.Answer("one"),
                FakeStreamChunk.Answer("two"),
                FakeStreamChunk.Answer("three")
            )
        )
        assertTrue(engine.load(request(BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        val cappedEvents = engine.generateStream(
            prompt = "capped",
            config = GenerationConfig(maxOutputTokens = 2)
        ).toList()
        assertEquals(1, cappedEvents.filterIsInstance<TokenStreamEvent.ThinkingToken>().size)
        val answerTokens = cappedEvents.filterIsInstance<TokenStreamEvent.Token>()
        assertEquals(listOf("one", "two"), answerTokens.map { it.text })
        assertEquals("onetwo", assertIs<TokenStreamEvent.Completed>(cappedEvents.last()).fullText)

        engine.simulateOomDuringGeneration(afterTokens = 2)
        val oomEvents = engine.generateStream("capped", GenerationConfig()).toList()
        assertEquals(1, oomEvents.filterIsInstance<TokenStreamEvent.ThinkingToken>().size)
        assertEquals(1, oomEvents.filterIsInstance<TokenStreamEvent.Token>().size)
        val failed = assertIs<TokenStreamEvent.Failed>(oomEvents.last())
        assertEquals("OUT_OF_MEMORY", failed.errorCode)
    }
}
