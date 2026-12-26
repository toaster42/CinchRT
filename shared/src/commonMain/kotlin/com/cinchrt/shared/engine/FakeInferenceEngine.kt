package com.cinchrt.shared.engine

import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

/**
 * Scripted chunk model for [FakeBackendEngineFactory] and [FakeInferenceEngine] streams.
 */
sealed interface FakeStreamChunk {
    data class Thinking(val text: String) : FakeStreamChunk
    data class Answer(val text: String) : FakeStreamChunk
    data class ToolCall(val toolName: String, val arguments: JsonObject) : FakeStreamChunk
}

/**
 * Deterministic configuration for [FakeBackendEngineFactory] and [FakeInferenceEngine].
 */
data class FakeInferenceConfig(
    val scriptedResponses: Map<String, List<String>> = emptyMap(),
    val promptMatcher: ((String) -> List<String>?)? = null,
    val scriptedChunks: Map<String, List<FakeStreamChunk>> = emptyMap(),
    val chunkMatcher: ((String) -> List<FakeStreamChunk>?)? = null,
    val defaultTokens: List<String> = listOf("Hello", " from", " CinchRT", "."),
    val ttftMs: Long = 10L,
    val perTokenDelayMs: Long = 5L,
    val openDelayMs: Long = 0L,
    val closeDelayMs: Long = 0L,
    val prefillTokensOverride: Int? = null,
    val peakMemoryMb: Long = 1024L,
    val peakMemoryByBackend: Map<HardwareBackend, Long> = emptyMap(),
    val failingBackends: Map<HardwareBackend, Throwable> = emptyMap(),
    val oomOnLoadBackends: Set<HardwareBackend> = emptySet(),
    val oomOnGenerationAfterTokens: Int? = null,
    val oomOnPrompts: Set<String> = emptySet()
)

/**
 * Configurable [BackendEngineFactory] for JVM unit tests and Android Robolectric UI tests.
 */
class FakeBackendEngineFactory(
    initialConfig: FakeInferenceConfig = FakeInferenceConfig()
) : BackendEngineFactory {

    private val stateMutex = Mutex()

    @Volatile
    var config: FakeInferenceConfig = initialConfig

    @Volatile
    private var _openAttempts: List<Pair<EngineLoadRequest, HardwareBackend>> = emptyList()

    @Volatile
    private var _createdEngines: List<FakeLoadedBackendEngine> = emptyList()

    val openAttempts: List<Pair<EngineLoadRequest, HardwareBackend>>
        get() = _openAttempts

    val createdEngines: List<FakeLoadedBackendEngine>
        get() = _createdEngines

    @Volatile
    var onOpenStarted: (suspend (EngineLoadRequest, HardwareBackend) -> Unit)? = null

    @Volatile
    var onEngineClosed: (suspend (FakeLoadedBackendEngine) -> Unit)? = null

    fun scriptResponse(prompt: String, tokens: List<String>) {
        config = config.copy(scriptedResponses = config.scriptedResponses + (prompt to tokens))
    }

    fun scriptChunks(prompt: String, chunks: List<FakeStreamChunk>) {
        config = config.copy(scriptedChunks = config.scriptedChunks + (prompt to chunks))
    }

    fun failBackend(
        backend: HardwareBackend,
        errorCode: String = "BACKEND_UNAVAILABLE",
        message: String = "$backend initialization failed"
    ) {
        failBackend(backend, EngineException(errorCode, message))
    }

    fun failBackend(backend: HardwareBackend, error: Throwable) {
        config = config.copy(failingBackends = config.failingBackends + (backend to error))
    }

    fun clearBackendFailure(backend: HardwareBackend) {
        config = config.copy(
            failingBackends = config.failingBackends - backend,
            oomOnLoadBackends = config.oomOnLoadBackends - backend
        )
    }

    fun simulateOomOnLoad(backend: HardwareBackend) {
        config = config.copy(oomOnLoadBackends = config.oomOnLoadBackends + backend)
    }

    fun simulateOomDuringGeneration(afterTokens: Int? = 0) {
        config = config.copy(oomOnGenerationAfterTokens = afterTokens)
    }

    override suspend fun open(
        request: EngineLoadRequest,
        backend: HardwareBackend
    ): LoadedBackendEngine {
        onOpenStarted?.invoke(request, backend)
        stateMutex.withLock {
            _openAttempts = _openAttempts + (request to backend)
        }

        val currentConfig = config
        if (currentConfig.openDelayMs > 0L) {
            delay(currentConfig.openDelayMs)
        } else {
            currentCoroutineContext().ensureActive()
        }

        if (backend in currentConfig.oomOnLoadBackends) {
            throw EngineException(
                errorCode = "OUT_OF_MEMORY",
                message = "Simulated out-of-memory error initializing $backend for ${request.modelId}"
            )
        }

        currentConfig.failingBackends[backend]?.let { failure ->
            throw failure
        }

        val engine = FakeLoadedBackendEngine(
            backend = backend,
            configProvider = { config },
            onClosed = onEngineClosed,
            contextCapabilities = request.maxTokens.takeIf { it > 0 }?.let { window ->
                ContextCapabilities(
                    modelId = request.modelId, runtimeId = "fake", inferenceBackendId = backend.name,
                    contextWindowRequested = window, contextWindowSimulated = window,
                    templateOverheadTokens = 128, generationControl = GenerationControl.COMBINED,
                    countingMethod = com.cinchrt.shared.benchmark.TokenProvenance.ESTIMATED,
                    // Upper bound on the fake engine's whitespace-token prefill, including long lines.
                    countTokens = { it.encodeToByteArray().size.coerceAtLeast(1) }
                )
            }
        )
        stateMutex.withLock {
            _createdEngines = _createdEngines + engine
        }
        return engine
    }
}

/**
 * Deterministic [LoadedBackendEngine] supporting scripted streams, configurable latencies,
 * OOM simulation, and cooperative coroutine cancellation.
 */
class FakeLoadedBackendEngine(
    override val backend: HardwareBackend,
    private val configProvider: () -> FakeInferenceConfig,
    private val onClosed: (suspend (FakeLoadedBackendEngine) -> Unit)? = null,
    override val contextCapabilities: ContextCapabilities? = null
) : LoadedBackendEngine {

    private val closeMutex = Mutex()

    @Volatile
    var isClosed: Boolean = false
        private set

    @Volatile
    var completedStreams: Int = 0
        private set

    @Volatile
    var cancelledStreams: Int = 0
        private set

    override suspend fun close() {
        val shouldNotify = closeMutex.withLock {
            if (isClosed) {
                false
            } else {
                val closeDelay = configProvider().closeDelayMs
                if (closeDelay > 0L) {
                    delay(closeDelay)
                }
                isClosed = true
                true
            }
        }
        if (shouldNotify) {
            onClosed?.invoke(this)
        }
    }

    override fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent> =
        flow {
            if (isClosed) {
                emit(
                    TokenStreamEvent.Failed(
                        errorCode = "ENGINE_CLOSED",
                        message = "Backend engine $backend has already been closed."
                    )
                )
                return@flow
            }

            val fakeConfig = configProvider()
            val rawChunks = fakeConfig.scriptedChunks[prompt]
                ?: fakeConfig.chunkMatcher?.invoke(prompt)
                ?: (fakeConfig.scriptedResponses[prompt]
                    ?: fakeConfig.promptMatcher?.invoke(prompt)
                    ?: fakeConfig.defaultTokens).map { FakeStreamChunk.Answer(it) }

            val chunks = buildList {
                var answerCount = 0
                var thinkingCount = 0
                val bounded = config.plannedContext != null
                for (chunk in rawChunks) {
                    when (chunk) {
                        is FakeStreamChunk.Thinking -> if (config.enableThinking &&
                            (!bounded || (thinkingCount < config.thinkingTokenBudget &&
                                answerCount + thinkingCount < config.maxOutputTokens))) {
                            add(chunk)
                            if (bounded) thinkingCount++
                        }
                        is FakeStreamChunk.Answer -> {
                            if (config.maxOutputTokens < 0 || answerCount + thinkingCount < config.maxOutputTokens) {
                                add(chunk)
                                answerCount += 1
                            }
                        }
                        is FakeStreamChunk.ToolCall -> add(chunk)
                    }
                }
            }

            val oomAfterTokens = fakeConfig.oomOnGenerationAfterTokens
            val promptTriggersOom = fakeConfig.oomOnPrompts.isEmpty() || prompt in fakeConfig.oomOnPrompts

            if (prompt in fakeConfig.oomOnPrompts && oomAfterTokens == null) {
                emit(
                    TokenStreamEvent.Failed(
                        errorCode = "OUT_OF_MEMORY",
                        message = "Simulated out-of-memory error during generation on $backend."
                    )
                )
                return@flow
            }

            val ttft = fakeConfig.ttftMs.coerceAtLeast(0L)
            val perTokenDelay = fakeConfig.perTokenDelayMs.coerceAtLeast(0L)
            var elapsedMs = 0L
            var emittedSteps = 0
            var emittedTokenCount = 0
            val answerBuilder = StringBuilder()

            try {
                if (oomAfterTokens != null && promptTriggersOom && oomAfterTokens <= 0) {
                    emit(
                        TokenStreamEvent.Failed(
                            errorCode = "OUT_OF_MEMORY",
                            message = "Simulated out-of-memory error during generation on $backend."
                        )
                    )
                    return@flow
                }

                for (chunk in chunks) {
                    val stepDelay = if (emittedSteps == 0) ttft else perTokenDelay
                    if (stepDelay > 0L) {
                        delay(stepDelay)
                    } else {
                        currentCoroutineContext().ensureActive()
                    }
                    elapsedMs += stepDelay
                    emittedSteps += 1

                    when (chunk) {
                        is FakeStreamChunk.Thinking -> {
                            emit(TokenStreamEvent.ThinkingToken(text = chunk.text, elapsedMs = elapsedMs))
                            emittedTokenCount += 1
                        }
                        is FakeStreamChunk.Answer -> {
                            emit(TokenStreamEvent.Token(text = chunk.text, elapsedMs = elapsedMs))
                            answerBuilder.append(chunk.text)
                            emittedTokenCount += 1
                        }
                        is FakeStreamChunk.ToolCall -> {
                            emit(TokenStreamEvent.ToolCallEvent(toolName = chunk.toolName, arguments = chunk.arguments))
                        }
                    }

                    if (chunk !is FakeStreamChunk.ToolCall &&
                        oomAfterTokens != null &&
                        promptTriggersOom &&
                        emittedTokenCount >= oomAfterTokens
                    ) {
                        emit(
                            TokenStreamEvent.Failed(
                                errorCode = "OUT_OF_MEMORY",
                                message = "Simulated out-of-memory error after $emittedTokenCount tokens on $backend."
                            )
                        )
                        return@flow
                    }
                }

                if (emittedSteps == 0) {
                    if (ttft > 0L) {
                        delay(ttft)
                    } else {
                        currentCoroutineContext().ensureActive()
                    }
                    elapsedMs = ttft
                }

                val fullText = answerBuilder.toString()
                val prefillTokens = fakeConfig.prefillTokensOverride ?: estimateTokenCount(prompt)
                val decodeTokens = emittedTokenCount
                val totalLatencyMs = elapsedMs.coerceAtLeast(1L)
                val prefillTokensPerSec = if (ttft > 0L) {
                    prefillTokens * 1000.0 / ttft
                } else {
                    prefillTokens * 1000.0
                }
                val decodeDurationMs = (decodeTokens - 1).coerceAtLeast(0) * perTokenDelay
                val decodeTokensPerSec = when {
                    decodeTokens == 0 -> 0.0
                    decodeDurationMs > 0L -> decodeTokens * 1000.0 / decodeDurationMs
                    else -> decodeTokens * 1000.0 / totalLatencyMs
                }
                val peakMemoryMb = fakeConfig.peakMemoryByBackend[backend] ?: fakeConfig.peakMemoryMb

                emit(
                    TokenStreamEvent.Completed(
                        fullText = fullText,
                        telemetry = GenerationTelemetry(
                            activeBackend = backend,
                            fallbackHistory = emptyList(),
                            ttftMs = ttft,
                            prefillTokens = prefillTokens,
                            prefillTokensPerSec = prefillTokensPerSec,
                            decodeTokens = decodeTokens,
                            decodeTokensPerSec = decodeTokensPerSec,
                            totalLatencyMs = totalLatencyMs,
                            peakMemoryMb = peakMemoryMb
                        )
                    )
                )
                completedStreams += 1
            } catch (error: CancellationException) {
                cancelledStreams += 1
                throw error
            }
        }

    private fun estimateTokenCount(prompt: String): Int {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return 1
        return trimmed.split(Regex("\\s+")).size.coerceAtLeast(1)
    }
}

/**
 * Deterministic [InferenceEngine] backed by [FakeBackendEngineFactory] and [BackendResolver]
 * for automated JVM unit tests and Android Robolectric UI tests.
 */
class FakeInferenceEngine(
    initialConfig: FakeInferenceConfig = FakeInferenceConfig(),
    val factory: FakeBackendEngineFactory = FakeBackendEngineFactory(initialConfig),
    val engineManager: ActiveEngineManager = ActiveEngineManager()
) : InferenceEngine {

    private val resolver = BackendResolver(factory, engineManager)

    var config: FakeInferenceConfig
        get() = factory.config
        set(value) {
            factory.config = value
        }

    override val contextCapabilities: ContextCapabilities?
        get() = resolver.contextCapabilities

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

    fun scriptResponse(prompt: String, tokens: List<String>) =
        factory.scriptResponse(prompt, tokens)

    fun scriptChunks(prompt: String, chunks: List<FakeStreamChunk>) =
        factory.scriptChunks(prompt, chunks)

    fun failBackend(
        backend: HardwareBackend,
        errorCode: String = "BACKEND_UNAVAILABLE",
        message: String = "$backend initialization failed"
    ) = factory.failBackend(backend, errorCode, message)

    fun failBackend(backend: HardwareBackend, error: Throwable) =
        factory.failBackend(backend, error)

    fun clearBackendFailure(backend: HardwareBackend) =
        factory.clearBackendFailure(backend)

    fun simulateOomOnLoad(backend: HardwareBackend) =
        factory.simulateOomOnLoad(backend)

    fun simulateOomDuringGeneration(afterTokens: Int? = 0) =
        factory.simulateOomDuringGeneration(afterTokens)
}
