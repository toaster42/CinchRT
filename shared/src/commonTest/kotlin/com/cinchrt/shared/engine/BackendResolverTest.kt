package com.cinchrt.shared.engine

import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackendResolverTest {

    private fun testRequest(policy: BackendPolicy): EngineLoadRequest = EngineLoadRequest(
        modelId = "qwen-2.5-coder-3b-int4",
        modelPath = "/models/qwen.litertlm",
        cacheDir = "/cache",
        backendPolicy = policy
    )

    @Test
    fun autoPolicyPrefersGpuFirstWhenHealthy() = runTest {
        val factory = FakeBackendEngineFactory()
        val resolver = BackendResolver(factory)

        val result = resolver.load(testRequest(BackendPolicy.Auto()))

        assertTrue(result.isSuccess)
        assertEquals(HardwareBackend.GPU, result.getOrThrow())
        assertEquals(HardwareBackend.GPU, resolver.activeBackend)
        assertEquals(listOf(HardwareBackend.GPU), factory.openAttempts.map { it.second })
        assertTrue(resolver.fallbackHistory.isEmpty())
    }

    @Test
    fun autoFallbackUsesNpuWhenGpuFailsAndAttachesTelemetry() = runTest {
        val factory = FakeBackendEngineFactory(
            FakeInferenceConfig(
                scriptedResponses = mapOf("ping" to listOf("pong", "!")),
                ttftMs = 25L,
                perTokenDelayMs = 10L,
                peakMemoryMb = 2400L
            )
        )
        factory.failBackend(
            backend = HardwareBackend.GPU,
            errorCode = "GPU_UNSUPPORTED",
            message = "GPU delegate unavailable on device"
        )
        val resolver = BackendResolver(factory)

        val result = resolver.load(testRequest(BackendPolicy.Auto()))

        assertTrue(result.isSuccess)
        assertEquals(HardwareBackend.NPU, result.getOrThrow())
        assertEquals(HardwareBackend.NPU, resolver.activeBackend)
        assertEquals(listOf(HardwareBackend.GPU, HardwareBackend.NPU), factory.openAttempts.map { it.second })

        assertEquals(1, resolver.fallbackHistory.size)
        val attempt = resolver.fallbackHistory.single()
        assertEquals(HardwareBackend.GPU, attempt.backend)
        assertEquals("GPU_UNSUPPORTED", attempt.errorCode)
        assertEquals("GPU delegate unavailable on device", attempt.message)

        val events = resolver.generateStream("ping", GenerationConfig()).toList()
        val tokens = events.filterIsInstance<TokenStreamEvent.Token>()
        val completed = events.filterIsInstance<TokenStreamEvent.Completed>().single()

        assertEquals(listOf("pong", "!"), tokens.map { it.text })
        assertEquals("pong!", completed.fullText)
        assertEquals(HardwareBackend.NPU, completed.telemetry.activeBackend)
        assertEquals(resolver.fallbackHistory, completed.telemetry.fallbackHistory)
        assertEquals(2400L, completed.telemetry.peakMemoryMb)
    }

    @Test
    fun autoPolicyReturnsFailureWhenAllBackendsFail() = runTest {
        val factory = FakeBackendEngineFactory()
        factory.failBackend(HardwareBackend.GPU, "GPU_ERR", "No Vulkan GPU")
        factory.failBackend(HardwareBackend.NPU, UnsupportedOperationException("No NPU"))
        factory.failBackend(HardwareBackend.CPU, IllegalStateException("Corrupt model bundle"))
        val resolver = BackendResolver(factory)

        val result = resolver.load(testRequest(BackendPolicy.Auto()))

        assertTrue(result.isFailure)
        assertNull(resolver.activeBackend)
        assertEquals(
            listOf(HardwareBackend.GPU, HardwareBackend.NPU, HardwareBackend.CPU),
            factory.openAttempts.map { it.second }
        )

        val error = assertIs<BackendUnavailableException>(result.exceptionOrNull())
        assertNull(error.requestedBackend)
        assertEquals(3, error.attempts.size)
        assertEquals(listOf(HardwareBackend.GPU, HardwareBackend.NPU, HardwareBackend.CPU), error.attempts.map { it.backend })
        assertEquals("GPU_ERR", error.attempts[0].errorCode)
        assertEquals("BACKEND_UNSUPPORTED", error.attempts[1].errorCode)
        assertEquals("INIT_FAILED", error.attempts[2].errorCode)
        assertEquals(error.attempts, resolver.fallbackHistory)

        val streamEvents = resolver.generateStream("hello", GenerationConfig()).toList()
        val failed = assertIs<TokenStreamEvent.Failed>(streamEvents.single())
        assertEquals(ActiveEngineManager.ENGINE_NOT_LOADED_CODE, failed.errorCode)
    }

    @Test
    fun strictPolicyFailsWithoutTryingFallbackBackends() = runTest {
        val factory = FakeBackendEngineFactory()
        factory.failBackend(HardwareBackend.NPU, "NPU_INIT_FAILED", "NNAPI initialization failed")
        val resolver = BackendResolver(factory)

        val result = resolver.load(testRequest(BackendPolicy.Strict(HardwareBackend.NPU)))

        assertTrue(result.isFailure)
        assertNull(resolver.activeBackend)
        assertEquals(listOf(HardwareBackend.NPU), factory.openAttempts.map { it.second })

        val error = assertIs<BackendUnavailableException>(result.exceptionOrNull())
        assertEquals(HardwareBackend.NPU, error.requestedBackend)
        assertEquals(1, error.attempts.size)
        assertEquals(HardwareBackend.NPU, error.attempts.single().backend)
        assertEquals("NPU_INIT_FAILED", error.attempts.single().errorCode)
        assertEquals("NNAPI initialization failed", error.attempts.single().message)
        assertEquals(error.attempts, resolver.fallbackHistory)
    }

    @Test
    fun generateStreamBeforeLoadOrAfterUnloadEmitsEngineNotLoaded() = runTest {
        val factory = FakeBackendEngineFactory()
        val resolver = BackendResolver(factory)

        val unloadedEvents = resolver.generateStream("hi", GenerationConfig()).toList()
        val unloadedFailed = assertIs<TokenStreamEvent.Failed>(unloadedEvents.single())
        assertEquals(ActiveEngineManager.ENGINE_NOT_LOADED_CODE, unloadedFailed.errorCode)

        factory.failBackend(HardwareBackend.GPU, "GPU_ERR", "No GPU")
        assertTrue(resolver.load(testRequest(BackendPolicy.Auto())).isSuccess)
        assertEquals(HardwareBackend.NPU, resolver.activeBackend)
        assertEquals(1, resolver.fallbackHistory.size)

        resolver.unload()

        assertNull(resolver.activeBackend)
        assertTrue(resolver.fallbackHistory.isEmpty())
        assertTrue(factory.createdEngines.single().isClosed)

        val afterUnloadEvents = resolver.generateStream("hi", GenerationConfig()).toList()
        val afterUnloadFailed = assertIs<TokenStreamEvent.Failed>(afterUnloadEvents.single())
        assertEquals(ActiveEngineManager.ENGINE_NOT_LOADED_CODE, afterUnloadFailed.errorCode)
    }

    @Test
    fun cancellationDuringOpenIsNotSwallowedAsFallback() = runTest {
        val factory = FakeBackendEngineFactory()
        factory.failBackend(HardwareBackend.GPU, CancellationException("Cancelled by caller"))
        val resolver = BackendResolver(factory)

        val deferred = async {
            resolver.load(testRequest(BackendPolicy.Auto()))
        }

        assertFailsWith<CancellationException> {
            deferred.await()
        }
        assertEquals(listOf(HardwareBackend.GPU), factory.openAttempts.map { it.second })
        assertNull(resolver.activeBackend)
    }
}
