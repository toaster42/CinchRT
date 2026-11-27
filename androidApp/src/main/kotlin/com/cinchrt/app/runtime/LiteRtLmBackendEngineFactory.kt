package com.cinchrt.app.runtime

import android.content.Context
import com.cinchrt.shared.engine.ActiveEngineManager
import com.cinchrt.shared.engine.BackendEngineFactory
import com.cinchrt.shared.engine.BackendResolver
import com.cinchrt.shared.engine.EngineException
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.LoadedBackendEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * [BackendEngineFactory] backed by LiteRT-LM Android SDK ([LiteRtLmClient]).
 *
 * Maps [HardwareBackend] targets to [LiteRtLmBackendSpec] configs, dispatches native initialization
 * and teardown onto [ioDispatcher], samples memory via [DeviceMemoryMonitor], and computes
 * per-turn [GenerationTelemetry].
 */
class LiteRtLmBackendEngineFactory(
    private val client: LiteRtLmClient,
    private val memoryMonitor: DeviceMemoryMonitor,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : BackendEngineFactory {

    constructor(
        context: Context,
        memoryMonitor: DeviceMemoryMonitor = AndroidDeviceMemoryMonitor(context),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) : this(
        client = SdkLiteRtLmClient(context),
        memoryMonitor = memoryMonitor,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs
    )

    override suspend fun open(
        request: EngineLoadRequest,
        backend: HardwareBackend
    ): LoadedBackendEngine = withContext(ioDispatcher) {
        val backendSpec = toBackendSpec(
            backend = backend,
            cpuThreads = request.cpuThreads,
            nativeLibraryDir = client.nativeLibraryDir
        )
        val engineSpec = LiteRtLmEngineSpec(
            modelPath = request.modelPath,
            backend = backendSpec,
            maxNumTokens = request.maxTokens.takeIf { it > 0 },
            cacheDir = request.cacheDir.takeIf { it.isNotBlank() }
        )

        val session = try {
            client.openSession(engineSpec)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            throw mapInitError(backend, error)
        }

        LiteRtLmLoadedBackendEngine(
            backend = backend,
            session = session,
            memoryMonitor = memoryMonitor,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs
        )
    }

    internal companion object {
        fun toBackendSpec(
            backend: HardwareBackend,
            cpuThreads: Int,
            nativeLibraryDir: String
        ): LiteRtLmBackendSpec = when (backend) {
            HardwareBackend.NPU -> LiteRtLmBackendSpec.Npu(nativeLibraryDir = nativeLibraryDir)
            HardwareBackend.GPU -> LiteRtLmBackendSpec.Gpu
            HardwareBackend.CPU -> LiteRtLmBackendSpec.Cpu(threadCount = cpuThreads.coerceAtLeast(1))
        }

        private fun mapInitError(backend: HardwareBackend, error: Throwable): Throwable =
            when (error) {
                is EngineException,
                is UnsupportedOperationException,
                is IllegalArgumentException -> error
                is OutOfMemoryError -> EngineException(
                    errorCode = "OUT_OF_MEMORY",
                    message = error.message ?: "Out of memory initializing $backend backend",
                    cause = error
                )
                is LiteRtLmSdkException,
                is UnsatisfiedLinkError -> EngineException(
                    errorCode = "${backend.name}_UNAVAILABLE",
                    message = error.message ?: "$backend delegate unavailable",
                    cause = error
                )
                else -> EngineException(
                    errorCode = "INIT_FAILED",
                    message = error.message ?: "Failed to initialize $backend backend",
                    cause = error
                )
            }
    }
}

internal class LiteRtLmLoadedBackendEngine(
    override val backend: HardwareBackend,
    private val session: LiteRtLmSessionAdapter,
    private val memoryMonitor: DeviceMemoryMonitor,
    private val ioDispatcher: CoroutineDispatcher,
    private val clockMs: () -> Long
) : LoadedBackendEngine {

    private val closeMutex = Mutex()

    @Volatile
    private var isClosed: Boolean = false

    override fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent> =
        flow {
            if (isClosed) {
                emit(
                    TokenStreamEvent.Failed(
                        errorCode = "ENGINE_CLOSED",
                        message = "LiteRT-LM engine for $backend is already closed."
                    )
                )
                return@flow
            }

            val startMs = clockMs()
            var firstTokenMs: Long? = null
            var chunkCount = 0
            var peakMemoryMb = memoryMonitor.currentProcessMemoryMb()
            val output = StringBuilder()

            try {
                session.streamChunks(prompt, config)
                    .collect { chunk ->
                        currentCoroutineContext().ensureActive()
                        when (chunk) {
                            is LiteRtLmStreamChunk.Thought -> {
                                if (chunk.text.isNotEmpty()) {
                                    val nowMs = clockMs()
                                    peakMemoryMb = maxOf(peakMemoryMb, memoryMonitor.currentProcessMemoryMb())
                                    emit(
                                        TokenStreamEvent.ThinkingToken(
                                            text = chunk.text,
                                            elapsedMs = (nowMs - startMs).coerceAtLeast(0L)
                                        )
                                    )
                                }
                            }
                            is LiteRtLmStreamChunk.Text -> {
                                if (chunk.text.isNotEmpty()) {
                                    val nowMs = clockMs()
                                    if (firstTokenMs == null) {
                                        firstTokenMs = nowMs
                                    }
                                    chunkCount += 1
                                    output.append(chunk.text)
                                    peakMemoryMb = maxOf(peakMemoryMb, memoryMonitor.currentProcessMemoryMb())
                                    emit(
                                        TokenStreamEvent.Token(
                                            text = chunk.text,
                                            elapsedMs = (nowMs - startMs).coerceAtLeast(0L)
                                        )
                                    )
                                }
                            }
                            is LiteRtLmStreamChunk.ToolCall -> {
                                peakMemoryMb = maxOf(peakMemoryMb, memoryMonitor.currentProcessMemoryMb())
                                emit(
                                    TokenStreamEvent.ToolCallEvent(
                                        toolName = chunk.call.name,
                                        arguments = chunk.call.arguments
                                    )
                                )
                            }
                        }
                    }

                val endMs = clockMs()
                peakMemoryMb = maxOf(peakMemoryMb, memoryMonitor.currentProcessMemoryMb())

                val totalLatencyMs = (endMs - startMs).coerceAtLeast(1L)
                val measuredTtftMs = ((firstTokenMs ?: endMs) - startMs).coerceAtLeast(0L)
                val sdkSnapshot = session.lastBenchmarkSnapshot()

                val ttftMs = sdkSnapshot?.timeToFirstTokenMs ?: measuredTtftMs
                val prefillTokens = sdkSnapshot?.prefillTokens ?: estimateTokenCount(prompt)
                val decodeTokens = sdkSnapshot?.decodeTokens ?: chunkCount

                val prefillTokensPerSec = sdkSnapshot?.prefillTokensPerSec
                    ?: computeTokensPerSec(prefillTokens, ttftMs.coerceAtLeast(1L))
                val firstTokenTimestamp = firstTokenMs
                val decodeWindowMs = if (firstTokenTimestamp != null) {
                    (endMs - firstTokenTimestamp).coerceAtLeast(1L)
                } else {
                    totalLatencyMs
                }
                val decodeTokensPerSec = sdkSnapshot?.decodeTokensPerSec
                    ?: if (decodeTokens == 0) 0.0 else computeTokensPerSec(decodeTokens, decodeWindowMs)

                emit(
                    TokenStreamEvent.Completed(
                        fullText = output.toString(),
                        telemetry = GenerationTelemetry(
                            activeBackend = backend,
                            fallbackHistory = emptyList(),
                            ttftMs = ttftMs,
                            prefillTokens = prefillTokens,
                            prefillTokensPerSec = prefillTokensPerSec,
                            decodeTokens = decodeTokens,
                            decodeTokensPerSec = decodeTokensPerSec,
                            totalLatencyMs = totalLatencyMs,
                            peakMemoryMb = peakMemoryMb
                        )
                    )
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                emit(mapStreamError(error))
            }
        }.flowOn(ioDispatcher)

    override suspend fun close() {
        withContext(NonCancellable + ioDispatcher) {
            closeMutex.withLock {
                if (!isClosed) {
                    isClosed = true
                    session.close()
                }
            }
        }
    }

    private fun mapStreamError(error: Throwable): TokenStreamEvent.Failed {
        val code = when (error) {
            is EngineException -> error.errorCode
            is OutOfMemoryError -> "OUT_OF_MEMORY"
            is LiteRtLmSdkException -> "INFERENCE_FAILED"
            else -> error::class.simpleName ?: "INFERENCE_FAILED"
        }
        return TokenStreamEvent.Failed(
            errorCode = code,
            message = error.message ?: "LiteRT-LM generation failed on $backend"
        )
    }

    private companion object {
        fun estimateTokenCount(text: String): Int {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return 1
            return trimmed.split(Regex("\\s+")).size.coerceAtLeast(1)
        }

        fun computeTokensPerSec(tokens: Int, durationMs: Long): Double {
            if (tokens <= 0 || durationMs <= 0L) return 0.0
            return tokens * 1000.0 / durationMs.toDouble()
        }
    }
}

/**
 * [InferenceEngine] facade combining [BackendResolver], [ActiveEngineManager], and
 * [LiteRtLmBackendEngineFactory] for Android runtime execution.
 */
class LiteRtLmInferenceEngine(
    val factory: LiteRtLmBackendEngineFactory,
    val engineManager: ActiveEngineManager = ActiveEngineManager()
) : InferenceEngine {

    private val resolver = BackendResolver(factory, engineManager)

    override val activeBackend: HardwareBackend?
        get() = resolver.activeBackend

    override val fallbackHistory: List<FallbackAttempt>
        get() = resolver.fallbackHistory

    override suspend fun load(request: EngineLoadRequest): Result<HardwareBackend> =
        resolver.load(request)

    override fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent> =
        resolver.generateStream(prompt, config)

    override suspend fun unload() {
        resolver.unload()
    }

    companion object {
        fun create(
            context: Context,
            memoryMonitor: DeviceMemoryMonitor = AndroidDeviceMemoryMonitor(context),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        ): LiteRtLmInferenceEngine {
            val factory = LiteRtLmBackendEngineFactory(
                context = context,
                memoryMonitor = memoryMonitor,
                ioDispatcher = ioDispatcher
            )
            return LiteRtLmInferenceEngine(factory = factory)
        }
    }
}
