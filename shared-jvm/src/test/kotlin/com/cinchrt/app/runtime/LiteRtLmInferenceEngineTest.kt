package com.cinchrt.app.runtime

import com.cinchrt.shared.engine.BackendUnavailableException
import com.cinchrt.shared.engine.EngineException
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LiteRtLmInferenceEngineTest {

    private class FakeMemoryMonitor(
        private val samples: List<Long> = listOf(512L),
    ) : DeviceMemoryMonitor {
        private var index = 0
        val sampleThreadNames = CopyOnWriteArrayList<String>()

        override fun deviceTotalRamMb(): Long = 12_288L
        override fun deviceAvailableRamMb(): Long = 6_144L
        override fun currentProcessMemoryMb(): Long {
            sampleThreadNames += Thread.currentThread().name
            val value = samples[index.coerceAtMost(samples.lastIndex)]
            if (index < samples.lastIndex) index += 1
            return value
        }
    }

    private class SpyLiteRtLmSession(
        val config: LiteRtLmEngineSpec,
        private val chunks: List<String> = listOf("fun", " main", "() {}"),
        private val structuredChunks: List<LiteRtLmStreamChunk>? = null,
        private val delayPerChunkMs: Long = 0L,
        private val suspendForever: Boolean = false,
        private val onStreamStarted: CompletableDeferred<Unit>? = null,
        private val streamError: Throwable? = null,
        private val benchmarkSnapshot: LiteRtLmBenchmarkSnapshot? = null,
        private val onEachChunk: (() -> Unit)? = null,
        private val onClose: () -> Unit = {},
    ) : LiteRtLmSessionAdapter {

        val capturedGenerationConfigs = CopyOnWriteArrayList<GenerationConfig>()

        @Volatile
        var closed: Boolean = false
            private set

        @Volatile
        var closeThreadName: String? = null
            private set

        @Volatile
        var streamThreadName: String? = null
            private set

        @Volatile
        var benchmarkThreadName: String? = null
            private set

        @Volatile
        var streamCancelled: Boolean = false
            private set

        override fun streamResponse(prompt: String, config: GenerationConfig): Flow<String> = flow {
            capturedGenerationConfigs += config
            streamThreadName = Thread.currentThread().name
            try {
                if (suspendForever) {
                    emit("first")
                    onStreamStarted?.complete(Unit)
                    awaitCancellation()
                }
                for (chunk in chunks) {
                    if (delayPerChunkMs > 0L) {
                        delay(delayPerChunkMs)
                    }
                    onEachChunk?.invoke()
                    emit(chunk)
                }
                streamError?.let { throw it }
            } catch (e: CancellationException) {
                streamCancelled = true
                throw e
            }
        }

        override fun streamChunks(prompt: String, config: GenerationConfig): Flow<LiteRtLmStreamChunk> {
            val overrideChunks = structuredChunks ?: return super.streamChunks(prompt, config)
            return flow {
                capturedGenerationConfigs += config
                streamThreadName = Thread.currentThread().name
                try {
                    for (chunk in overrideChunks) {
                        if (delayPerChunkMs > 0L) {
                            delay(delayPerChunkMs)
                        }
                        onEachChunk?.invoke()
                        emit(chunk)
                    }
                    streamError?.let { throw it }
                } catch (e: CancellationException) {
                    streamCancelled = true
                    throw e
                }
            }
        }

        override fun lastBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot? {
            benchmarkThreadName = Thread.currentThread().name
            return benchmarkSnapshot
        }

        override fun close() {
            if (!closed) {
                closed = true
                closeThreadName = Thread.currentThread().name
                onClose()
            }
        }
    }

    private class SpyLiteRtLmClient(
        override val nativeLibraryDir: String = "/data/app/com.cinchrt.app/lib/arm64",
        private val sessionFactory: (LiteRtLmEngineSpec) -> SpyLiteRtLmSession = { config ->
            SpyLiteRtLmSession(config)
        },
    ) : LiteRtLmClient {

        val openedConfigs = mutableListOf<LiteRtLmEngineSpec>()
        val openThreads = mutableListOf<String>()
        val createdSessions = mutableListOf<SpyLiteRtLmSession>()
        val failingBackends = mutableMapOf<Class<out LiteRtLmBackendSpec>, Throwable>()

        override fun openSession(spec: LiteRtLmEngineSpec): LiteRtLmSessionAdapter {
            openedConfigs += spec
            openThreads += Thread.currentThread().name
            failingBackends[spec.backend::class.java]?.let { throw it }
            return sessionFactory(spec).also { createdSessions += it }
        }
    }

    private fun testRequest(
        modelId: String = "qwen-coder-3b",
        policy: BackendPolicy = BackendPolicy.Auto(),
        cpuThreads: Int = 6,
        maxTokens: Int = 2048,
    ): EngineLoadRequest = EngineLoadRequest(
        modelId = modelId,
        modelPath = "/data/user/0/com.cinchrt.app/files/models/$modelId.litertlm",
        cacheDir = "/data/user/0/com.cinchrt.app/cache",
        backendPolicy = policy,
        maxTokens = maxTokens,
        cpuThreads = cpuThreads,
    )

    private fun namedIoDispatcher(prefix: String): ExecutorCoroutineDispatcher {
        val counter = AtomicInteger(0)
        return Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "$prefix-${counter.incrementAndGet()}")
        }.asCoroutineDispatcher()
    }

    @Test
    fun mapsNpuGpuCpuBackendsAndPassesNativeLibraryDir() = runTest {
        val client = SpyLiteRtLmClient(nativeLibraryDir = "/vendor/app/cinchrt/lib/arm64")
        val factory = LiteRtLmBackendEngineFactory(
            client = client,
            memoryMonitor = FakeMemoryMonitor(),
        )
        val engine = LiteRtLmInferenceEngine(factory)

        assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.NPU))).isSuccess)
        assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.GPU))).isSuccess)
        assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU), cpuThreads = 6)).isSuccess)
        engine.unload()

        assertEquals(3, client.openedConfigs.size)

        val npuConfig = client.openedConfigs[0]
        assertTrue(npuConfig.backend is LiteRtLmBackendSpec.Npu)
        assertEquals("/vendor/app/cinchrt/lib/arm64", (npuConfig.backend as LiteRtLmBackendSpec.Npu).nativeLibraryDir)
        assertEquals(2048, npuConfig.maxNumTokens)
        assertEquals("/data/user/0/com.cinchrt.app/cache", npuConfig.cacheDir)

        val gpuConfig = client.openedConfigs[1]
        assertTrue(gpuConfig.backend is LiteRtLmBackendSpec.Gpu)

        val cpuConfig = client.openedConfigs[2]
        assertTrue(cpuConfig.backend is LiteRtLmBackendSpec.Cpu)
        assertEquals(6, (cpuConfig.backend as LiteRtLmBackendSpec.Cpu).threadCount)
    }

    @Test
    fun initializeStreamAndCloseRunOnIoDispatcher() = runTest {
        val ioDispatcher = namedIoDispatcher("cinchrt-io")
        try {
            val callerThread = Thread.currentThread().name
            val client = SpyLiteRtLmClient()
            val factory = LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(),
                ioDispatcher = ioDispatcher,
            )
            val engine = LiteRtLmInferenceEngine(factory)

            val loadResult = engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU)))
            assertTrue(loadResult.isSuccess)

            val events = engine.generateStream("write hello world", GenerationConfig()).toList()
            assertTrue(events.last() is TokenStreamEvent.Completed)

            engine.unload()

            val session = client.createdSessions.single()
            assertTrue(client.openThreads.single().startsWith("cinchrt-io-"))
            assertTrue(session.streamThreadName!!.startsWith("cinchrt-io-"))
            assertTrue(session.closeThreadName!!.startsWith("cinchrt-io-"))
            assertTrue(client.openThreads.single() != callerThread)
            assertTrue(session.closed)
        } finally {
            ioDispatcher.close()
        }
    }

    @Test
    fun memorySamplingAndBenchmarkReadsDuringStreamRunOnIoDispatcher() = runTest {
        val ioDispatcher = namedIoDispatcher("cinchrt-io")
        val collectorDispatcher = namedIoDispatcher("collector-main")
        try {
            val memoryMonitor = FakeMemoryMonitor(listOf(512L, 640L, 720L))
            val client = SpyLiteRtLmClient()
            val factory = LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = memoryMonitor,
                ioDispatcher = ioDispatcher,
            )
            val engine = LiteRtLmInferenceEngine(factory)

            assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

            val collectThreadNames = mutableListOf<String>()
            val events = mutableListOf<TokenStreamEvent>()
            withContext(collectorDispatcher) {
                engine.generateStream("write hello world", GenerationConfig()).collect { event ->
                    collectThreadNames += Thread.currentThread().name
                    events += event
                }
            }
            assertTrue(events.last() is TokenStreamEvent.Completed)

            engine.unload()

            val session = client.createdSessions.single()
            assertTrue(memoryMonitor.sampleThreadNames.isNotEmpty())
            assertTrue(memoryMonitor.sampleThreadNames.all { it.startsWith("cinchrt-io-") })
            assertTrue(memoryMonitor.sampleThreadNames.none { it.startsWith("collector-main-") })
            assertTrue(session.benchmarkThreadName!!.startsWith("cinchrt-io-"))
            assertTrue(collectThreadNames.isNotEmpty())
            assertTrue(collectThreadNames.all { it.startsWith("collector-main-") })
        } finally {
            collectorDispatcher.close()
            ioDispatcher.close()
        }
    }

    @Test
    fun autoPolicySelectsGpuFirstWhenHealthy() = runTest {
        val client = SpyLiteRtLmClient()
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(),
            ),
        )

        val result = engine.load(testRequest(policy = BackendPolicy.Auto()))
        assertTrue(result.isSuccess)
        assertEquals(HardwareBackend.GPU, result.getOrThrow())
        assertEquals(HardwareBackend.GPU, engine.activeBackend)
        assertTrue(engine.fallbackHistory.isEmpty())
        assertEquals(1, client.openedConfigs.size)
        assertTrue(client.openedConfigs.single().backend is LiteRtLmBackendSpec.Gpu)
    }

    @Test
    fun autoPolicyFallsBackFromGpuToNpuAndRecordsFallbackHistory() = runTest {
        val client = SpyLiteRtLmClient(
            sessionFactory = { config ->
                SpyLiteRtLmSession(
                    config = config,
                    chunks = listOf("val ", "x = 1"),
                    benchmarkSnapshot = LiteRtLmBenchmarkSnapshot(
                        timeToFirstTokenMs = 42L,
                        prefillTokens = 12,
                        prefillTokensPerSec = 285.7,
                        decodeTokens = 2,
                        decodeTokensPerSec = 50.0,
                    ),
                )
            },
        )
        client.failingBackends[LiteRtLmBackendSpec.Gpu::class.java] =
            EngineException("GPU_UNSUPPORTED", "Vulkan/OpenCL GPU delegate unavailable")

        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(listOf(600L, 950L, 1100L)),
            ),
        )

        val result = engine.load(testRequest(policy = BackendPolicy.Auto()))
        assertTrue(result.isSuccess)
        assertEquals(HardwareBackend.NPU, result.getOrThrow())
        assertEquals(HardwareBackend.NPU, engine.activeBackend)
        assertEquals(1, engine.fallbackHistory.size)
        assertEquals(HardwareBackend.GPU, engine.fallbackHistory.single().backend)
        assertEquals("GPU_UNSUPPORTED", engine.fallbackHistory.single().errorCode)

        val events = engine.generateStream("define x", GenerationConfig()).toList()
        val tokens = events.filterIsInstance<TokenStreamEvent.Token>()
        val completed = events.filterIsInstance<TokenStreamEvent.Completed>().single()

        assertEquals(listOf("val ", "x = 1"), tokens.map { it.text })
        assertEquals("val x = 1", completed.fullText)
        assertEquals(HardwareBackend.NPU, completed.telemetry.activeBackend)
        assertEquals(engine.fallbackHistory, completed.telemetry.fallbackHistory)
        assertEquals(42L, completed.telemetry.ttftMs)
        assertEquals(12, completed.telemetry.prefillTokens)
        assertEquals(285.7, completed.telemetry.prefillTokensPerSec, 0.01)
        assertEquals(2, completed.telemetry.decodeTokens)
        assertEquals(50.0, completed.telemetry.decodeTokensPerSec, 0.01)
        assertEquals(1100L, completed.telemetry.peakMemoryMb)
    }

    @Test
    fun estimatesTelemetryAndSamplesPeakMemoryWhenSdkSnapshotAbsent() = runTest {
        val fakeClock = AtomicLong(1_000L)
        val client = SpyLiteRtLmClient(
            sessionFactory = { config ->
                SpyLiteRtLmSession(
                    config = config,
                    chunks = listOf("a", "b", "c", "d"),
                    benchmarkSnapshot = null,
                    onEachChunk = { fakeClock.addAndGet(50L) },
                )
            },
        )
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(listOf(700L, 1_400L, 1_250L)),
                clockMs = { fakeClock.get() },
            ),
        )

        assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)
        val events = engine.generateStream("one two three four", GenerationConfig()).toList()
        val completed = events.filterIsInstance<TokenStreamEvent.Completed>().single()

        assertEquals("abcd", completed.fullText)
        assertEquals(50L, completed.telemetry.ttftMs)
        assertEquals(4, completed.telemetry.prefillTokens)
        assertEquals(80.0, completed.telemetry.prefillTokensPerSec, 0.1)
        assertEquals(4, completed.telemetry.decodeTokens)
        assertEquals(200L, completed.telemetry.totalLatencyMs)
        assertTrue(completed.telemetry.decodeTokensPerSec > 0.0)
        assertEquals(1_400L, completed.telemetry.peakMemoryMb)
    }

    @Test
    fun strictNpuFailureNeverDowngradesToGpuOrCpu() = runTest {
        val client = SpyLiteRtLmClient()
        client.failingBackends[LiteRtLmBackendSpec.Npu::class.java] =
            EngineException("NPU_INIT_FAILED", "NPU initialization failed")

        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(),
            ),
        )

        val result = engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.NPU)))
        assertTrue(result.isFailure)
        assertNull(engine.activeBackend)
        assertEquals(1, client.openedConfigs.size)
        assertTrue(client.openedConfigs.single().backend is LiteRtLmBackendSpec.Npu)

        val error = result.exceptionOrNull() as BackendUnavailableException
        assertEquals(HardwareBackend.NPU, error.requestedBackend)
        assertEquals("NPU_INIT_FAILED", error.attempts.single().errorCode)
    }

    @Test
    fun midStreamCancellationCancelsSessionAndKeepsEngineHealthy() = runTest {
        val client = SpyLiteRtLmClient(
            sessionFactory = { config ->
                SpyLiteRtLmSession(
                    config = config,
                    chunks = listOf("t1", "t2", "t3", "t4"),
                    delayPerChunkMs = 20L,
                )
            },
        )
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(),
            ),
        )

        assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.GPU))).isSuccess)

        val partial = engine.generateStream("code", GenerationConfig()).take(2).toList()
        assertEquals(2, partial.size)

        val session = client.createdSessions.single()
        assertTrue(session.streamCancelled)
        assertTrue(!session.closed)

        engine.unload()
        assertTrue(session.closed)
        assertNull(engine.activeBackend)
    }

    @Test
    fun sdkExceptionDuringOpenMapsToBackendUnavailableAndTriggersFallback() = runTest {
        val client = SpyLiteRtLmClient()
        client.failingBackends[LiteRtLmBackendSpec.Gpu::class.java] =
            LiteRtLmSdkException("GPU delegate JNI init failed")

        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(),
            ),
        )

        val result = engine.load(testRequest(policy = BackendPolicy.Auto()))
        assertTrue(result.isSuccess)
        assertEquals(HardwareBackend.NPU, result.getOrThrow())
        assertEquals("GPU_UNAVAILABLE", engine.fallbackHistory.single().errorCode)
        assertEquals("GPU delegate JNI init failed", engine.fallbackHistory.single().message)
    }

    @Test
    fun jniStreamFailureEmitsFailedTokenEventWithoutCrashing() = runTest {
        val client = SpyLiteRtLmClient(
            sessionFactory = { config ->
                SpyLiteRtLmSession(
                    config = config,
                    chunks = listOf("partial"),
                    streamError = LiteRtLmSdkException("Native decode failure"),
                )
            },
        )
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(),
            ),
        )

        assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.GPU))).isSuccess)
        val events = engine.generateStream("prompt", GenerationConfig()).toList()
        val failed = events.filterIsInstance<TokenStreamEvent.Failed>().single()
        assertEquals("INFERENCE_FAILED", failed.errorCode)
        assertEquals("Native decode failure", failed.message)
    }

    @Test
    fun unloadAndModelSwitchDeterministicallyClosePreviousSessionBeforeNextOpen() = runTest {
        val ioDispatcher = namedIoDispatcher("switch-io")
        try {
            val timeline = mutableListOf<String>()
            val streamStarted = CompletableDeferred<Unit>()
            val firstCloseStarted = CompletableDeferred<Unit>()
            val allowFirstCloseToFinish = CompletableDeferred<Unit>()

            val client = SpyLiteRtLmClient(
                sessionFactory = { config ->
                    val modelName = config.modelPath.substringAfterLast('/')
                    val isFirst = modelName.startsWith("model-a")
                    timeline += "open:$modelName"
                    SpyLiteRtLmSession(
                        config = config,
                        suspendForever = isFirst,
                        onStreamStarted = if (isFirst) streamStarted else null,
                        onClose = {
                            timeline += "close_start:$modelName"
                            if (isFirst) {
                                firstCloseStarted.complete(Unit)
                                while (!allowFirstCloseToFinish.isCompleted) {
                                    Thread.sleep(5)
                                }
                            }
                            timeline += "close_end:$modelName"
                        },
                    )
                },
            )

            val engine = LiteRtLmInferenceEngine(
                LiteRtLmBackendEngineFactory(
                    client = client,
                    memoryMonitor = FakeMemoryMonitor(),
                    ioDispatcher = ioDispatcher,
                ),
            )

            assertTrue(engine.load(testRequest(modelId = "model-a", policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)
            val firstSession = client.createdSessions[0]

            val activeStreamJob = launch {
                engine.generateStream("long prompt", GenerationConfig()).collect { }
            }
            streamStarted.await()

            val switchDeferred = async {
                engine.load(testRequest(modelId = "model-b", policy = BackendPolicy.Strict(HardwareBackend.GPU)))
            }

            firstCloseStarted.await()
            assertTrue(firstSession.streamCancelled)
            assertEquals(1, client.createdSessions.size)

            allowFirstCloseToFinish.complete(Unit)
            assertTrue(switchDeferred.await().isSuccess)
            activeStreamJob.join()

            assertEquals(
                listOf(
                    "open:model-a.litertlm",
                    "close_start:model-a.litertlm",
                    "close_end:model-a.litertlm",
                    "open:model-b.litertlm",
                ),
                timeline,
            )
            assertTrue(firstSession.closed)
            assertEquals(HardwareBackend.GPU, engine.activeBackend)

            engine.unload()
            assertTrue(client.createdSessions[1].closed)
            assertNull(engine.activeBackend)
        } finally {
            ioDispatcher.close()
        }
    }

    @Test
    fun streamsThinkingTokensToolCallEventsAndExcludesThoughtTextFromCompletedOutput() = runTest {
        val fakeClock = AtomicLong(2_000L)
        val toolArgs = buildJsonObject {
            put("path", JsonPrimitive("app/build.gradle.kts"))
            put("maxLines", JsonPrimitive(50))
        }
        val client = SpyLiteRtLmClient(
            sessionFactory = { config ->
                SpyLiteRtLmSession(
                    config = config,
                    structuredChunks = listOf(
                        LiteRtLmStreamChunk.Thought(""),
                        LiteRtLmStreamChunk.Thought("Analyzing request..."),
                        LiteRtLmStreamChunk.ToolCall(LiteRtLmToolCallDto(name = "read_file", arguments = toolArgs)),
                        LiteRtLmStreamChunk.Text("Found "),
                        LiteRtLmStreamChunk.Text("dependency."),
                    ),
                    onEachChunk = { fakeClock.addAndGet(25L) },
                )
            },
        )
        val engine = LiteRtLmInferenceEngine(
            LiteRtLmBackendEngineFactory(
                client = client,
                memoryMonitor = FakeMemoryMonitor(listOf(600L, 750L, 800L)),
                clockMs = { fakeClock.get() },
            ),
        )

        assertTrue(engine.load(testRequest(policy = BackendPolicy.Strict(HardwareBackend.CPU))).isSuccess)

        val generationConfig = GenerationConfig(
            maxOutputTokens = 1024,
            temperature = 0.3f,
            topK = 32,
            enableThinking = true,
            thinkingTokenBudget = 1024,
        )
        val events = engine.generateStream("inspect build file", generationConfig).toList()

        val session = client.createdSessions.single()
        assertEquals(listOf(generationConfig), session.capturedGenerationConfigs)

        assertEquals(
            listOf(
                TokenStreamEvent.ThinkingToken(text = "Analyzing request...", elapsedMs = 50L),
                TokenStreamEvent.ToolCallEvent(toolName = "read_file", arguments = toolArgs),
                TokenStreamEvent.Token(text = "Found ", elapsedMs = 100L),
                TokenStreamEvent.Token(text = "dependency.", elapsedMs = 125L),
            ),
            events.dropLast(1),
        )

        val completed = events.last() as TokenStreamEvent.Completed
        assertEquals("Found dependency.", completed.fullText)
        assertEquals(2, completed.telemetry.decodeTokens)
        assertEquals(100L, completed.telemetry.ttftMs)
        assertEquals(800L, completed.telemetry.peakMemoryMb)
    }
}
