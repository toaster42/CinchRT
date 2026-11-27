package com.cinchrt.app.runtime

import android.content.Context
import com.cinchrt.shared.engine.EngineException
import com.cinchrt.shared.engine.GenerationConfig
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BenchmarkInfo
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.concurrent.Volatile

/**
 * Pure-Kotlin hardware backend specification isolated from Java-21 LiteRT-LM SDK classes.
 */
sealed interface LiteRtLmBackendSpec {
    data class Npu(val nativeLibraryDir: String) : LiteRtLmBackendSpec
    data object Gpu : LiteRtLmBackendSpec
    data class Cpu(val threadCount: Int) : LiteRtLmBackendSpec
}

/**
 * Pure-Kotlin engine initialization specification passed to [LiteRtLmClient.openSession].
 */
data class LiteRtLmEngineSpec(
    val modelPath: String,
    val backend: LiteRtLmBackendSpec,
    val maxNumTokens: Int? = null,
    val cacheDir: String? = null
)

/**
 * Pure-Kotlin exception wrapping mapped LiteRT-LM SDK/JNI errors so callers and JDK 17 tests
 * do not load Java-21 `LiteRtLmJniException`.
 */
class LiteRtLmSdkException(
    override val message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Optional SDK-level benchmark snapshot captured after a conversation turn completes.
 */
data class LiteRtLmBenchmarkSnapshot(
    val timeToFirstTokenMs: Long? = null,
    val prefillTokens: Int? = null,
    val prefillTokensPerSec: Double? = null,
    val decodeTokens: Int? = null,
    val decodeTokensPerSec: Double? = null
)

/**
 * Pure-Kotlin DTO representing a native LiteRT-LM tool call request.
 */
data class LiteRtLmToolCallDto(
    val name: String,
    val arguments: JsonObject
)

/**
 * Pure-Kotlin stream chunk emitted by [LiteRtLmSessionAdapter.streamChunks].
 */
sealed interface LiteRtLmStreamChunk {
    data class Text(val text: String) : LiteRtLmStreamChunk
    data class Thought(val text: String) : LiteRtLmStreamChunk
    data class ToolCall(val call: LiteRtLmToolCallDto) : LiteRtLmStreamChunk
}

/**
 * Testable adapter around an initialized LiteRT-LM [Engine] and per-turn [Conversation] calls.
 */
interface LiteRtLmSessionAdapter : AutoCloseable {
    /**
     * Streams incremental text chunks for [prompt] using [config].
     *
     * Implementations must support cooperative coroutine cancellation and clean up any active
     * native conversation state on completion, error, or cancellation.
     */
    fun streamResponse(prompt: String, config: GenerationConfig): Flow<String>

    /**
     * Streams typed chunks (text, thought channel, and native tool calls) for [prompt] using
     * [config].
     */
    fun streamChunks(prompt: String, config: GenerationConfig): Flow<LiteRtLmStreamChunk> =
        streamResponse(prompt, config).map { LiteRtLmStreamChunk.Text(it) }

    /**
     * Returns optional SDK-reported timing/token metrics from the most recent completed turn.
     */
    fun lastBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot? = null

    override fun close()
}

/**
 * Thin factory boundary wrapping `com.google.ai.edge.litertlm` [Engine] construction and
 * native initialization so [LiteRtLmBackendEngineFactory] can be unit-tested with fakes on JDK 17.
 */
interface LiteRtLmClient {
    val nativeLibraryDir: String
    fun openSession(spec: LiteRtLmEngineSpec): LiteRtLmSessionAdapter
}

internal interface LiteRtLmConversationHandle : AutoCloseable {
    fun sendMessageStream(prompt: String): Flow<String> =
        sendMessageChunks(prompt)
            .filterIsInstance<LiteRtLmStreamChunk.Text>()
            .map { it.text }

    fun sendMessageChunks(prompt: String): Flow<LiteRtLmStreamChunk>

    fun readBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot?
    fun cancelProcess()
    override fun close()
}

internal interface LiteRtLmEngineHandle : AutoCloseable {
    fun createConversation(config: GenerationConfig): LiteRtLmConversationHandle
    override fun close()
}

/**
 * Production [LiteRtLmClient] bound to `com.google.ai.edge.litertlm:litertlm-android`.
 */
class SdkLiteRtLmClient(context: Context) : LiteRtLmClient {

    private val appContext: Context = context.applicationContext ?: context

    override val nativeLibraryDir: String
        get() = appContext.applicationInfo?.nativeLibraryDir.orEmpty()

    override fun openSession(spec: LiteRtLmEngineSpec): LiteRtLmSessionAdapter {
        val sdkConfig = spec.toSdkEngineConfig()
        val engine = try {
            Engine(sdkConfig)
        } catch (jniError: LiteRtLmJniException) {
            throw LiteRtLmSdkException(
                message = jniError.message ?: "LiteRT-LM native configuration failure",
                cause = jniError
            )
        }
        try {
            engine.initialize()
        } catch (jniError: LiteRtLmJniException) {
            runCatching { engine.close() }
            throw LiteRtLmSdkException(
                message = jniError.message ?: "LiteRT-LM native initialization failure",
                cause = jniError
            )
        } catch (error: Throwable) {
            runCatching { engine.close() }
            throw error
        }
        return SdkLiteRtLmSessionAdapter(SdkLiteRtLmEngineHandle(engine))
    }
}

internal class SdkLiteRtLmSessionAdapter(
    private val engineHandle: LiteRtLmEngineHandle
) : LiteRtLmSessionAdapter {

    private val closeLock = Any()

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var activeTurn: GuardedConversation? = null

    @Volatile
    private var latestBenchmark: LiteRtLmBenchmarkSnapshot? = null

    override fun streamResponse(prompt: String, config: GenerationConfig): Flow<String> =
        streamChunks(prompt, config)
            .filterIsInstance<LiteRtLmStreamChunk.Text>()
            .map { it.text }

    override fun streamChunks(prompt: String, config: GenerationConfig): Flow<LiteRtLmStreamChunk> = flow {
        latestBenchmark = null

        val turn = synchronized(closeLock) {
            if (closed) {
                throw EngineException(
                    errorCode = "ENGINE_CLOSED",
                    message = "LiteRT-LM session has already been closed."
                )
            }
            val handle = engineHandle.createConversation(config)
            GuardedConversation(handle).also { activeTurn = it }
        }

        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) {
                turn.cancelIfOpen()
            }
        }

        try {
            turn.sendMessageChunks(prompt).collect { chunk ->
                when (chunk) {
                    is LiteRtLmStreamChunk.Text -> if (chunk.text.isNotEmpty()) emit(chunk)
                    is LiteRtLmStreamChunk.Thought -> if (chunk.text.isNotEmpty()) emit(chunk)
                    is LiteRtLmStreamChunk.ToolCall -> emit(chunk)
                }
            }
            latestBenchmark = runCatching {
                turn.readBenchmarkSnapshot()
            }.getOrNull()
        } catch (cancelled: CancellationException) {
            turn.cancelIfOpen()
            throw cancelled
        } finally {
            cancelHandle?.dispose()
            synchronized(closeLock) {
                if (activeTurn === turn) {
                    activeTurn = null
                }
            }
            turn.closeOnce()
        }
    }

    override fun lastBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot? = latestBenchmark

    override fun close() {
        synchronized(closeLock) {
            if (closed) return
            closed = true
            val turn = activeTurn
            activeTurn = null
            turn?.cancelIfOpen()
            turn?.closeOnce()
            runCatching { engineHandle.close() }
        }
    }

    private class GuardedConversation(
        private val handle: LiteRtLmConversationHandle
    ) {
        private val lock = Any()
        private var conversationClosed: Boolean = false

        fun sendMessageChunks(prompt: String): Flow<LiteRtLmStreamChunk> =
            handle.sendMessageChunks(prompt)

        fun readBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot? =
            synchronized(lock) {
                if (conversationClosed) null else handle.readBenchmarkSnapshot()
            }

        fun cancelIfOpen() {
            synchronized(lock) {
                if (!conversationClosed) {
                    runCatching { handle.cancelProcess() }
                }
            }
        }

        fun closeOnce() {
            synchronized(lock) {
                if (!conversationClosed) {
                    conversationClosed = true
                    runCatching { handle.close() }
                }
            }
        }
    }
}

private class SdkLiteRtLmEngineHandle(
    private val engine: Engine
) : LiteRtLmEngineHandle {

    override fun createConversation(config: GenerationConfig): LiteRtLmConversationHandle {
        val samplerConfig = SamplerConfig(
            topK = config.topK.coerceAtLeast(1),
            topP = DEFAULT_TOP_P,
            temperature = config.temperature.toDouble().coerceAtLeast(0.0)
        )
        val conversationConfig = ConversationConfig(
            samplerConfig = samplerConfig,
            automaticToolCalling = false,
            maxOutputToken = config.maxOutputTokens.takeIf { it > 0 },
            thinkingConfig = ThinkingConfig(
                enableThinking = config.enableThinking,
                thinkingTokenBudget = if (config.enableThinking) config.thinkingTokenBudget.coerceAtLeast(0) else 0
            )
        )
        val conversation = try {
            engine.createConversation(conversationConfig)
        } catch (jniError: LiteRtLmJniException) {
            throw LiteRtLmSdkException(
                message = jniError.message ?: "LiteRT-LM failed to create conversation",
                cause = jniError
            )
        }
        return SdkLiteRtLmConversationHandle(conversation)
    }

    override fun close() {
        engine.close()
    }

    private companion object {
        const val DEFAULT_TOP_P = 0.95
    }
}

private class SdkLiteRtLmConversationHandle(
    private val conversation: Conversation
) : LiteRtLmConversationHandle {

    override fun sendMessageChunks(prompt: String): Flow<LiteRtLmStreamChunk> = flow {
        try {
            conversation.sendMessageAsync(Message.of(prompt)).collect { message ->
                val thought = message.channels[THOUGHT_CHANNEL]
                if (!thought.isNullOrEmpty()) {
                    emit(LiteRtLmStreamChunk.Thought(thought))
                }

                val text = extractMessageText(message)
                if (text.isNotEmpty()) {
                    emit(LiteRtLmStreamChunk.Text(text))
                }

                for (toolCall in message.toolCalls) {
                    emit(
                        LiteRtLmStreamChunk.ToolCall(
                            LiteRtLmToolCallDto(
                                name = toolCall.name,
                                arguments = toolCall.arguments.toJsonObject()
                            )
                        )
                    )
                }
            }
        } catch (jniError: LiteRtLmJniException) {
            throw LiteRtLmSdkException(
                message = jniError.message ?: "LiteRT-LM native inference failure",
                cause = jniError
            )
        }
    }

    @OptIn(ExperimentalApi::class)
    override fun readBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot? =
        conversation.getBenchmarkInfo().toSnapshot()

    override fun cancelProcess() {
        conversation.cancelProcess()
    }

    override fun close() {
        conversation.close()
    }

    private companion object {
        const val THOUGHT_CHANNEL = "thought"
    }
}

private fun LiteRtLmEngineSpec.toSdkEngineConfig(): EngineConfig {
    val sdkBackend = when (val target = backend) {
        is LiteRtLmBackendSpec.Npu -> Backend.NPU(nativeLibraryDir = target.nativeLibraryDir)
        is LiteRtLmBackendSpec.Gpu -> Backend.GPU()
        is LiteRtLmBackendSpec.Cpu -> Backend.CPU(threadCount = target.threadCount.coerceAtLeast(1))
    }
    return EngineConfig(
        modelPath = modelPath,
        backend = sdkBackend,
        maxNumTokens = maxNumTokens,
        cacheDir = cacheDir
    )
}

private fun extractMessageText(message: Message): String =
    message.contents.contents
        .filterIsInstance<Content.Text>()
        .joinToString(separator = "") { it.text }

private fun Map<*, *>.toJsonObject(): JsonObject = buildJsonObject {
    for ((key, value) in this@toJsonObject) {
        if (key != null) {
            put(key.toString(), value.toJsonElement())
        }
    }
}

private fun Any?.toJsonElement(): JsonElement = when (this) {
    null -> JsonNull
    is JsonElement -> this
    is Boolean -> JsonPrimitive(this)
    is Number -> {
        if ((this is Double && !isFinite()) || (this is Float && !isFinite())) {
            JsonPrimitive(toString())
        } else {
            JsonPrimitive(this)
        }
    }
    is String -> JsonPrimitive(this)
    is Char -> JsonPrimitive(toString())
    is Map<*, *> -> toJsonObject()
    is Iterable<*> -> JsonArray(map { it.toJsonElement() })
    is Array<*> -> JsonArray(map { it.toJsonElement() })
    is IntArray -> JsonArray(map { JsonPrimitive(it) })
    is LongArray -> JsonArray(map { JsonPrimitive(it) })
    is FloatArray -> JsonArray(map { if (it.isFinite()) JsonPrimitive(it) else JsonPrimitive(it.toString()) })
    is DoubleArray -> JsonArray(map { if (it.isFinite()) JsonPrimitive(it) else JsonPrimitive(it.toString()) })
    is BooleanArray -> JsonArray(map { JsonPrimitive(it) })
    is ShortArray -> JsonArray(map { JsonPrimitive(it) })
    is ByteArray -> JsonArray(map { JsonPrimitive(it) })
    is CharArray -> JsonArray(map { JsonPrimitive(it.toString()) })
    else -> JsonPrimitive(toString())
}

private fun BenchmarkInfo.toSnapshot(): LiteRtLmBenchmarkSnapshot {
    val ttftMs = if (timeToFirstTokenInSecond > 0.0 && !timeToFirstTokenInSecond.isNaN()) {
        (timeToFirstTokenInSecond * 1000.0).toLong()
    } else {
        null
    }
    val prefillSpeed = lastPrefillTokensPerSecond.takeIf { it > 0.0 && !it.isNaN() && !it.isInfinite() }
    val decodeSpeed = lastDecodeTokensPerSecond.takeIf { it > 0.0 && !it.isNaN() && !it.isInfinite() }
    return LiteRtLmBenchmarkSnapshot(
        timeToFirstTokenMs = ttftMs,
        prefillTokens = lastPrefillTokenCount.takeIf { it > 0 },
        prefillTokensPerSec = prefillSpeed,
        decodeTokens = lastDecodeTokenCount.takeIf { it > 0 },
        decodeTokensPerSec = decodeSpeed
    )
}
