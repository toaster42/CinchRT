@file:OptIn(ExperimentalTime::class)

package com.cinchrt.shared.chat

import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

enum class ChatRole {
    USER,
    ASSISTANT
}

data class ChatTurn(
    val id: String,
    val role: ChatRole,
    val text: String,
    val timestamp: Long,
    val isStreaming: Boolean = false,
    val wasCancelled: Boolean = false,
    val telemetry: GenerationTelemetry? = null
)

data class ChatUiState(
    val loadedModelId: String? = null,
    val messages: List<ChatTurn> = emptyList(),
    val isGenerating: Boolean = false,
    val isLoadingModel: Boolean = false,
    val activeBackend: HardwareBackend? = null,
    val fallbackHistory: List<FallbackAttempt> = emptyList(),
    val generationConfig: GenerationConfig = GenerationConfig(),
    val latestTelemetry: GenerationTelemetry? = null,
    val errorMessage: String? = null
)

/**
 * Coordinates local chat sessions against an [InferenceEngine], managing model loading state,
 * incremental token streaming, cooperative mid-generation cancellation, and turn telemetry.
 */
class ChatSessionController(
    private val engine: InferenceEngine,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val tokenBatchIntervalMs: Long = DEFAULT_TOKEN_BATCH_INTERVAL_MS
) {
    companion object {
        const val DEFAULT_TOKEN_BATCH_INTERVAL_MS: Long = 50L
    }

    private class ActiveStreamState(val turnId: String) {
        @Volatile
        var latestText: String = ""

        @Volatile
        var terminalHandled: Boolean = false

        @Volatile
        var flushJob: Job? = null
    }

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeGenerationJob: Job? = null

    @Volatile
    private var activeStreamState: ActiveStreamState? = null

    @Volatile
    private var turnSequence: Long = 0L

    /**
     * Loads the requested model into [engine], cancelling any in-flight generation first, and
     * updates [ChatUiState] with the resolved backend, fallback history, or load error.
     */
    suspend fun loadModel(request: EngineLoadRequest): Result<HardwareBackend> {
        stopGeneration()
        _uiState.update { it.copy(isLoadingModel = true, errorMessage = null) }

        return try {
            val result = engine.load(request)
            result.fold(
                onSuccess = { backend ->
                    _uiState.update { state ->
                        state.copy(
                            loadedModelId = request.modelId,
                            isLoadingModel = false,
                            activeBackend = backend,
                            fallbackHistory = engine.fallbackHistory,
                            errorMessage = null
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update { state ->
                        state.copy(
                            loadedModelId = null,
                            isLoadingModel = false,
                            activeBackend = engine.activeBackend,
                            fallbackHistory = engine.fallbackHistory,
                            errorMessage = error.message ?: "Failed to load model ${request.modelId}"
                        )
                    }
                }
            )
            result
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                _uiState.update { it.copy(isLoadingModel = false) }
            }
            throw cancelled
        }
    }

    /**
     * Stops any active generation and unloads the current model from [engine].
     */
    suspend fun unloadModel() {
        stopGeneration()
        engine.unload()
        _uiState.update { state ->
            state.copy(
                loadedModelId = null,
                isLoadingModel = false,
                activeBackend = null,
                fallbackHistory = emptyList()
            )
        }
    }

    /**
     * Appends a user turn and streams assistant tokens incrementally from [engine].
     *
     * Blank prompts or requests issued while generation is already active are ignored and return `null`.
     */
    fun sendMessage(prompt: String): Job? {
        val trimmedPrompt = prompt.trim()
        if (trimmedPrompt.isEmpty() || activeGenerationJob?.isActive == true || _uiState.value.isGenerating) {
            return null
        }

        val now = clockMs()
        val userTurn = ChatTurn(
            id = nextTurnId(now),
            role = ChatRole.USER,
            text = trimmedPrompt,
            timestamp = now
        )
        val assistantTurnId = nextTurnId(now)
        val assistantTurn = ChatTurn(
            id = assistantTurnId,
            role = ChatRole.ASSISTANT,
            text = "",
            timestamp = now,
            isStreaming = true
        )

        val config = _uiState.value.generationConfig
        _uiState.update { state ->
            state.copy(
                messages = state.messages + userTurn + assistantTurn,
                isGenerating = true,
                errorMessage = null
            )
        }

        val streamState = ActiveStreamState(assistantTurnId)
        activeStreamState = streamState
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = currentCoroutineContext()[Job]
            val buffer = StringBuilder()
            val flushSignals = if (tokenBatchIntervalMs > 0L) Channel<Unit>(Channel.CONFLATED) else null
            var flushJob: Job? = null
            var firstTokenFlushed = false
            var streamedTokenCount = 0
            var firstTokenElapsedMs: Long? = null
            var lastTokenElapsedMs = 0L

            fun stopFlushTimer() {
                streamState.terminalHandled = true
                flushSignals?.close()
                flushJob?.cancel()
            }

            try {
                engine.generateStream(trimmedPrompt, config).collect { event ->
                    when (event) {
                        is TokenStreamEvent.Token -> {
                            streamedTokenCount += 1
                            if (firstTokenElapsedMs == null) {
                                firstTokenElapsedMs = event.elapsedMs
                            }
                            lastTokenElapsedMs = event.elapsedMs
                            buffer.append(event.text)
                            val partialText = buffer.toString()
                            streamState.latestText = partialText

                            if (!firstTokenFlushed || flushSignals == null) {
                                firstTokenFlushed = true
                                updateTurn(assistantTurnId) { turn ->
                                    if (turn.isStreaming) {
                                        turn.copy(text = partialText, isStreaming = true)
                                    } else {
                                        turn
                                    }
                                }
                            } else {
                                flushSignals.trySend(Unit)
                                if (flushJob == null) {
                                    flushJob = launch {
                                        for (ignored in flushSignals) {
                                            delay(tokenBatchIntervalMs)
                                            flushSignals.tryReceive()
                                            if (!streamState.terminalHandled && activeGenerationJob === currentJob) {
                                                val textToFlush = streamState.latestText
                                                updateTurn(assistantTurnId) { turn ->
                                                    if (turn.isStreaming && textToFlush.length > turn.text.length) {
                                                        turn.copy(text = textToFlush, isStreaming = true)
                                                    } else {
                                                        turn
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    streamState.flushJob = flushJob
                                }
                            }
                        }

                        is TokenStreamEvent.Completed -> {
                            stopFlushTimer()
                            val finalText = if (event.fullText.isNotEmpty()) {
                                event.fullText
                            } else {
                                buffer.toString()
                            }
                            streamState.latestText = finalText
                            val resolvedTelemetry = reconcileTelemetry(
                                reported = event.telemetry,
                                streamedTokens = streamedTokenCount,
                                firstTokenElapsedMs = firstTokenElapsedMs,
                                lastTokenElapsedMs = lastTokenElapsedMs
                            )
                            updateTurn(assistantTurnId) { turn ->
                                turn.copy(
                                    text = finalText,
                                    isStreaming = false,
                                    wasCancelled = false,
                                    telemetry = resolvedTelemetry
                                )
                            }
                            _uiState.update { state ->
                                state.copy(
                                    isGenerating = false,
                                    activeBackend = resolvedTelemetry.activeBackend,
                                    fallbackHistory = resolvedTelemetry.fallbackHistory,
                                    latestTelemetry = resolvedTelemetry,
                                    errorMessage = null
                                )
                            }
                        }

                        is TokenStreamEvent.Failed -> {
                            stopFlushTimer()
                            val partialText = buffer.toString()
                            updateTurn(assistantTurnId) { turn ->
                                turn.copy(
                                    text = partialText,
                                    isStreaming = false,
                                    wasCancelled = false
                                )
                            }
                            _uiState.update { state ->
                                state.copy(
                                    isGenerating = false,
                                    errorMessage = event.message
                                )
                            }
                        }
                    }
                }

                if (!streamState.terminalHandled) {
                    stopFlushTimer()
                    val partialText = buffer.toString()
                    updateTurn(assistantTurnId) { turn ->
                        turn.copy(text = partialText, isStreaming = false)
                    }
                    _uiState.update { it.copy(isGenerating = false) }
                }
            } catch (cancelled: CancellationException) {
                stopFlushTimer()
                val partialText = buffer.toString()
                withContext(NonCancellable) {
                    updateTurn(assistantTurnId) { turn ->
                        val resolvedText = if (partialText.length > turn.text.length) {
                            partialText
                        } else {
                            turn.text
                        }
                        turn.copy(
                            text = resolvedText,
                            isStreaming = false,
                            wasCancelled = true
                        )
                    }
                    if (activeGenerationJob == null || activeGenerationJob === currentJob) {
                        _uiState.update { it.copy(isGenerating = false) }
                    }
                }
                throw cancelled
            } catch (error: Throwable) {
                stopFlushTimer()
                val partialText = buffer.toString()
                updateTurn(assistantTurnId) { turn ->
                    turn.copy(
                        text = partialText,
                        isStreaming = false,
                        wasCancelled = false
                    )
                }
                _uiState.update { state ->
                    state.copy(
                        isGenerating = false,
                        errorMessage = error.message ?: "Inference generation failed"
                    )
                }
            } finally {
                stopFlushTimer()
                if (activeGenerationJob === currentJob) {
                    activeGenerationJob = null
                }
                if (activeStreamState === streamState) {
                    activeStreamState = null
                }
            }
        }
        activeGenerationJob = launchedJob
        launchedJob.start()
        return launchedJob
    }

    /**
     * Cancels the active generation [Job], synchronously flushes any buffered tokens on the active
     * assistant turn with `wasCancelled = true`, and resets `isGenerating = false`.
     */
    fun stopGeneration() {
        val jobToCancel = activeGenerationJob
        val streamToStop = activeStreamState
        activeGenerationJob = null
        activeStreamState = null

        streamToStop?.terminalHandled = true
        streamToStop?.flushJob?.cancel(CancellationException("Generation stopped by user"))
        jobToCancel?.cancel(CancellationException("Generation stopped by user"))

        val targetTurnId = streamToStop?.turnId
        val bufferedSnapshot = streamToStop?.latestText.orEmpty()

        _uiState.update { state ->
            val updatedMessages = state.messages.map { turn ->
                if ((targetTurnId != null && turn.id == targetTurnId) || turn.isStreaming) {
                    val resolvedText = if (bufferedSnapshot.length > turn.text.length) {
                        bufferedSnapshot
                    } else {
                        turn.text
                    }
                    turn.copy(
                        text = resolvedText,
                        isStreaming = false,
                        wasCancelled = true
                    )
                } else {
                    turn
                }
            }
            state.copy(
                messages = updatedMessages,
                isGenerating = false
            )
        }
    }

    fun updateGenerationConfig(config: GenerationConfig) {
        _uiState.update { it.copy(generationConfig = config) }
    }

    fun clearMessages() {
        stopGeneration()
        _uiState.update { state ->
            state.copy(
                messages = emptyList(),
                latestTelemetry = null,
                errorMessage = null,
                isGenerating = false
            )
        }
    }

    private fun updateTurn(turnId: String, transform: (ChatTurn) -> ChatTurn) {
        _uiState.update { state ->
            val index = state.messages.indexOfFirst { it.id == turnId }
            if (index == -1) {
                state
            } else {
                val mutable = state.messages.toMutableList()
                mutable[index] = transform(mutable[index])
                state.copy(messages = mutable.toList())
            }
        }
    }

    private fun reconcileTelemetry(
        reported: GenerationTelemetry,
        streamedTokens: Int,
        firstTokenElapsedMs: Long?,
        lastTokenElapsedMs: Long
    ): GenerationTelemetry {
        val ttftMs = if (reported.ttftMs > 0L) reported.ttftMs else (firstTokenElapsedMs ?: 0L)
        val decodeTokens = if (reported.decodeTokens > 0) reported.decodeTokens else streamedTokens
        val totalLatencyMs = if (reported.totalLatencyMs > 0L) {
            reported.totalLatencyMs
        } else {
            lastTokenElapsedMs.coerceAtLeast(ttftMs).coerceAtLeast(1L)
        }
        val prefillTokensPerSec = when {
            reported.prefillTokensPerSec > 0.0 -> reported.prefillTokensPerSec
            reported.prefillTokens > 0 -> reported.prefillTokens * 1000.0 / ttftMs.coerceAtLeast(1L)
            else -> 0.0
        }
        val decodeDurationMs = (totalLatencyMs - ttftMs).coerceAtLeast(0L)
        val decodeTokensPerSec = when {
            reported.decodeTokensPerSec > 0.0 -> reported.decodeTokensPerSec
            decodeTokens <= 0 -> 0.0
            decodeDurationMs > 0L -> decodeTokens * 1000.0 / decodeDurationMs
            else -> decodeTokens * 1000.0 / totalLatencyMs.coerceAtLeast(1L)
        }
        return reported.copy(
            ttftMs = ttftMs,
            prefillTokensPerSec = prefillTokensPerSec,
            decodeTokens = decodeTokens,
            decodeTokensPerSec = decodeTokensPerSec,
            totalLatencyMs = totalLatencyMs
        )
    }

    private fun nextTurnId(timestamp: Long): String {
        turnSequence += 1L
        return "turn_${timestamp}_${turnSequence}_${Random.nextInt(1000, 9999)}"
    }
}
