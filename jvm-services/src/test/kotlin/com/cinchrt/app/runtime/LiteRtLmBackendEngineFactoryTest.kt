package com.cinchrt.app.runtime

import com.cinchrt.app.models.SecretTokenValidator
import com.cinchrt.shared.engine.BackendUnavailableException
import com.cinchrt.shared.engine.EngineException
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtLmBackendEngineFactoryTest {

    private class StubMemoryMonitor : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = 16_384L
        override fun deviceAvailableRamMb(): Long = 8_192L
        override fun currentProcessMemoryMb(): Long = 512L
    }

    private class StubSessionAdapter : LiteRtLmSessionAdapter {
        var closed: Boolean = false
            private set

        override fun streamResponse(prompt: String, config: GenerationConfig): Flow<String> = emptyFlow()

        override fun close() {
            closed = true
        }
    }

    private class FakeLiteRtLmClient(
        override val nativeLibraryDir: String = "/app/native",
        private val onOpen: (LiteRtLmEngineSpec) -> LiteRtLmSessionAdapter,
    ) : LiteRtLmClient {
        val recordedSpecs = mutableListOf<LiteRtLmEngineSpec>()

        override fun openSession(spec: LiteRtLmEngineSpec): LiteRtLmSessionAdapter {
            recordedSpecs += spec
            return onOpen(spec)
        }
    }

    private fun sampleRequest(
        policy: BackendPolicy = BackendPolicy.Auto(),
        cpuThreads: Int = 4,
        maxTokens: Int = 4096,
        cacheDir: String = "/tmp/cache",
    ) = EngineLoadRequest(
        modelId = "gemma-4-e2b",
        modelPath = "/models/gemma-4-e2b.litertlm",
        cacheDir = cacheDir,
        backendPolicy = policy,
        maxTokens = maxTokens,
        cpuThreads = cpuThreads,
    )

    @Test
    fun `toBackendSpec maps NPU GPU and clamps CPU thread count to at least 1`() {
        assertEquals(
            LiteRtLmBackendSpec.Npu("/native/arm64"),
            LiteRtLmBackendEngineFactory.toBackendSpec(
                backend = HardwareBackend.NPU,
                cpuThreads = 4,
                nativeLibraryDir = "/native/arm64",
            ),
        )
        assertEquals(
            LiteRtLmBackendSpec.Gpu,
            LiteRtLmBackendEngineFactory.toBackendSpec(
                backend = HardwareBackend.GPU,
                cpuThreads = 4,
                nativeLibraryDir = "/native/arm64",
            ),
        )
        assertEquals(
            LiteRtLmBackendSpec.Cpu(threadCount = 8),
            LiteRtLmBackendEngineFactory.toBackendSpec(
                backend = HardwareBackend.CPU,
                cpuThreads = 8,
                nativeLibraryDir = "",
            ),
        )
        assertEquals(
            LiteRtLmBackendSpec.Cpu(threadCount = 1),
            LiteRtLmBackendEngineFactory.toBackendSpec(
                backend = HardwareBackend.CPU,
                cpuThreads = 0,
                nativeLibraryDir = "",
            ),
        )
    }

    @Test
    fun `maps OOM LiteRtLmSdkException UnsatisfiedLinkError and generic failures cleanly`() = runTest {
        val oomClient = FakeLiteRtLmClient { throw OutOfMemoryError("Direct buffer OOM") }
        val oomFactory = LiteRtLmBackendEngineFactory(oomClient, StubMemoryMonitor())
        val oomError = runCatching {
            oomFactory.open(sampleRequest(), HardwareBackend.GPU)
        }.exceptionOrNull() as EngineException
        assertEquals("OUT_OF_MEMORY", oomError.errorCode)
        assertEquals("Direct buffer OOM", oomError.message)

        val jniClient = FakeLiteRtLmClient { throw LiteRtLmSdkException("Dawn D3D12 init error") }
        val jniFactory = LiteRtLmBackendEngineFactory(jniClient, StubMemoryMonitor())
        val jniError = runCatching {
            jniFactory.open(sampleRequest(), HardwareBackend.GPU)
        }.exceptionOrNull() as EngineException
        assertEquals("GPU_UNAVAILABLE", jniError.errorCode)
        assertEquals("Dawn D3D12 init error", jniError.message)

        val linkClient = FakeLiteRtLmClient { throw UnsatisfiedLinkError("liblitertlm_jni.so missing") }
        val linkFactory = LiteRtLmBackendEngineFactory(linkClient, StubMemoryMonitor())
        val linkError = runCatching {
            linkFactory.open(sampleRequest(), HardwareBackend.NPU)
        }.exceptionOrNull() as EngineException
        assertEquals("NPU_UNAVAILABLE", linkError.errorCode)
        assertEquals("liblitertlm_jni.so missing", linkError.message)

        val genericClient = FakeLiteRtLmClient { throw IllegalStateException("Corrupt model header") }
        val genericFactory = LiteRtLmBackendEngineFactory(genericClient, StubMemoryMonitor())
        val genericError = runCatching {
            genericFactory.open(sampleRequest(), HardwareBackend.CPU)
        }.exceptionOrNull() as EngineException
        assertEquals("INIT_FAILED", genericError.errorCode)
        assertEquals("Corrupt model header", genericError.message)
    }

    @Test
    fun publishesRequestedWindowWithoutClaimingNativeEnforcement() = runTest {
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(FakeLiteRtLmClient { StubSessionAdapter() }, StubMemoryMonitor())
        )
        assertNull(engine.contextCapabilities)
        engine.load(sampleRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU), maxTokens = 4096)).getOrThrow()
        val profile = checkNotNull(engine.contextCapabilities)
        assertEquals(4096, profile.contextWindowRequested)
        assertEquals("CPU", profile.inferenceBackendId)
        assertNull(profile.contextWindowVerified)
        assertNull(profile.contextWindowSimulated)
        assertNull(profile.countTokens)
        assertEquals(com.cinchrt.shared.engine.GenerationControl.UNVERIFIED, profile.generationControl)
        engine.unload()
        assertNull(engine.contextCapabilities)
    }

    @Test
    fun `records FallbackAttempt chain when GPU and NPU fail before CPU succeeds`() = runTest {
        val cpuSession = StubSessionAdapter()
        val client = FakeLiteRtLmClient { spec ->
            when (spec.backend) {
                LiteRtLmBackendSpec.Gpu -> throw UnsatisfiedLinkError("dxcompiler.dll missing")
                is LiteRtLmBackendSpec.Npu -> throw LiteRtLmSdkException("Hexagon HTP unsupported")
                is LiteRtLmBackendSpec.Cpu -> cpuSession
            }
        }
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(client, StubMemoryMonitor()),
        )

        val result = engine.load(sampleRequest(policy = BackendPolicy.Auto(), maxTokens = 0, cacheDir = "   "))
        assertEquals(HardwareBackend.CPU, result.getOrThrow())
        assertEquals(HardwareBackend.CPU, engine.activeBackend)
        assertEquals(
            listOf(
                FallbackAttempt(HardwareBackend.GPU, "GPU_UNAVAILABLE", "dxcompiler.dll missing"),
                FallbackAttempt(HardwareBackend.NPU, "NPU_UNAVAILABLE", "Hexagon HTP unsupported"),
            ),
            engine.fallbackHistory,
        )
        assertNull(client.recordedSpecs.last().maxNumTokens)
        assertNull(client.recordedSpecs.last().cacheDir)

        engine.unload()
        assertTrue(cpuSession.closed)
    }

    @Test
    fun `exhausting all backends throws BackendUnavailableException with all FallbackAttempts`() = runTest {
        val client = FakeLiteRtLmClient { spec ->
            when (spec.backend) {
                LiteRtLmBackendSpec.Gpu -> throw LiteRtLmSdkException("no gpu")
                is LiteRtLmBackendSpec.Npu -> throw UnsatisfiedLinkError("no npu")
                is LiteRtLmBackendSpec.Cpu -> throw OutOfMemoryError("cpu oom")
            }
        }
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(client, StubMemoryMonitor()),
        )

        val failure = engine.load(sampleRequest(policy = BackendPolicy.Auto())).exceptionOrNull()
        assertTrue(failure is BackendUnavailableException)
        val unavailable = failure as BackendUnavailableException
        assertEquals(3, unavailable.attempts.size)
        assertEquals(listOf("GPU_UNAVAILABLE", "NPU_UNAVAILABLE", "OUT_OF_MEMORY"), unavailable.attempts.map { it.errorCode })
    }

    @Test
    fun `SecretTokenValidator enforces printable ASCII bounds masks and redacts tokens safely`() {
        assertNull(SecretTokenValidator.normalizeOrNull("   \t\n  "))
        assertEquals("hf_validToken123!", SecretTokenValidator.normalizeOrNull("  hf_validToken123!  "))

        val badTokens = listOf(
            "tok\nnewline",
            "tok\rreturn",
            "tok\u0000nul",
            "tok with space",
            "tok\u0080nonascii",
        )
        for (bad in badTokens) {
            val error = runCatching { SecretTokenValidator.normalizeOrNull(bad, "Invalid token") }.exceptionOrNull()
            assertTrue("Expected IllegalArgumentException for bad token", error is IllegalArgumentException)
            assertEquals("Invalid token", error?.message)
            assertFalse(error?.message.orEmpty().contains(bad))
        }

        val raw = "Authorization: Bearer abc123 X-API-Key: key_999 X-Subscription-Token: sub_888 https://user:pass@host/repo hf_SecretToken12345"
        val redacted = SecretTokenValidator.redactSecrets(raw, activeSecrets = listOf("customSecret"))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("key_999"))
        assertFalse(redacted.contains("sub_888"))
        assertFalse(redacted.contains("user:pass"))
        assertFalse(redacted.contains("hf_SecretToken12345"))
        assertTrue(redacted.contains(SecretTokenValidator.REDACTED_MARKER))

        assertNull(SecretTokenValidator.maskSecret(null))
        assertNull(SecretTokenValidator.maskSecret("   "))
        assertEquals("••••••••", SecretTokenValidator.maskSecret("short8"))
        assertEquals("hf_••••••6789", SecretTokenValidator.maskSecret("hf_abcdef123456789".dropLast(1) + "6789"))
    }
}
