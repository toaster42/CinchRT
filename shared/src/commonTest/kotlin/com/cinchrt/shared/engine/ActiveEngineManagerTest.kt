package com.cinchrt.shared.engine

import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveEngineManagerTest {

    private fun testRequest(modelId: String, backend: HardwareBackend): EngineLoadRequest =
        EngineLoadRequest(
            modelId = modelId,
            modelPath = "/models/$modelId.litertlm",
            cacheDir = "/cache",
            backendPolicy = BackendPolicy.Strict(backend)
        )

    @Test
    fun previousEngineCloseCompletesBeforeNextEngineOpenBegins() = runTest {
        val events = mutableListOf<String>()
        val firstCloseStarted = CompletableDeferred<Unit>()
        val allowFirstCloseFinish = CompletableDeferred<Unit>()

        val manager = ActiveEngineManager()

        val firstEngine = object : LoadedBackendEngine {
            override val backend = HardwareBackend.NPU
            override fun generateStream(prompt: String, config: GenerationConfig) =
                flow<TokenStreamEvent> {}

            override suspend fun close() {
                events += "first_close_start"
                firstCloseStarted.complete(Unit)
                allowFirstCloseFinish.await()
                events += "first_close_end"
            }
        }

        val secondEngine = object : LoadedBackendEngine {
            override val backend = HardwareBackend.GPU
            override fun generateStream(prompt: String, config: GenerationConfig) =
                flow<TokenStreamEvent> {}

            override suspend fun close() {
                events += "second_close"
            }
        }

        manager.replace {
            events += "first_open"
            firstEngine
        }

        val secondLoadJob = async {
            manager.replace {
                events += "second_open"
                secondEngine
            }
        }

        firstCloseStarted.await()
        assertEquals(listOf("first_open", "first_close_start"), events)

        allowFirstCloseFinish.complete(Unit)
        secondLoadJob.await()

        assertEquals(
            listOf("first_open", "first_close_start", "first_close_end", "second_open"),
            events
        )
        assertEquals(HardwareBackend.GPU, manager.activeBackend)
    }

    @Test
    fun concurrentLoadsSerializeAndNeverOverlapActiveEngines() = runTest {
        val manager = ActiveEngineManager()
        val timeline = mutableListOf<String>()
        var openCount = 0

        val factory = object : BackendEngineFactory {
            override suspend fun open(
                request: EngineLoadRequest,
                backend: HardwareBackend
            ): LoadedBackendEngine {
                val id = ++openCount
                timeline += "open_start:$id:${request.modelId}"
                delay(20L)
                timeline += "open_end:$id:${request.modelId}"
                return object : LoadedBackendEngine {
                    override val backend: HardwareBackend = backend
                    override fun generateStream(prompt: String, config: GenerationConfig) =
                        flow<TokenStreamEvent> {}

                    override suspend fun close() {
                        timeline += "close_start:$id:${request.modelId}"
                        delay(15L)
                        timeline += "close_end:$id:${request.modelId}"
                    }
                }
            }
        }

        val jobs = (1..4).map { index ->
            async {
                manager.open(
                    factory = factory,
                    request = testRequest("model-$index", HardwareBackend.GPU),
                    backend = HardwareBackend.GPU
                )
            }
        }
        jobs.awaitAll()

        // Verify strict ordering: every open_start after the first occurs only after previous close_end.
        var activeCount = 0
        for (entry in timeline) {
            when {
                entry.startsWith("open_start:") -> {
                    assertEquals(0, activeCount, "Expected previous engine closed before $entry; timeline=$timeline")
                    activeCount += 1
                }
                entry.startsWith("close_end:") -> {
                    activeCount -= 1
                    assertEquals(0, activeCount)
                }
            }
        }
        assertEquals(1, activeCount)

        manager.unload()
        assertNull(manager.activeEngine)
    }

    @Test
    fun closeCompletesInsideNonCancellableWhenCallerCancelled() = runTest {
        val manager = ActiveEngineManager()
        val closeStarted = CompletableDeferred<Unit>()
        val allowCloseFinish = CompletableDeferred<Unit>()
        var closeCompleted = false
        var nextOpenCalled = false

        manager.replace {
            object : LoadedBackendEngine {
                override val backend = HardwareBackend.CPU
                override fun generateStream(prompt: String, config: GenerationConfig) =
                    flow<TokenStreamEvent> {}

                override suspend fun close() {
                    closeStarted.complete(Unit)
                    allowCloseFinish.await()
                    closeCompleted = true
                }
            }
        }

        val replaceJob = launch {
            manager.replace {
                nextOpenCalled = true
                object : LoadedBackendEngine {
                    override val backend = HardwareBackend.GPU
                    override fun generateStream(prompt: String, config: GenerationConfig) =
                        flow<TokenStreamEvent> {}

                    override suspend fun close() = Unit
                }
            }
        }

        closeStarted.await()
        replaceJob.cancel()
        runCurrent()

        // Close must still complete even though caller job was cancelled.
        allowCloseFinish.complete(Unit)
        replaceJob.join()

        assertTrue(closeCompleted)
        assertTrue(!nextOpenCalled)
        assertNull(manager.activeEngine)
    }

    @Test
    fun midStreamCancellationCleansUpAndPreservesHealthyEngineState() = runTest {
        val manager = ActiveEngineManager()
        val factory = FakeBackendEngineFactory(
            FakeInferenceConfig(
                scriptedResponses = mapOf("code" to listOf("t1", "t2", "t3", "t4", "t5")),
                ttftMs = 10L,
                perTokenDelayMs = 20L
            )
        )
        val loaded = manager.open(factory, testRequest("qwen", HardwareBackend.GPU), HardwareBackend.GPU)
        val fakeLoaded = assertIs<FakeLoadedBackendEngine>(loaded)

        // Collect only 2 tokens then cancel via Flow.take(2)
        val partial = manager.streamFromActive("code", GenerationConfig()).take(2).toList()
        assertEquals(2, partial.size)
        assertEquals(1, fakeLoaded.cancelledStreams)
        assertTrue(!fakeLoaded.isClosed)
        assertEquals(HardwareBackend.GPU, manager.activeBackend)

        // Subsequent full stream still succeeds cleanly.
        val full = manager.streamFromActive("code", GenerationConfig()).toList()
        val completed = full.filterIsInstance<TokenStreamEvent.Completed>().single()
        assertEquals("t1t2t3t4t5", completed.fullText)
        assertEquals(1, fakeLoaded.completedStreams)

        manager.unload()
        assertTrue(fakeLoaded.isClosed)
        assertNull(manager.activeEngine)
    }

    @Test
    fun unloadDuringActiveStreamCancelsStreamBeforeClosingEngine() = runTest {
        val manager = ActiveEngineManager()
        val lifecycleEvents = mutableListOf<String>()
        val streamStarted = CompletableDeferred<Unit>()

        manager.replace {
            object : LoadedBackendEngine {
                override val backend = HardwareBackend.NPU
                override fun generateStream(prompt: String, config: GenerationConfig) = flow {
                    try {
                        emit(TokenStreamEvent.Token("chunk-1", 5L))
                        streamStarted.complete(Unit)
                        delay(10_000L)
                        emit(TokenStreamEvent.Token("chunk-2", 10_005L))
                    } catch (e: CancellationException) {
                        lifecycleEvents += "stream_cancelled"
                        throw e
                    }
                }

                override suspend fun close() {
                    lifecycleEvents += "engine_closed"
                }
            }
        }

        val streamJob = launch {
            assertFailsWith<CancellationException> {
                manager.streamFromActive("hello", GenerationConfig()).collect()
            }
        }

        streamStarted.await()
        manager.unload()
        streamJob.join()

        assertEquals(listOf("stream_cancelled", "engine_closed"), lifecycleEvents)
        assertNull(manager.activeEngine)
    }

    @Test
    fun cancelledSwapClosesEngineReturnedByBlockInsideNonCancellable() = runTest {
        val manager = ActiveEngineManager()
        val blockStarted = CompletableDeferred<Unit>()
        val allowBlockReturn = CompletableDeferred<Unit>()
        val closeStarted = CompletableDeferred<Unit>()
        val allowCloseFinish = CompletableDeferred<Unit>()
        var nextEngineClosed = false

        val swapJob = launch {
            manager.swapEngine {
                val nextEngine = withContext(NonCancellable) {
                    blockStarted.complete(Unit)
                    allowBlockReturn.await()
                    object : LoadedBackendEngine {
                        override val backend = HardwareBackend.GPU
                        override fun generateStream(prompt: String, config: GenerationConfig) =
                            flow<TokenStreamEvent> {}

                        override suspend fun close() {
                            closeStarted.complete(Unit)
                            allowCloseFinish.await()
                            nextEngineClosed = true
                        }
                    }
                }
                nextEngine to Unit
            }
        }

        blockStarted.await()
        swapJob.cancel()
        runCurrent()

        allowBlockReturn.complete(Unit)
        closeStarted.await()
        allowCloseFinish.complete(Unit)
        swapJob.join()

        assertTrue(nextEngineClosed)
        assertTrue(swapJob.isCancelled)
        assertNull(manager.activeEngine)
    }

    @Test
    fun alreadyCancelledSwapDoesNotCloseExistingEngine() = runTest {
        val manager = ActiveEngineManager()
        var existingClosed = false
        var nextOpenCalled = false

        val existingEngine = object : LoadedBackendEngine {
            override val backend = HardwareBackend.CPU
            override fun generateStream(prompt: String, config: GenerationConfig) =
                flow<TokenStreamEvent> {}

            override suspend fun close() {
                existingClosed = true
            }
        }

        manager.replace { existingEngine }

        val cancelledJob = launch {
            coroutineContext[Job]!!.cancel()
            manager.replace {
                nextOpenCalled = true
                existingEngine
            }
        }
        cancelledJob.join()

        assertTrue(cancelledJob.isCancelled)
        assertTrue(!existingClosed)
        assertTrue(!nextOpenCalled)
        assertEquals(HardwareBackend.CPU, manager.activeBackend)
    }
}
