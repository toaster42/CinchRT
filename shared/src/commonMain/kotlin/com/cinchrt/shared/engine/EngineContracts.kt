package com.cinchrt.shared.engine

import com.cinchrt.shared.benchmark.TokenProvenance
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

data class EngineLoadRequest(
    val modelId: String,
    val modelPath: String,
    val cacheDir: String,
    val backendPolicy: BackendPolicy,
    val maxTokens: Int = 16384, //8192, //Bumped up from the default of 2048 to enable agentic tool calling without overflowing the context window
    val cpuThreads: Int = 4
)

enum class GenerationControl { COMBINED, SEPARATE, UNVERIFIED }

/** One immutable instance per successful engine load. Requested size alone does not prove capacity. */
class ContextCapabilities(
    val modelId: String,
    val runtimeId: String,
    val inferenceBackendId: String,
    val contextWindowRequested: Int?,
    val contextWindowVerified: Int? = null,
    val contextWindowSimulated: Int? = null,
    val templateOverheadTokens: Int? = null,
    val generationControl: GenerationControl = GenerationControl.UNVERIFIED,
    val countingMethod: TokenProvenance = TokenProvenance.UNAVAILABLE,
    val countTokens: ((String) -> Int)? = null
) {
    init {
        require(listOfNotNull(contextWindowRequested, contextWindowVerified, contextWindowSimulated).all { it > 0 })
        require(templateOverheadTokens == null || templateOverheadTokens >= 0)
        require((countingMethod == TokenProvenance.UNAVAILABLE) == (countTokens == null))
    }
}

data class GenerationConfig(
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    val temperature: Float = 0.2f,
    val topK: Int = 40,
    val enableThinking: Boolean = true,
    val thinkingTokenBudget: Int = DEFAULT_THINKING_TOKEN_BUDGET,
    // Checked at stream acquisition so a plan cannot cross a model swap.
    val plannedContext: ContextCapabilities? = null,
) {
    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 4096
        const val MAX_MAX_OUTPUT_TOKENS = 8192
        const val DEFAULT_THINKING_TOKEN_BUDGET = 4096
        const val MAX_THINKING_TOKEN_BUDGET = 8192
    }
}

sealed interface TokenStreamEvent {
    data class ThinkingToken(val text: String, val elapsedMs: Long) : TokenStreamEvent
    data class Token(val text: String, val elapsedMs: Long) : TokenStreamEvent
    data class ToolCallEvent(val toolName: String, val arguments: JsonObject) : TokenStreamEvent
    data class Completed(val fullText: String, val telemetry: GenerationTelemetry) : TokenStreamEvent
    data class Failed(val errorCode: String, val message: String) : TokenStreamEvent
}

interface BackendEngineFactory {
    suspend fun open(request: EngineLoadRequest, backend: HardwareBackend): LoadedBackendEngine
}

interface LoadedBackendEngine {
    val contextCapabilities: ContextCapabilities? get() = null
    val backend: HardwareBackend
    fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent>
    suspend fun close()
}

interface InferenceEngine {
    val contextCapabilities: ContextCapabilities? get() = null
    val activeBackend: HardwareBackend?
    val fallbackHistory: List<FallbackAttempt>
    suspend fun load(request: EngineLoadRequest): Result<HardwareBackend>
    fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent>
    suspend fun unload()
}

class BackendUnavailableException(
    val requestedBackend: HardwareBackend?,
    val attempts: List<FallbackAttempt>,
    override val message: String
) : Exception(message)
