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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
    fun sendMessageStream(prompt: String): Flow<String>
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

    override fun streamResponse(prompt: String, config: GenerationConfig): Flow<String> = flow {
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
            turn.sendMessageStream(prompt).collect { text ->
                if (text.isNotEmpty()) {
                    emit(text)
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

        fun sendMessageStream(prompt: String): Flow<String> = handle.sendMessageStream(prompt)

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
            maxOutputToken = config.maxOutputTokens.takeIf { it > 0 }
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

    override fun sendMessageStream(prompt: String): Flow<String> = flow {
        try {
            conversation.sendMessageAsync(Message.of(prompt)).collect { message ->
                val text = extractMessageText(message)
                if (text.isNotEmpty()) {
                    emit(text)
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

internal fun extractMessageText(message: Message): String {
    val textParts = message.contents.contents
        .filterIsInstance<Content.Text>()
        .joinToString(separator = "") { it.text }
    return textParts.ifEmpty { message.toString() }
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
