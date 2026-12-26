package com.cinchrt.shared.engine

import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * Coordinates exclusive lifecycle access to a single [LoadedBackendEngine] instance.
 *
 * All transitions ([open], [replace], [swapEngine], [unload]) acquire a [Mutex] and guarantee
 * that active streams are cancelled/joined and `previousEngine.close()` completes inside
 * `withContext(NonCancellable)` before opening a replacement engine.
 */
class ActiveEngineManager {
    private val lifecycleMutex = Mutex()
    private val streamMutex = Mutex()
    private val activeStreamJobs = mutableSetOf<Job>()

    @Volatile
    private var currentEngine: LoadedBackendEngine? = null

    val activeEngine: LoadedBackendEngine?
        get() = currentEngine

    val activeBackend: HardwareBackend?
        get() = currentEngine?.backend

    suspend fun open(
        factory: BackendEngineFactory,
        request: EngineLoadRequest,
        backend: HardwareBackend
    ): LoadedBackendEngine = replace {
        factory.open(request, backend)
    }

    suspend fun replace(createEngine: suspend () -> LoadedBackendEngine): LoadedBackendEngine =
        swapEngine {
            val next = createEngine()
            next to next
        }

    /**
     * Closes any currently active engine inside `NonCancellable` and executes [block] under the
     * lifecycle mutex. If [block] returns a non-null engine, it becomes the active engine.
     */
    suspend fun <T> swapEngine(
        block: suspend () -> Pair<LoadedBackendEngine?, T>
    ): T = lifecycleMutex.withLock {
        currentCoroutineContext().ensureActive()
        closeCurrentLocked()
        // Re-check cancellation: returning from NonCancellable on the same dispatcher does not throw.
        currentCoroutineContext().ensureActive()
        val (nextEngine, outcome) = block()
        try {
            currentCoroutineContext().ensureActive()
        } catch (error: Throwable) {
            if (nextEngine != null) {
                withContext(NonCancellable) {
                    try {
                        nextEngine.close()
                    } catch (closeError: Throwable) {
                        error.addSuppressed(closeError)
                    }
                }
            }
            throw error
        }
        currentEngine = nextEngine
        outcome
    }

    /**
     * Cancels any active streams and closes the active engine inside `NonCancellable`.
     */
    suspend fun unload() {
        lifecycleMutex.withLock {
            closeCurrentLocked()
        }
    }

    /**
     * Streams events from the currently loaded engine while tracking the stream job so [unload]
     * or [swapEngine] can cancel and join active streams before closing native resources. Emits
     * [TokenStreamEvent.Failed] with `"ENGINE_NOT_LOADED"` if no engine is active.
     */
    fun streamFromActive(
        prompt: String,
        config: GenerationConfig,
        transformCompleted: (LoadedBackendEngine, TokenStreamEvent.Completed) -> TokenStreamEvent.Completed =
            { _, completed -> completed }
    ): Flow<TokenStreamEvent> = channelFlow {
        val streamJob = currentCoroutineContext()[Job]
        val engine = acquireEngineForStream(streamJob)
        if (engine == null) {
            send(
                TokenStreamEvent.Failed(
                    errorCode = ENGINE_NOT_LOADED_CODE,
                    message = "No active inference engine is loaded."
                )
            )
            return@channelFlow
        }

        try {
            if (config.plannedContext != null && config.plannedContext !== engine.contextCapabilities) {
                send(TokenStreamEvent.Failed("CONTEXT_CHANGED", "Loaded model changed before generation."))
                return@channelFlow
            }
            engine.generateStream(prompt, config).collect { event ->
                when (event) {
                    is TokenStreamEvent.Completed -> send(transformCompleted(engine, event))
                    else -> send(event)
                }
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val errorCode = if (error is EngineException) error.errorCode else "GENERATION_FAILED"
            send(
                TokenStreamEvent.Failed(
                    errorCode = errorCode,
                    message = error.message ?: "Inference generation failed."
                )
            )
        } finally {
            withContext(NonCancellable) {
                releaseStreamJob(streamJob)
            }
        }
    }

    private suspend fun acquireEngineForStream(streamJob: Job?): LoadedBackendEngine? =
        lifecycleMutex.withLock {
            val engine = currentEngine ?: return@withLock null
            if (streamJob != null) {
                streamMutex.withLock {
                    activeStreamJobs.add(streamJob)
                }
            }
            engine
        }

    private suspend fun releaseStreamJob(streamJob: Job?) {
        if (streamJob == null) return
        streamMutex.withLock {
            activeStreamJobs.remove(streamJob)
        }
    }

    private suspend fun closeCurrentLocked() {
        val existing = currentEngine
        currentEngine = null
        withContext(NonCancellable) {
            val jobsToCancel = streamMutex.withLock {
                activeStreamJobs.toList().also { activeStreamJobs.clear() }
            }
            jobsToCancel.forEach { job ->
                job.cancel(CancellationException("Active engine unloaded"))
            }
            jobsToCancel.forEach { job ->
                job.join()
            }
            existing?.close()
        }
    }

    companion object {
        const val ENGINE_NOT_LOADED_CODE = "ENGINE_NOT_LOADED"
    }
}
