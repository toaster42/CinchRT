@file:OptIn(ExperimentalTime::class)

package com.cinchrt.shared.agent

import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.tools.ApplyPatchTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Callbacks emitted while [AgentLoopController.runTurn] streams reasoning traces,
 * answer text, and HITL tool call lifecycle updates.
 */
interface AgentTurnCallbacks {
    fun onThinkingUpdated(thinkingText: String, thinkingDurationMs: Long, isThinking: Boolean) {}
    fun onAnswerTextUpdated(answerText: String) {}
    fun onToolCallsUpdated(toolCalls: List<ToolCallTrace>, pendingApprovalCallId: String?) {}

    companion object {
        val NO_OP = object : AgentTurnCallbacks {}


    }
}

/**
 * Terminal outcome of a single user turn executed by [AgentLoopController].
 */
data class AgentLoopResult(
    val finalText: String,
    val thinkingText: String,
    val thinkingDurationMs: Long,
    val toolCalls: List<ToolCallTrace>,
    val telemetry: GenerationTelemetry?,
    val failedErrorMessage: String? = null
)

/**
 * Coordinates a bounded multi-step tool-use loop over [InferenceEngine] and [ToolRegistry],
 * enforcing [HitlPolicy], pre-approval `apply_patch` dry-run diff previews, streaming
 * thinking separation, output truncation, and cooperative cancellation.
 */
class AgentLoopController(
    private val engine: InferenceEngine,
    private val toolRegistry: ToolRegistry,
    private val connectivityProvider: NetworkConnectivityProvider? = null,
    private val workspaceContextProvider: () -> String? = { null },
    private val maxToolSteps: Int = DEFAULT_MAX_TOOL_STEPS,
    private val maxToolOutputChars: Int = AgentPromptBuilder.DEFAULT_MAX_TOOL_OUTPUT_CHARS,
    private val maxContextChars: Int = AgentPromptBuilder.DEFAULT_MAX_CONTEXT_CHARS,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }
) {
    companion object {
        const val DEFAULT_MAX_TOOL_STEPS: Int = 6
        const val USER_REJECTED_ERROR_CODE: String = "USER_REJECTED"
        private val STREAM_ENVELOPE_MARKERS = listOf(Gemma4ToolCallParser.OPEN_TAG, "```")


    }

    @Volatile
    private var pendingApproval: Pair<String, CompletableDeferred<Boolean>>? = null

    @Volatile
    private var cancelledByStop: Boolean = false

    @Volatile
    private var callSequence: Long = 0L

    fun approveToolCall(callId: String): Boolean {
        val current = pendingApproval ?: return false
        if (current.first != callId) return false
        return current.second.complete(true)
    }

    fun rejectToolCall(callId: String): Boolean {
        val current = pendingApproval ?: return false
        if (current.first != callId) return false
        return current.second.complete(false)
    }

    fun cancelPendingApprovals() {
        cancelledByStop = true
        val current = pendingApproval
        pendingApproval = null
        current?.second?.cancel(CancellationException("Generation stopped by user"))
    }

    suspend fun runTurn(
        userPrompt: String,
        conversationHistory: List<Pair<String, String>> = emptyList(),
        generationConfig: GenerationConfig = GenerationConfig(),
        hitlModeProvider: () -> HitlApprovalMode = { HitlApprovalMode.AUTO_READ_GATE_MUTATING },
        callbacks: AgentTurnCallbacks = AgentTurnCallbacks.NO_OP
    ): AgentLoopResult {
        cancelledByStop = false
        val availableTools = toolRegistry.listToolNames().mapNotNull { toolRegistry.getTool(it) }
        val knownToolNames = availableTools.map { it.name }.toSet()

        val stepObservations = mutableListOf<String>()
        val traces = mutableListOf<ToolCallTrace>()
        val committedAnswerBuilder = StringBuilder()
        val totalThinkingBuilder = StringBuilder()
        var totalThinkingDurationMs = 0L
        var latestTelemetry: GenerationTelemetry? = null
        var toolStepsExecuted = 0
        var stepIndex = 0

        try {
            while (true) {
                currentCoroutineContext().ensureActive()

                val isOnline = connectivityProvider?.isOnline() ?: false
                val workspaceContext = workspaceContextProvider()
                val prompt = AgentPromptBuilder.buildPrompt(
                    userPrompt = userPrompt,
                    conversationHistory = conversationHistory,
                    stepObservations = stepObservations,
                    availableTools = availableTools,
                    isOnline = isOnline,
                    workspaceContext = workspaceContext,
                    maxContextChars = maxContextChars
                )

                val stepOutcome = executeModelStep(
                    prompt = prompt,
                    config = generationConfig,
                    committedAnswerPrefix = committedAnswerBuilder.toString(),
                    priorThinkingText = totalThinkingBuilder.toString(),
                    priorThinkingDurationMs = totalThinkingDurationMs,
                    callbacks = callbacks
                )

                if (stepOutcome.thinkingText.isNotEmpty()) {
                    if (totalThinkingBuilder.isNotEmpty()) {
                        totalThinkingBuilder.append("\n\n")
                    }
                    totalThinkingBuilder.append(stepOutcome.thinkingText)
                }
                totalThinkingDurationMs += stepOutcome.thinkingDurationMs
                if (stepOutcome.telemetry != null) {
                    latestTelemetry = stepOutcome.telemetry
                }

                if (stepOutcome.failedErrorMessage != null) {
                    val partialClean = ToolCallExtractor.stripToolEnvelopes(
                        stepOutcome.rawAnswerText,
                        knownToolNames
                    )
                    appendParagraph(committedAnswerBuilder, partialClean)
                    callbacks.onThinkingUpdated(
                        thinkingText = totalThinkingBuilder.toString(),
                        thinkingDurationMs = totalThinkingDurationMs,
                        isThinking = false
                    )
                    val finalText = committedAnswerBuilder.toString()
                    callbacks.onAnswerTextUpdated(finalText)
                    return AgentLoopResult(
                        finalText = finalText,
                        thinkingText = totalThinkingBuilder.toString(),
                        thinkingDurationMs = totalThinkingDurationMs,
                        toolCalls = traces.toList(),
                        telemetry = latestTelemetry,
                        failedErrorMessage = stepOutcome.failedErrorMessage
                    )
                }

                val extractedCalls = ToolCallExtractor.extract(
                    nativeToolCalls = stepOutcome.nativeToolCalls,
                    answerText = stepOutcome.rawAnswerText,
                    knownToolNames = knownToolNames
                )

                if (extractedCalls.isEmpty()) {
                    appendParagraph(committedAnswerBuilder, stepOutcome.rawAnswerText.trim())
                    val finalText = committedAnswerBuilder.toString()
                    callbacks.onThinkingUpdated(
                        thinkingText = totalThinkingBuilder.toString(),
                        thinkingDurationMs = totalThinkingDurationMs,
                        isThinking = false
                    )
                    callbacks.onAnswerTextUpdated(finalText)
                    return AgentLoopResult(
                        finalText = finalText,
                        thinkingText = totalThinkingBuilder.toString(),
                        thinkingDurationMs = totalThinkingDurationMs,
                        toolCalls = traces.toList(),
                        telemetry = latestTelemetry
                    )
                }

                val strippedStepProse = ToolCallExtractor.stripToolEnvelopes(
                    stepOutcome.rawAnswerText,
                    knownToolNames
                )

                if (toolStepsExecuted >= maxToolSteps) {
                    appendParagraph(committedAnswerBuilder, strippedStepProse)
                    if (committedAnswerBuilder.isEmpty()) {
                        committedAnswerBuilder.append(
                            "Reached the maximum of $maxToolSteps tool steps without a final response."
                        )
                    } else {
                        appendParagraph(
                            committedAnswerBuilder,
                            "[Stopped after reaching the maximum of $maxToolSteps tool steps.]"
                        )
                    }
                    val finalText = committedAnswerBuilder.toString()
                    callbacks.onThinkingUpdated(
                        thinkingText = totalThinkingBuilder.toString(),
                        thinkingDurationMs = totalThinkingDurationMs,
                        isThinking = false
                    )
                    callbacks.onAnswerTextUpdated(finalText)
                    return AgentLoopResult(
                        finalText = finalText,
                        thinkingText = totalThinkingBuilder.toString(),
                        thinkingDurationMs = totalThinkingDurationMs,
                        toolCalls = traces.toList(),
                        telemetry = latestTelemetry
                    )
                }

                appendParagraph(committedAnswerBuilder, strippedStepProse)
                if (strippedStepProse.isNotEmpty() || stepOutcome.didStreamAnswer) {
                    callbacks.onAnswerTextUpdated(committedAnswerBuilder.toString())
                }

                toolStepsExecuted += 1
                for (call in extractedCalls) {
                    currentCoroutineContext().ensureActive()
                    val traceIndex = executeSingleToolCall(
                        call = call,
                        stepIndex = stepIndex,
                        traces = traces,
                        stepObservations = stepObservations,
                        hitlModeProvider = hitlModeProvider,
                        callbacks = callbacks
                    )
                    if (traceIndex < 0) {
                        break
                    }
                }
                stepIndex += 1
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                cancelPendingApprovals()
                var changed = false
                for (i in traces.indices) {
                    val t = traces[i]
                    if (t.status == ToolCallStatus.PENDING_APPROVAL || t.status == ToolCallStatus.RUNNING) {
                        traces[i] = t.copy(
                            approvalState = if (t.approvalState == ToolApprovalState.PENDING) {
                                ToolApprovalState.CANCELLED
                            } else {
                                t.approvalState
                            },
                            status = ToolCallStatus.CANCELLED
                        )
                        changed = true
                    }
                }
                if (changed) {
                    callbacks.onToolCallsUpdated(traces.toList(), pendingApprovalCallId = null)
                }
                callbacks.onThinkingUpdated(
                    thinkingText = totalThinkingBuilder.toString(),
                    thinkingDurationMs = totalThinkingDurationMs,
                    isThinking = false
                )
            }
            throw cancelled
        }
    }

    private data class ModelStepOutcome(
        val rawAnswerText: String,
        val thinkingText: String,
        val thinkingDurationMs: Long,
        val nativeToolCalls: List<TokenStreamEvent.ToolCallEvent>,
        val telemetry: GenerationTelemetry?,
        val failedErrorMessage: String? = null,
        val didStreamAnswer: Boolean = false
    )

    private suspend fun executeModelStep(
        prompt: String,
        config: GenerationConfig,
        committedAnswerPrefix: String,
        priorThinkingText: String,
        priorThinkingDurationMs: Long,
        callbacks: AgentTurnCallbacks
    ): ModelStepOutcome {
        val splitter = ThinkingStreamSplitter()
        val stepThinkingBuffer = StringBuilder()
        val stepAnswerBuffer = StringBuilder()
        val nativeToolCalls = mutableListOf<TokenStreamEvent.ToolCallEvent>()

        var streamedPrefixLen = 0
        var holdStreaming = false
        var streamedTokenCount = 0
        var firstTokenElapsedMs: Long? = null
        var lastTokenElapsedMs = 0L
        var lastEventElapsedMs = 0L
        var thinkingBaselineElapsedMs: Long? = null
        var stepThinkingDurationMs = 0L
        var isCurrentlyThinking = false
        var terminalTelemetry: GenerationTelemetry? = null
        var terminalErrorMessage: String? = null
        var completedFullText: String? = null
        var didStreamAnswer = false

        fun emitThinkingState(insideThinking: Boolean) {
            val combinedThinking = combineParagraphs(priorThinkingText, stepThinkingBuffer.toString())
            callbacks.onThinkingUpdated(
                thinkingText = combinedThinking,
                thinkingDurationMs = priorThinkingDurationMs + stepThinkingDurationMs,
                isThinking = insideThinking
            )
        }

        fun maybeStreamCleanAnswerPrefix() {
            if (holdStreaming) return
            val current = stepAnswerBuffer.toString()
            if (current.length <= streamedPrefixLen) return

            val triggerIndex = findEnvelopeStartIndex(current, streamedPrefixLen)
            if (triggerIndex >= 0) {
                if (triggerIndex > streamedPrefixLen) {
                    val safePrefix = current.substring(0, triggerIndex)
                    streamedPrefixLen = triggerIndex
                    val combined = combineParagraphs(committedAnswerPrefix, safePrefix.trimEnd())
                    didStreamAnswer = true // <-- mark streamed
                    callbacks.onAnswerTextUpdated(combined)
                }
                holdStreaming = true
            } else {
                // Hold back trailing partial prefixes like "<|tool" or "``" without latching holdStreaming,
                // so normal prose like "x < 5" resumes cleanly on the next token.
                val holdTailLen = trailingEnvelopePrefixLength(current, streamedPrefixLen)
                val safeEnd = (current.length - holdTailLen).coerceAtLeast(streamedPrefixLen)
                if (safeEnd > streamedPrefixLen) {
                    streamedPrefixLen = safeEnd
                    val combined = combineParagraphs(committedAnswerPrefix, current.substring(0, safeEnd))
                    didStreamAnswer = true // <-- mark streamed
                    callbacks.onAnswerTextUpdated(combined)
                }
            }
        }

        engine.generateStream(prompt, config).collect { event ->
            when (event) {
                is TokenStreamEvent.ThinkingToken -> {
                    if (thinkingBaselineElapsedMs == null) {
                        thinkingBaselineElapsedMs = lastEventElapsedMs
                    }
                    lastEventElapsedMs = maxOf(lastEventElapsedMs, event.elapsedMs)
                    stepThinkingDurationMs = (event.elapsedMs - (thinkingBaselineElapsedMs ?: 0L))
                        .coerceAtLeast(stepThinkingDurationMs)
                    stepThinkingBuffer.append(event.text)
                    isCurrentlyThinking = true
                    emitThinkingState(insideThinking = true)
                }

                is TokenStreamEvent.ToolCallEvent -> {
                    nativeToolCalls.add(event)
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
                        stepThinkingDurationMs = (event.elapsedMs - (thinkingBaselineElapsedMs ?: 0L))
                            .coerceAtLeast(stepThinkingDurationMs)
                        stepThinkingBuffer.append(delta.thoughtText)
                    }
                    lastEventElapsedMs = maxOf(lastEventElapsedMs, event.elapsedMs)

                    if (delta.answerText.isNotEmpty()) {
                        stepAnswerBuffer.append(delta.answerText)
                        maybeStreamCleanAnswerPrefix()
                    }

                    val nextThinkingState = delta.isInsideThinking ||
                        (delta.thoughtText.isNotEmpty() && delta.answerText.isEmpty())
                    if (nextThinkingState || isCurrentlyThinking) {
                        isCurrentlyThinking = nextThinkingState
                        emitThinkingState(insideThinking = isCurrentlyThinking)
                    }
                }

                is TokenStreamEvent.Completed -> {
                    completedFullText = event.fullText
                    val tail = splitter.finish()
                    if (tail.thoughtText.isNotEmpty()) {
                        stepThinkingBuffer.append(tail.thoughtText)
                    }
                    if (tail.answerText.isNotEmpty()) {
                        stepAnswerBuffer.append(tail.answerText)
                    }
                    if (stepAnswerBuffer.isEmpty() && stepThinkingBuffer.isEmpty() && event.fullText.isNotEmpty()) {
                        val fullSplitter = ThinkingStreamSplitter()
                        val d1 = fullSplitter.processChunk(event.fullText)
                        val d2 = fullSplitter.finish()
                        stepThinkingBuffer.append(d1.thoughtText).append(d2.thoughtText)
                        stepAnswerBuffer.append(d1.answerText).append(d2.answerText)
                    }
                    isCurrentlyThinking = false
                    emitThinkingState(insideThinking = false)
                    terminalTelemetry = reconcileTelemetry(
                        reported = event.telemetry,
                        streamedTokens = streamedTokenCount,
                        firstTokenElapsedMs = firstTokenElapsedMs,
                        lastTokenElapsedMs = lastTokenElapsedMs
                    )
                }

                is TokenStreamEvent.Failed -> {
                    val tail = splitter.finish()
                    if (tail.thoughtText.isNotEmpty()) {
                        stepThinkingBuffer.append(tail.thoughtText)
                    }
                    if (tail.answerText.isNotEmpty()) {
                        stepAnswerBuffer.append(tail.answerText)
                    }
                    isCurrentlyThinking = false
                    emitThinkingState(insideThinking = false)
                    terminalErrorMessage = event.message
                }
            }
        }

        val tail = splitter.finish()
        if (tail.thoughtText.isNotEmpty()) {
            stepThinkingBuffer.append(tail.thoughtText)
        }
        if (tail.answerText.isNotEmpty()) {
            stepAnswerBuffer.append(tail.answerText)
        }
        if (isCurrentlyThinking) {
            emitThinkingState(insideThinking = false)
        }

        val rawAnswerText = if (stepAnswerBuffer.isEmpty() && !completedFullText.isNullOrEmpty()) {
            val fullSplitter = ThinkingStreamSplitter()
            val d1 = fullSplitter.processChunk(completedFullText!!)
            val d2 = fullSplitter.finish()
            d1.answerText + d2.answerText
        } else {
            stepAnswerBuffer.toString()
        }

        return ModelStepOutcome(
            rawAnswerText = rawAnswerText,
            thinkingText = stepThinkingBuffer.toString(),
            thinkingDurationMs = stepThinkingDurationMs,
            nativeToolCalls = nativeToolCalls,
            telemetry = terminalTelemetry,
            failedErrorMessage = terminalErrorMessage,
            didStreamAnswer = didStreamAnswer
        )
    }

    private suspend fun executeSingleToolCall(
        call: ParsedToolCall,
        stepIndex: Int,
        traces: MutableList<ToolCallTrace>,
        stepObservations: MutableList<String>,
        hitlModeProvider: () -> HitlApprovalMode,
        callbacks: AgentTurnCallbacks
    ): Int {
        val callId = nextCallId()
        val resolvedTool = toolRegistry.getTool(call.toolName)
        val approvalMode = hitlModeProvider()
        val riskTier = HitlPolicy.riskTierFor(resolvedTool, call.toolName)
        val requiresApproval = HitlPolicy.requiresApproval(resolvedTool, call.toolName, approvalMode)
        val argumentsJson = call.arguments.toString()

        var diffPreview: InlineDiffPreview? = null
        if (call.toolName == ApplyPatchTool.TOOL_NAME && requiresApproval) {
            val dryRunArgs = JsonObject(call.arguments + ("dryRun" to JsonPrimitive(true)))
            val dryRunResult = toolRegistry.invoke(ApplyPatchTool.TOOL_NAME, dryRunArgs)
            diffPreview = buildInlineDiffPreview(call.arguments, dryRunResult)
        }

        val traceIdx = traces.size
        if (requiresApproval) {
            traces.add(
                ToolCallTrace(
                    id = callId,
                    stepIndex = stepIndex,
                    toolName = call.toolName,
                    argumentsJson = argumentsJson,
                    riskTier = riskTier,
                    approvalState = ToolApprovalState.PENDING,
                    status = ToolCallStatus.PENDING_APPROVAL,
                    diffPreview = diffPreview
                )
            )
            callbacks.onToolCallsUpdated(traces.toList(), pendingApprovalCallId = callId)

            val decision = CompletableDeferred<Boolean>()
            pendingApproval = callId to decision
            if (cancelledByStop) {
                decision.cancel(CancellationException("Generation stopped by user"))
                pendingApproval = null
            }

            val approved = try {
                decision.await()
            } finally {
                if (pendingApproval?.first == callId) {
                    pendingApproval = null
                }
            }

            if (!approved) {
                val rejectionOutput = "Tool call '${call.toolName}' was rejected by the user."
                traces[traceIdx] = traces[traceIdx].copy(
                    approvalState = ToolApprovalState.REJECTED,
                    status = ToolCallStatus.REJECTED,
                    output = rejectionOutput,
                    errorCode = USER_REJECTED_ERROR_CODE
                )
                callbacks.onToolCallsUpdated(traces.toList(), pendingApprovalCallId = null)
                stepObservations.add(
                    "Tool ${call.toolName} (success=false, errorCode=$USER_REJECTED_ERROR_CODE):\n$rejectionOutput"
                )
                return traceIdx
            }

            traces[traceIdx] = traces[traceIdx].copy(
                approvalState = ToolApprovalState.APPROVED,
                status = ToolCallStatus.RUNNING
            )
            callbacks.onToolCallsUpdated(traces.toList(), pendingApprovalCallId = null)
        } else {
            traces.add(
                ToolCallTrace(
                    id = callId,
                    stepIndex = stepIndex,
                    toolName = call.toolName,
                    argumentsJson = argumentsJson,
                    riskTier = riskTier,
                    approvalState = ToolApprovalState.AUTO_APPROVED,
                    status = ToolCallStatus.RUNNING,
                    diffPreview = diffPreview
                )
            )
            callbacks.onToolCallsUpdated(traces.toList(), pendingApprovalCallId = null)
        }

        val execArgs = if (call.toolName == ApplyPatchTool.TOOL_NAME) {
            JsonObject(call.arguments + ("dryRun" to JsonPrimitive(false)))
        } else {
            call.arguments
        }

        val startedMs = clockMs()
        val result = toolRegistry.invoke(call.toolName, execArgs)
        val durationMs = (clockMs() - startedMs).coerceAtLeast(0L)

        val finalDiffPreview = if (call.toolName == ApplyPatchTool.TOOL_NAME) {
            buildInlineDiffPreview(call.arguments, result)
        } else {
            diffPreview
        }

        traces[traceIdx] = traces[traceIdx].copy(
            status = if (result.success) ToolCallStatus.SUCCEEDED else ToolCallStatus.FAILED,
            output = result.output,
            errorCode = result.errorCode,
            durationMs = durationMs,
            diffPreview = finalDiffPreview
        )
        callbacks.onToolCallsUpdated(traces.toList(), pendingApprovalCallId = null)

        val truncatedOutput = AgentPromptBuilder.truncateToolOutput(result.output, maxToolOutputChars)
        val observation = buildString {
            append("Tool ").append(call.toolName)
            append(" (success=").append(result.success)
            if (!result.errorCode.isNullOrBlank()) {
                append(", errorCode=").append(result.errorCode)
            }
            append("):\n").append(truncatedOutput)
        }
        stepObservations.add(observation)
        return traceIdx
    }

    private fun buildInlineDiffPreview(
        arguments: JsonObject,
        result: ToolExecutionResult
    ): InlineDiffPreview {
        val argPath = (arguments["path"] as? JsonPrimitive)?.content.orEmpty()
        val patchText = (arguments["patch"] as? JsonPrimitive)?.content.orEmpty()
        return InlineDiffPreview(
            path = result.metadata["path"] ?: argPath,
            linesAdded = result.metadata["linesAdded"]?.toIntOrNull() ?: 0,
            linesRemoved = result.metadata["linesRemoved"]?.toIntOrNull() ?: 0,
            hunksCount = result.metadata["hunksApplied"]?.toIntOrNull() ?: 0,
            unifiedDiffText = patchText,
            dryRunError = if (!result.success) result.output else null
        )
    }

    private fun findEnvelopeStartIndex(text: String, fromIndex: Int): Int {
        val searchStart = fromIndex.coerceAtLeast(0)
        val fenceIdx = text.indexOf("```", startIndex = searchStart)
        val gemmaIdx = text.indexOf(Gemma4ToolCallParser.OPEN_TAG, startIndex = searchStart)
        val braceIdx = text.indexOf('{', startIndex = searchStart)
        val bracketIdx = text.indexOf('[', startIndex = searchStart)
        val candidates = listOf(fenceIdx, gemmaIdx, braceIdx, bracketIdx).filter { it >= 0 }
        return candidates.minOrNull() ?: -1
    }

    private fun trailingEnvelopePrefixLength(text: String, fromIndex: Int): Int {
        val available = text.length - fromIndex.coerceAtLeast(0)
        if (available <= 0) return 0
        var maxHold = 0
        for (marker in STREAM_ENVELOPE_MARKERS) {
            val maxLen = minOf(available, marker.length - 1)
            for (len in maxLen downTo 1) {
                if (text.endsWith(marker.substring(0, len))) {
                    if (len > maxHold) maxHold = len
                    break
                }
            }
        }
        return maxHold
    }
    private fun appendParagraph(builder: StringBuilder, text: String) {
        if (text.isBlank()) return
        if (builder.isNotEmpty()) {
            builder.append("\n\n")
        }
        builder.append(text)
    }

    private fun combineParagraphs(prefix: String, addition: String): String {
        if (prefix.isBlank()) return addition
        if (addition.isBlank()) return prefix
        return "$prefix\n\n$addition"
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

    private fun nextCallId(): String {
        callSequence += 1L
        return "call_${clockMs()}_$callSequence"
    }
}
