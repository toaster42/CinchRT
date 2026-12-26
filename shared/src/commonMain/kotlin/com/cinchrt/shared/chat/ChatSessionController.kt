@file:OptIn(ExperimentalTime::class)

package com.cinchrt.shared.chat

import com.cinchrt.shared.agent.AgentLoopController
import com.cinchrt.shared.agent.AgentTurnCallbacks
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.ThinkingStreamSplitter
import com.cinchrt.shared.agent.ToolApprovalState
import com.cinchrt.shared.agent.ToolCallStatus
import com.cinchrt.shared.agent.ToolCallTrace
import com.cinchrt.shared.benchmark.AgentStrategy
import com.cinchrt.shared.benchmark.StopCode
import com.cinchrt.shared.benchmark.StopReason
import com.cinchrt.shared.benchmark.TurnLimits
import com.cinchrt.shared.benchmark.TurnUsage
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.jvm.Synchronized
import kotlinx.coroutines.flow.firstOrNull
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
    val telemetry: GenerationTelemetry? = null,
    val thinkingText: String = "",
    val thinkingDurationMs: Long = 0L,
    val isThinking: Boolean = false,
    val toolCalls: List<ToolCallTrace> = emptyList(),
    val stopReason: StopReason? = null,
    val usage: TurnUsage? = null
)

data class ChatUiState(
    val connection: ApiConnection? = null,
    val apiActive: Boolean = false,
    val draft: String = "",
    val loadedModelId: String? = null,
    val messages: List<ChatTurn> = emptyList(),
    val isGenerating: Boolean = false,
    val isLoadingModel: Boolean = false,
    val activeBackend: HardwareBackend? = null,
    val fallbackHistory: List<FallbackAttempt> = emptyList(),
    val generationConfig: GenerationConfig = GenerationConfig(),
    val latestTelemetry: GenerationTelemetry? = null,
    val errorMessage: String? = null,
    val agentModeEnabled: Boolean = false,
    val hitlApprovalMode: HitlApprovalMode = HitlApprovalMode.AUTO_READ_GATE_MUTATING,
    val pendingApprovalCallId: String? = null
) {
    val busy get() = isGenerating || isLoadingModel || pendingApprovalCallId != null
    val route get() = if (apiActive) connection?.revision else null
}

/**
 * Coordinates local chat sessions against an [InferenceEngine], managing model loading state,
 * incremental token streaming, cooperative mid-generation cancellation, turn telemetry,
 * thinking traces, and optional bounded multi-step agentic tool execution.
 */
class ChatSessionController(
    private val engine: InferenceEngine,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val tokenBatchIntervalMs: Long = DEFAULT_TOKEN_BATCH_INTERVAL_MS,
    private val toolRegistryProvider: () -> ToolRegistry? = { null },
    private val connectivityProvider: NetworkConnectivityProvider? = null,
    private val workspaceContextProvider: () -> String? = { null },
    private val maxToolSteps: Int = AgentLoopController.DEFAULT_MAX_TOOL_STEPS,
    private val api: ChatCompletionClient? = null,
    private val agentStrategyProvider: () -> AgentStrategy = { AgentStrategy.Legacy },
    private val activeWorkspace: StateFlow<WorkspaceRecord?>? = null,
    private val agentLimits: TurnLimits = TurnLimits()
) {
    companion object {
        const val DEFAULT_TOKEN_BATCH_INTERVAL_MS: Long = 50L
    }

    private class ActiveStreamState(val turnId: String) {
        val apiBuffer = StringBuilder()

        @Volatile
        var latestText: String = ""

        @Volatile
        var latestThinkingText: String = ""

        @Volatile
        var latestThinkingDurationMs: Long = 0L

        @Volatile
        var terminalHandled: Boolean = false

        @Volatile
        var flushJob: Job? = null
    }

    private val _uiState = MutableStateFlow(
        runCatching { ChatUiState(connection = api?.connection()) }
            .getOrElse { ChatUiState(errorMessage = ApiFailure.SETTINGS.explanation) }
    )
    private var inactiveMessages = emptyList<ChatTurn>()
    private var inactiveDraft = ""
    private var history = emptyList<ApiMessage>()

    @Synchronized
    fun selectRoute(connection: ApiConnection?): Boolean {
        val state = _uiState.value
        if (state.busy || (connection != null && state.connection != connection)) return false
        if (state.apiActive == (connection != null)) return true
        _uiState.value = state.copy(
            apiActive = connection != null, messages = inactiveMessages, draft = inactiveDraft,
            errorMessage = null, latestTelemetry = inactiveMessages.lastOrNull()?.telemetry
        )
        inactiveMessages = state.messages
        inactiveDraft = state.draft
        return true
    }

    @Synchronized
    fun updateDraft(text: String, route: String?) {
        _uiState.update { if (it.route == route) it.copy(draft = text) else it }
    }

    @Synchronized
    fun configure(expected: ApiConnection?, root: String?, model: String = "", key: String? = null): String? {
        val state = _uiState.value
        if (state.busy || state.connection != expected || api == null) return "Close settings and try again."
        val saved = try {
            if (root == null) { api.forget(); null } else api.save(root, model, key)
        } catch (_: IllegalArgumentException) {
            return "Check the API root, model ID and key. HTTP requires loopback or private IPv4."
        } catch (_: Exception) {
            return "Could not access protected API settings. Try again."
        }
        selectRoute(null)
        inactiveMessages = emptyList()
        inactiveDraft = ""
        history = emptyList()
        _uiState.update { it.copy(connection = saved, errorMessage = null) }
        return null
    }
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeGenerationJob: Job? = null

    @Volatile
    private var activeStreamState: ActiveStreamState? = null

    @Volatile
    private var activeAgentLoop: AgentLoopController? = null

    @Volatile
    private var turnSequence: Long = 0L

    /** Reserve the session before starting a local handoff. */
    @Synchronized
    private fun beginLoad(): Boolean {
        if (!selectRoute(null)) return false
        _uiState.update { it.copy(isLoadingModel = true, errorMessage = null) }
        return true
    }

    suspend fun loadModel(request: EngineLoadRequest): Result<HardwareBackend> {
        if (!beginLoad()) return Result.failure(IllegalStateException("Chat is busy"))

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
        if (_uiState.value.busy || _uiState.value.apiActive || !beginLoad()) return
        try {
            engine.unload()
        } finally {
            _uiState.update { it.copy(isLoadingModel = false) }
        }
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
     * Appends a user turn and streams assistant tokens incrementally from [engine],
     * or delegates to [AgentLoopController] when `agentModeEnabled` is true.
     *
     * Blank prompts or requests issued while generation is already active are ignored and return `null`.
     */
    @Synchronized
    fun sendMessage(prompt: String, route: String? = _uiState.value.route): Job? {
        val trimmedPrompt = prompt.trim()
        if (trimmedPrompt.isEmpty() || activeGenerationJob?.isActive == true || _uiState.value.isGenerating) {
            return null
        }

        val currentState = _uiState.value
        if (currentState.busy || route != currentState.route) return null
        val remote = currentState.connection.takeIf { currentState.apiActive }
        if (currentState.apiActive) {
            if (remote == null || api == null) return null
        } else if (currentState.loadedModelId == null) return null
        val request = history + ApiMessage(ChatRole.USER, trimmedPrompt)
        val isAgentMode = currentState.agentModeEnabled
        val strategy = if (remote == null && isAgentMode) agentStrategyProvider() else AgentStrategy.Legacy
        val workspaceSnapshot = if (strategy == AgentStrategy.Bounded) activeWorkspace?.value else null
        val config = currentState.generationConfig
        val historySnapshot = buildConversationHistory(currentState.messages)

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
            usage = if (remote == null && isAgentMode) TurnUsage() else null,
            text = "",
            timestamp = now,
            isStreaming = true
        )

        _uiState.update { state ->
            state.copy(
                messages = state.messages + userTurn + assistantTurn,
                draft = "",
                isGenerating = true,
                pendingApprovalCallId = null,
                errorMessage = null
            )
        }

        val streamState = ActiveStreamState(assistantTurnId)
        activeStreamState = streamState
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = currentCoroutineContext()[Job]
            if (remote != null) {
                runApiTurn(remote, request, streamState)
            } else if (isAgentMode) {
                runAgentTurn(
                    strategy = strategy,
                    workspaceSnapshot = workspaceSnapshot,
                    currentJob = currentJob,
                    streamState = streamState,
                    assistantTurnId = assistantTurnId,
                    trimmedPrompt = trimmedPrompt,
                    historySnapshot = historySnapshot,
                    config = config
                )
            } else {
                runStandardTurn(
                    currentJob = currentJob,
                    streamState = streamState,
                    assistantTurnId = assistantTurnId,
                    trimmedPrompt = trimmedPrompt,
                    config = config
                )
            }
        }
        activeGenerationJob = launchedJob
        launchedJob.start()
        return launchedJob
    }

    private suspend fun CoroutineScope.runApiTurn(
        remote: ApiConnection, request: List<ApiMessage>, stream: ActiveStreamState
    ) {
        val answer = stream.apiBuffer
        val splitter = ThinkingStreamSplitter()
        var failure: ApiFailure? = ApiFailure.PROTOCOL
        try {
            val terminal = api!!.stream(remote, request).firstOrNull { event ->
                currentCoroutineContext().ensureActive()
                if (event !is ApiEvent.Text) return@firstOrNull true
                appendApiText(stream, splitter.processChunk(event.delta).answerText, this@runApiTurn)
                false
            }
            appendApiText(stream, splitter.finish().answerText, this@runApiTurn)
            failure = when {
                terminal is ApiEvent.Failed -> terminal.reason
                terminal == ApiEvent.Complete && answer.isNotBlank() -> null
                else -> ApiFailure.PROTOCOL
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure = ApiFailure.NETWORK
        } finally {
            stream.flushJob?.cancel()
            finishApi(remote, request, stream, answer.toString(), failure)
        }
    }

    @Synchronized
    private fun appendApiText(stream: ActiveStreamState, delta: String, owner: CoroutineScope) {
        if (activeStreamState !== stream || delta.isEmpty()) return
        val first = stream.apiBuffer.isEmpty()
        stream.apiBuffer.append(delta)
        if (first || tokenBatchIntervalMs <= 0) publishPartial(stream)
        else if (stream.flushJob == null) stream.flushJob = owner.launch {
            delay(tokenBatchIntervalMs)
            publishPartial(stream)
        }
    }

    @Synchronized
    private fun publishPartial(stream: ActiveStreamState) {
        if (activeStreamState !== stream || stream.terminalHandled) return
        stream.flushJob = null
        val text = stream.apiBuffer.toString()
        stream.latestText = text
        updateTurn(stream.turnId) { it.copy(text = text) }
    }

    @Synchronized
    private fun finishApi(
        remote: ApiConnection, request: List<ApiMessage>, stream: ActiveStreamState, text: String, failure: ApiFailure?
    ) {
        if (activeStreamState !== stream || _uiState.value.route != remote.revision) return
        if (failure == null) history = request + ApiMessage(ChatRole.ASSISTANT, text)
        stream.terminalHandled = true
        activeStreamState = null
        activeGenerationJob = null
        _uiState.update { state ->
            state.copy(
                isGenerating = false, errorMessage = failure?.explanation,
                messages = state.messages.map {
                    if (it.id == stream.turnId) it.copy(text = text, isStreaming = false, wasCancelled = failure != null)
                    else it
                }
            )
        }
    }

    private suspend fun CoroutineScope.runStandardTurn(
        currentJob: Job?,
        streamState: ActiveStreamState,
        assistantTurnId: String,
        trimmedPrompt: String,
        config: GenerationConfig
    ) {
        val buffer = StringBuilder()
        val thinkingBuffer = StringBuilder()
        val splitter = ThinkingStreamSplitter()
        val flushSignals = if (tokenBatchIntervalMs > 0L) Channel<Unit>(Channel.CONFLATED) else null
        var flushJob: Job? = null
        var firstTokenFlushed = false
        var streamedTokenCount = 0
        var firstTokenElapsedMs: Long? = null
        var lastTokenElapsedMs = 0L
        var lastEventElapsedMs = 0L
        var thinkingBaselineElapsedMs: Long? = null
        var thinkingDurationMs = 0L
        var isCurrentlyThinking = false

        fun stopFlushTimer() {
            streamState.terminalHandled = true
            flushSignals?.close()
            flushJob?.cancel()
        }

        try {
            engine.generateStream(trimmedPrompt, config).collect { event ->
                when (event) {
                    is TokenStreamEvent.ToolCallEvent -> Unit

                    is TokenStreamEvent.ThinkingToken -> {
                        if (thinkingBaselineElapsedMs == null) {
                            thinkingBaselineElapsedMs = lastEventElapsedMs
                        }
                        lastEventElapsedMs = maxOf(lastEventElapsedMs, event.elapsedMs)
                        thinkingDurationMs = (event.elapsedMs - (thinkingBaselineElapsedMs ?: 0L))
                            .coerceAtLeast(thinkingDurationMs)
                        thinkingBuffer.append(event.text)
                        val thinkingText = thinkingBuffer.toString()
                        streamState.latestThinkingText = thinkingText
                        streamState.latestThinkingDurationMs = thinkingDurationMs
                        isCurrentlyThinking = true
                        updateTurn(assistantTurnId) { turn ->
                            if (turn.isStreaming) {
                                turn.copy(
                                    thinkingText = thinkingText,
                                    thinkingDurationMs = thinkingDurationMs,
                                    isThinking = true
                                )
                            } else {
                                turn
                            }
                        }
                    }

                    is TokenStreamEvent.Token -> {
                        streamedTokenCount += 1
                        if (firstTokenElapsedMs == null) {
                            firstTokenElapsedMs = event.elapsedMs
                        }
                        lastTokenElapsedMs = event.elapsedMs

                        val delta = splitter.processChunk(event.text)
                        if (delta.thoughtText.isNotEmpty()) {
                            if (thinkingBaselineElapsedMs == null) {
                                thinkingBaselineElapsedMs = lastEventElapsedMs
                            }
                            thinkingDurationMs = (event.elapsedMs - (thinkingBaselineElapsedMs ?: 0L))
                                .coerceAtLeast(thinkingDurationMs)
                            thinkingBuffer.append(delta.thoughtText)
                            streamState.latestThinkingText = thinkingBuffer.toString()
                            streamState.latestThinkingDurationMs = thinkingDurationMs
                        }
                        lastEventElapsedMs = maxOf(lastEventElapsedMs, event.elapsedMs)

                        val nextThinkingState = delta.isInsideThinking ||
                            (delta.thoughtText.isNotEmpty() && delta.answerText.isEmpty())
                        val thinkingChanged = nextThinkingState != isCurrentlyThinking ||
                            delta.thoughtText.isNotEmpty()
                        isCurrentlyThinking = nextThinkingState

                        if (delta.answerText.isNotEmpty()) {
                            buffer.append(delta.answerText)
                            val partialText = buffer.toString()
                            streamState.latestText = partialText
                            val thinkingText = thinkingBuffer.toString()

                            if (!firstTokenFlushed || flushSignals == null) {
                                firstTokenFlushed = true
                                updateTurn(assistantTurnId) { turn ->
                                    if (turn.isStreaming) {
                                        turn.copy(
                                            text = partialText,
                                            thinkingText = thinkingText,
                                            thinkingDurationMs = thinkingDurationMs,
                                            isThinking = isCurrentlyThinking,
                                            isStreaming = true
                                        )
                                    } else {
                                        turn
                                    }
                                }
                            } else {
                                if (thinkingChanged) {
                                    updateTurn(assistantTurnId) { turn ->
                                        if (turn.isStreaming) {
                                            turn.copy(
                                                thinkingText = thinkingText,
                                                thinkingDurationMs = thinkingDurationMs,
                                                isThinking = isCurrentlyThinking
                                            )
                                        } else {
                                            turn
                                        }
                                    }
                                }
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
                        } else if (thinkingChanged) {
                            val thinkingText = thinkingBuffer.toString()
                            updateTurn(assistantTurnId) { turn ->
                                if (turn.isStreaming) {
                                    turn.copy(
                                        thinkingText = thinkingText,
                                        thinkingDurationMs = thinkingDurationMs,
                                        isThinking = isCurrentlyThinking
                                    )
                                } else {
                                    turn
                                }
                            }
                        }
                    }

                    is TokenStreamEvent.Completed -> {
                        stopFlushTimer()
                        val tail = splitter.finish()
                        if (tail.thoughtText.isNotEmpty()) {
                            thinkingBuffer.append(tail.thoughtText)
                        }
                        if (tail.answerText.isNotEmpty()) {
                            buffer.append(tail.answerText)
                        }

                        val finalText = if (event.fullText.isNotEmpty()) {
                            val fullSplitter = ThinkingStreamSplitter()
                            val d1 = fullSplitter.processChunk(event.fullText)
                            val d2 = fullSplitter.finish()
                            val completedThought = d1.thoughtText + d2.thoughtText
                            val completedAnswer = d1.answerText + d2.answerText
                            if (thinkingBuffer.isEmpty() && completedThought.isNotEmpty()) {
                                thinkingBuffer.append(completedThought)
                            }
                            if (completedAnswer.isNotEmpty() || buffer.isEmpty()) {
                                completedAnswer
                            } else {
                                buffer.toString()
                            }
                        } else {
                            buffer.toString()
                        }

                        val finalThinking = thinkingBuffer.toString()
                        streamState.latestText = finalText
                        streamState.latestThinkingText = finalThinking
                        streamState.latestThinkingDurationMs = thinkingDurationMs

                        val resolvedTelemetry = reconcileTelemetry(
                            reported = event.telemetry,
                            streamedTokens = streamedTokenCount,
                            firstTokenElapsedMs = firstTokenElapsedMs,
                            lastTokenElapsedMs = lastTokenElapsedMs
                        )
                        updateTurn(assistantTurnId) { turn ->
                            turn.copy(
                                text = finalText,
                                thinkingText = finalThinking,
                                thinkingDurationMs = thinkingDurationMs,
                                isThinking = false,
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
                        val tail = splitter.finish()
                        if (tail.thoughtText.isNotEmpty()) {
                            thinkingBuffer.append(tail.thoughtText)
                        }
                        if (tail.answerText.isNotEmpty()) {
                            buffer.append(tail.answerText)
                        }
                        val partialText = buffer.toString()
                        val partialThinking = thinkingBuffer.toString()
                        updateTurn(assistantTurnId) { turn ->
                            turn.copy(
                                text = partialText,
                                thinkingText = partialThinking,
                                thinkingDurationMs = thinkingDurationMs,
                                isThinking = false,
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
                val tail = splitter.finish()
                if (tail.thoughtText.isNotEmpty()) {
                    thinkingBuffer.append(tail.thoughtText)
                }
                if (tail.answerText.isNotEmpty()) {
                    buffer.append(tail.answerText)
                }
                val partialText = buffer.toString()
                val partialThinking = thinkingBuffer.toString()
                updateTurn(assistantTurnId) { turn ->
                    turn.copy(
                        text = partialText,
                        thinkingText = partialThinking,
                        thinkingDurationMs = thinkingDurationMs,
                        isThinking = false,
                        isStreaming = false
                    )
                }
                _uiState.update { it.copy(isGenerating = false) }
            }
        } catch (cancelled: CancellationException) {
            stopFlushTimer()
            val tail = splitter.finish()
            if (tail.thoughtText.isNotEmpty()) {
                thinkingBuffer.append(tail.thoughtText)
            }
            if (tail.answerText.isNotEmpty()) {
                buffer.append(tail.answerText)
            }
            val partialText = buffer.toString()
            val partialThinking = thinkingBuffer.toString()
            withContext(NonCancellable) {
                updateTurn(assistantTurnId) { turn ->
                    val resolvedText = if (partialText.length > turn.text.length) {
                        partialText
                    } else {
                        turn.text
                    }
                    val resolvedThinking = if (partialThinking.length > turn.thinkingText.length) {
                        partialThinking
                    } else {
                        turn.thinkingText
                    }
                    turn.copy(
                        text = resolvedText,
                        thinkingText = resolvedThinking,
                        thinkingDurationMs = maxOf(turn.thinkingDurationMs, thinkingDurationMs),
                        isThinking = false,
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
            val tail = splitter.finish()
            if (tail.thoughtText.isNotEmpty()) {
                thinkingBuffer.append(tail.thoughtText)
            }
            if (tail.answerText.isNotEmpty()) {
                buffer.append(tail.answerText)
            }
            val partialText = buffer.toString()
            val partialThinking = thinkingBuffer.toString()
            updateTurn(assistantTurnId) { turn ->
                turn.copy(
                    text = partialText,
                    thinkingText = partialThinking,
                    thinkingDurationMs = thinkingDurationMs,
                    isThinking = false,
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

    private suspend fun runAgentTurn(
        strategy: AgentStrategy,
        workspaceSnapshot: WorkspaceRecord?,
        currentJob: Job?,
        streamState: ActiveStreamState,
        assistantTurnId: String,
        trimmedPrompt: String,
        historySnapshot: List<Pair<String, String>>,
        config: GenerationConfig
    ) {
        val registry = toolRegistryProvider() ?: ToolRegistry(emptyList())
        val loop = AgentLoopController(
            strategy = strategy,
            limits = agentLimits,
            activeWorkspace = activeWorkspace,
            engine = engine,
            toolRegistry = registry,
            connectivityProvider = connectivityProvider,
            workspaceContextProvider = workspaceContextProvider,
            maxToolSteps = maxToolSteps,
            clockMs = clockMs
        )
        activeAgentLoop = loop

        val callbacks = object : AgentTurnCallbacks {
            override fun onTerminal(reason: StopReason, usage: TurnUsage) {
                updateTurn(assistantTurnId) { turn ->
                    turn.copy(stopReason = if (turn.wasCancelled) StopReason(StopCode.CANCELLED) else reason, usage = usage)
                }
            }

            override fun onThinkingUpdated(
                thinkingText: String,
                thinkingDurationMs: Long,
                isThinking: Boolean
            ) {
                if (streamState.terminalHandled || activeGenerationJob !== currentJob) return
                streamState.latestThinkingText = thinkingText
                streamState.latestThinkingDurationMs = thinkingDurationMs
                updateTurn(assistantTurnId) { turn ->
                    if (turn.isStreaming) {
                        turn.copy(
                            thinkingText = thinkingText,
                            thinkingDurationMs = thinkingDurationMs,
                            isThinking = isThinking
                        )
                    } else {
                        turn
                    }
                }
            }

            override fun onAnswerTextUpdated(answerText: String) {
                if (streamState.terminalHandled || activeGenerationJob !== currentJob) return
                streamState.latestText = answerText
                updateTurn(assistantTurnId) { turn ->
                    if (turn.isStreaming) {
                        turn.copy(text = answerText)
                    } else {
                        turn
                    }
                }
            }

            override fun onToolCallsUpdated(
                toolCalls: List<ToolCallTrace>,
                pendingApprovalCallId: String?
            ) {
                updateTurn(assistantTurnId) { turn ->
                    turn.copy(toolCalls = toolCalls)
                }
                if (!streamState.terminalHandled && activeGenerationJob === currentJob) {
                    _uiState.update { it.copy(pendingApprovalCallId = pendingApprovalCallId) }
                }
            }
        }

        try {
            val result = loop.runTurn(
                workspaceSnapshot = workspaceSnapshot,
                userPrompt = trimmedPrompt,
                conversationHistory = historySnapshot,
                generationConfig = config,
                hitlModeProvider = { _uiState.value.hitlApprovalMode },
                callbacks = callbacks
            )
            streamState.terminalHandled = true
            streamState.latestText = result.finalText
            streamState.latestThinkingText = result.thinkingText
            streamState.latestThinkingDurationMs = result.thinkingDurationMs

            if (result.failedErrorMessage != null) {
                updateTurn(assistantTurnId) { turn ->
                    turn.copy(
                        text = result.finalText,
                        thinkingText = result.thinkingText,
                        thinkingDurationMs = result.thinkingDurationMs,
                        isThinking = false,
                        toolCalls = result.toolCalls,
                        isStreaming = false,
                        wasCancelled = false
                    )
                }
                _uiState.update { state ->
                    state.copy(
                        isGenerating = false,
                        pendingApprovalCallId = null,
                        errorMessage = result.failedErrorMessage
                    )
                }
            } else {
                updateTurn(assistantTurnId) { turn ->
                    turn.copy(
                        text = result.finalText,
                        thinkingText = result.thinkingText,
                        thinkingDurationMs = result.thinkingDurationMs,
                        isThinking = false,
                        toolCalls = result.toolCalls,
                        isStreaming = false,
                        wasCancelled = false,
                        telemetry = result.telemetry
                    )
                }
                _uiState.update { state ->
                    state.copy(
                        isGenerating = false,
                        pendingApprovalCallId = null,
                        activeBackend = result.telemetry?.activeBackend ?: state.activeBackend,
                        fallbackHistory = result.telemetry?.fallbackHistory ?: state.fallbackHistory,
                        latestTelemetry = result.telemetry ?: state.latestTelemetry,
                        errorMessage = null
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            streamState.terminalHandled = true
            withContext(NonCancellable) {
                updateTurn(assistantTurnId) { turn ->
                    val cancelledTraces = cancelActiveTraces(turn.toolCalls)
                    val resolvedText = if (streamState.latestText.length > turn.text.length) {
                        streamState.latestText
                    } else {
                        turn.text
                    }
                    val resolvedThinking = if (streamState.latestThinkingText.length > turn.thinkingText.length) {
                        streamState.latestThinkingText
                    } else {
                        turn.thinkingText
                    }
                    turn.copy(
                        text = resolvedText,
                        thinkingText = resolvedThinking,
                        thinkingDurationMs = maxOf(
                            turn.thinkingDurationMs,
                            streamState.latestThinkingDurationMs
                        ),
                        isThinking = false,
                        toolCalls = cancelledTraces,
                        isStreaming = false,
                        wasCancelled = true
                    )
                }
                if (activeGenerationJob == null || activeGenerationJob === currentJob) {
                    _uiState.update { state ->
                        state.copy(
                            isGenerating = false,
                            pendingApprovalCallId = null
                        )
                    }
                }
            }
            throw cancelled
        } catch (error: Throwable) {
            streamState.terminalHandled = true
            updateTurn(assistantTurnId) { turn ->
                turn.copy(
                    text = streamState.latestText.ifEmpty { turn.text },
                    thinkingText = streamState.latestThinkingText.ifEmpty { turn.thinkingText },
                    thinkingDurationMs = maxOf(
                        turn.thinkingDurationMs,
                        streamState.latestThinkingDurationMs
                    ),
                    isThinking = false,
                    isStreaming = false,
                    wasCancelled = false
                )
            }
            _uiState.update { state ->
                state.copy(
                    isGenerating = false,
                    pendingApprovalCallId = null,
                    errorMessage = error.message ?: "Agentic generation failed"
                )
            }
        } finally {
            streamState.terminalHandled = true
            if (activeAgentLoop === loop) {
                activeAgentLoop = null
            }
            if (activeGenerationJob === currentJob) {
                activeGenerationJob = null
            }
            if (activeStreamState === streamState) {
                activeStreamState = null
            }
        }
    }

    /**
     * Cancels the active generation [Job], cancels any pending HITL tool approvals, synchronously
     * flushes any buffered tokens on the active assistant turn with `wasCancelled = true`, and
     * resets `isGenerating = false`.
     */
    @Synchronized
    fun stopGeneration() {
        val jobToCancel = activeGenerationJob
        val streamToStop = activeStreamState
        val loopToCancel = activeAgentLoop
        activeGenerationJob = null
        activeStreamState = null
        activeAgentLoop = null

        streamToStop?.terminalHandled = true
        streamToStop?.flushJob?.cancel(CancellationException("Generation stopped by user"))
        loopToCancel?.cancelPendingApprovals()
        jobToCancel?.cancel(CancellationException("Generation stopped by user"))

        val targetTurnId = streamToStop?.turnId
        val bufferedSnapshot = streamToStop?.let { it.apiBuffer.toString().ifEmpty { it.latestText } }.orEmpty()
        val bufferedThinking = streamToStop?.latestThinkingText.orEmpty()
        val bufferedThinkingDuration = streamToStop?.latestThinkingDurationMs ?: 0L

        _uiState.update { state ->
            val updatedMessages = state.messages.map { turn ->
                if ((targetTurnId != null && turn.id == targetTurnId) || turn.isStreaming) {
                    val resolvedText = if (bufferedSnapshot.length > turn.text.length) {
                        bufferedSnapshot
                    } else {
                        turn.text
                    }
                    val resolvedThinking = if (bufferedThinking.length > turn.thinkingText.length) {
                        bufferedThinking
                    } else {
                        turn.thinkingText
                    }
                    turn.copy(
                        text = resolvedText,
                        thinkingText = resolvedThinking,
                        thinkingDurationMs = maxOf(turn.thinkingDurationMs, bufferedThinkingDuration),
                        isThinking = false,
                        toolCalls = cancelActiveTraces(turn.toolCalls),
                        stopReason = if (turn.usage != null) StopReason(StopCode.CANCELLED) else turn.stopReason,
                        isStreaming = false,
                        wasCancelled = true
                    )
                } else {
                    turn
                }
            }
            state.copy(
                messages = updatedMessages,
                isGenerating = false,
                pendingApprovalCallId = null
            )
        }
    }

    fun setAgentMode(enabled: Boolean) {
        _uiState.update { if (it.apiActive) it else it.copy(agentModeEnabled = enabled) }
    }

    fun setHitlApprovalMode(mode: HitlApprovalMode) {
        _uiState.update { it.copy(hitlApprovalMode = mode) }
    }

    fun approveToolCall(callId: String) {
        activeAgentLoop?.approveToolCall(callId)
    }

    fun rejectToolCall(callId: String) {
        activeAgentLoop?.rejectToolCall(callId)
    }

    fun updateGenerationConfig(config: GenerationConfig) {
        _uiState.update { it.copy(generationConfig = config) }
    }

    @Synchronized
    fun clearMessages() {
        if (_uiState.value.apiActive) history = emptyList()
        stopGeneration()
        _uiState.update { state ->
            state.copy(
                messages = emptyList(),
                latestTelemetry = null,
                errorMessage = null,
                isGenerating = false,
                pendingApprovalCallId = null
            )
        }
    }

    private fun cancelActiveTraces(traces: List<ToolCallTrace>): List<ToolCallTrace> {
        if (traces.isEmpty()) return traces
        return traces.map { trace ->
            if (trace.status == ToolCallStatus.PENDING_APPROVAL || trace.status == ToolCallStatus.RUNNING) {
                trace.copy(
                    approvalState = if (trace.approvalState == ToolApprovalState.PENDING) {
                        ToolApprovalState.CANCELLED
                    } else {
                        trace.approvalState
                    },
                    status = ToolCallStatus.CANCELLED
                )
            } else {
                trace
            }
        }
    }

    private fun buildConversationHistory(messages: List<ChatTurn>): List<Pair<String, String>> {
        if (messages.isEmpty()) return emptyList()
        val pairs = mutableListOf<Pair<String, String>>()
        var pendingUser: String? = null
        for (turn in messages) {
            when (turn.role) {
                ChatRole.USER -> {
                    if (pendingUser != null) {
                        pairs.add(pendingUser to "")
                    }
                    pendingUser = turn.text
                }
                ChatRole.ASSISTANT -> {
                    val userText = pendingUser
                    if (userText != null) {
                        if (!turn.wasCancelled || turn.text.isNotBlank()) {
                            pairs.add(userText to turn.text)
                        }
                        pendingUser = null
                    }
                }
            }
        }
        if (pendingUser != null) {
            pairs.add(pendingUser to "")
        }
        return pairs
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
