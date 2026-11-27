package com.cinchrt.shared.engine

import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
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
                peakMemoryByBackend = mapOf(HardwareBackend.GPU to 3100L)
            )
        )
        engine.failBackend(HardwareBackend.NPU, "NPU_OFFLINE", "NPU busy")

        val loadResult = engine.load(request())
        assertEquals(HardwareBackend.GPU, loadResult.getOrThrow())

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
        assertEquals(HardwareBackend.GPU, completed.telemetry.activeBackend)
        assertEquals(1, completed.telemetry.fallbackHistory.size)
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
}
