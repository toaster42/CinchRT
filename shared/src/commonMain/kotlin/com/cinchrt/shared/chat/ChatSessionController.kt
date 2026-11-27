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
import kotlinx.coroutines.currentCoroutineContext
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
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }
) {
    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeGenerationJob: Job? = null

    @Volatile
    private var activeAssistantTurnId: String? = null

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

        activeAssistantTurnId = assistantTurnId
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = currentCoroutineContext()[Job]
            val buffer = StringBuilder()
            var streamedTokenCount = 0
            var firstTokenElapsedMs: Long? = null
            var lastTokenElapsedMs = 0L
            var terminalHandled = false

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
                            updateTurn(assistantTurnId) { turn ->
                                turn.copy(text = partialText, isStreaming = true)
                            }
                        }

                        is TokenStreamEvent.Completed -> {
                            terminalHandled = true
                            val finalText = if (event.fullText.isNotEmpty()) {
                                event.fullText
                            } else {
                                buffer.toString()
                            }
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
                            terminalHandled = true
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

                if (!terminalHandled) {
                    val partialText = buffer.toString()
                    updateTurn(assistantTurnId) { turn ->
                        turn.copy(text = partialText, isStreaming = false)
                    }
                    _uiState.update { it.copy(isGenerating = false) }
                }
            } catch (cancelled: CancellationException) {
                val partialText = buffer.toString()
                withContext(NonCancellable) {
                    updateTurn(assistantTurnId) { turn ->
                        turn.copy(
                            text = partialText.ifEmpty { turn.text },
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
                if (activeGenerationJob === currentJob) {
                    activeGenerationJob = null
                    activeAssistantTurnId = null
                }
            }
        }
        activeGenerationJob = launchedJob
        launchedJob.start()
        return launchedJob
    }

    /**
     * Cancels the active generation [Job], preserves any already-streamed tokens on the active
     * assistant turn with `wasCancelled = true`, and resets `isGenerating = false`.
     */
    fun stopGeneration() {
        val jobToCancel = activeGenerationJob
        val targetTurnId = activeAssistantTurnId
        activeGenerationJob = null
        activeAssistantTurnId = null

        jobToCancel?.cancel(CancellationException("Generation stopped by user"))

        _uiState.update { state ->
            val updatedMessages = state.messages.map { turn ->
                if ((targetTurnId != null && turn.id == targetTurnId) || turn.isStreaming) {
                    turn.copy(isStreaming = false, wasCancelled = true)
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
