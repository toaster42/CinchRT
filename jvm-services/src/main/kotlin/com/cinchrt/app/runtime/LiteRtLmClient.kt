package com.cinchrt.app.runtime

import com.cinchrt.shared.engine.EngineException
import com.cinchrt.shared.engine.GenerationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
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
    val cacheDir: String? = null,
)

/**
 * Pure-Kotlin exception wrapping mapped LiteRT-LM SDK/JNI errors so callers and JDK 17 tests
 * do not load Java-21 `LiteRtLmJniException`.
 */
class LiteRtLmSdkException(
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Optional SDK-level benchmark snapshot captured after a conversation turn completes.
 */
data class LiteRtLmBenchmarkSnapshot(
    val timeToFirstTokenMs: Long? = null,
    val prefillTokens: Int? = null,
    val prefillTokensPerSec: Double? = null,
    val decodeTokens: Int? = null,
    val decodeTokensPerSec: Double? = null,
)

/**
 * Pure-Kotlin DTO representing a native LiteRT-LM tool call request.
 */
data class LiteRtLmToolCallDto(
    val name: String,
    val arguments: JsonObject,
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
 * Testable adapter around an initialized LiteRT-LM Engine and per-turn Conversation calls.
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
 * Thin factory boundary wrapping LiteRT-LM `Engine` construction and native initialization
 * so [LiteRtLmBackendEngineFactory] can be unit-tested with fakes on JDK 17 and shared across
 * Android (`litertlm-android`) and Desktop (`litertlm-jvm`).
 */
interface LiteRtLmClient {
    val nativeLibraryDir: String
    fun openSession(spec: LiteRtLmEngineSpec): LiteRtLmSessionAdapter
}

/**
 * Pure-Kotlin handle over a single LiteRT-LM conversation turn, isolated from Java-21 SDK types.
 */
interface LiteRtLmConversationHandle : AutoCloseable {
    fun sendMessageStream(prompt: String): Flow<String> =
        sendMessageChunks(prompt)
            .filterIsInstance<LiteRtLmStreamChunk.Text>()
            .map { it.text }

    fun sendMessageChunks(prompt: String): Flow<LiteRtLmStreamChunk>

    fun readBenchmarkSnapshot(): LiteRtLmBenchmarkSnapshot?
    fun cancelProcess()
    override fun close()
}

/**
 * Pure-Kotlin handle over an initialized LiteRT-LM engine instance.
 */
interface LiteRtLmEngineHandle : AutoCloseable {
    fun createConversation(config: GenerationConfig): LiteRtLmConversationHandle
    override fun close()
}

/**
 * Shared thread-safe [LiteRtLmSessionAdapter] coordinating cooperative coroutine cancellation,
 * mutually exclusive `cancelProcess()` / `close()` teardown, and per-turn benchmark snapshots
 * over a platform-supplied [LiteRtLmEngineHandle].
 */
class SdkLiteRtLmSessionAdapter(
    private val engineHandle: LiteRtLmEngineHandle,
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
                    message = "LiteRT-LM session has already been closed.",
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
        private val handle: LiteRtLmConversationHandle,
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
