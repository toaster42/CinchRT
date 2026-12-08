package com.cinchrt.desktop.runtime

import com.cinchrt.app.runtime.LiteRtLmBackendSpec
import com.cinchrt.app.runtime.LiteRtLmBenchmarkSnapshot
import com.cinchrt.app.runtime.LiteRtLmClient
import com.cinchrt.app.runtime.LiteRtLmConversationHandle
import com.cinchrt.app.runtime.LiteRtLmEngineHandle
import com.cinchrt.app.runtime.LiteRtLmEngineSpec
import com.cinchrt.app.runtime.LiteRtLmSdkException
import com.cinchrt.app.runtime.LiteRtLmSessionAdapter
import com.cinchrt.app.runtime.LiteRtLmStreamChunk
import com.cinchrt.app.runtime.LiteRtLmToolCallDto
import com.cinchrt.app.runtime.SdkLiteRtLmSessionAdapter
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Production Desktop [LiteRtLmClient] bound to `com.google.ai.edge.litertlm:litertlm-jvm:0.19.1`.
 *
 * Preloads Windows DXC libraries via [WindowsDxcPreloader] before `Backend.GPU()` initialization
 * and maps Java-21 [LiteRtLmJniException] / [UnsatisfiedLinkError] errors into pure-Kotlin
 * [LiteRtLmSdkException] so `LiteRtLmBackendEngineFactory` + `BackendResolver` automatically fall
 * back from GPU to CPU with recorded `FallbackAttempt` history.
 */
class DesktopLiteRtLmClient internal constructor(
    private val windowsDxcPreloader: WindowsDxcPreloader,
    override val nativeLibraryDir: String = "",
    private val engineOpener: (LiteRtLmEngineSpec) -> LiteRtLmEngineHandle,
) : LiteRtLmClient {

    constructor(
        windowsDxcPreloader: WindowsDxcPreloader,
        nativeLibraryDir: String = "",
    ) : this(
        windowsDxcPreloader = windowsDxcPreloader,
        nativeLibraryDir = nativeLibraryDir,
        engineOpener = ::openSdkEngine,
    )

    override fun openSession(spec: LiteRtLmEngineSpec): LiteRtLmSessionAdapter {
        if (spec.backend is LiteRtLmBackendSpec.Gpu) {
            windowsDxcPreloader.preloadIfNeeded()
        }

        val engineHandle = try {
            engineOpener(spec)
        } catch (jniError: LiteRtLmJniException) {
            throw LiteRtLmSdkException(
                message = jniError.message ?: "LiteRT-LM native configuration/initialization failure",
                cause = jniError,
            )
        } catch (linkError: UnsatisfiedLinkError) {
            throw LiteRtLmSdkException(
                message = linkError.message ?: "LiteRT-LM native library linkage failure",
                cause = linkError,
            )
        }

        return SdkLiteRtLmSessionAdapter(engineHandle)
    }

    private companion object {
        fun openSdkEngine(spec: LiteRtLmEngineSpec): LiteRtLmEngineHandle {
            val sdkConfig = spec.toSdkEngineConfig()
            val engine = Engine(sdkConfig)
            try {
                engine.initialize()
            } catch (error: Throwable) {
                runCatching { engine.close() }
                throw error
            }
            return DesktopLiteRtLmEngineHandle(engine)
        }
    }
}

private class DesktopLiteRtLmEngineHandle(
    private val engine: Engine,
) : LiteRtLmEngineHandle {

    override fun createConversation(config: GenerationConfig): LiteRtLmConversationHandle {
        val samplerConfig = SamplerConfig(
            topK = config.topK.coerceAtLeast(1),
            topP = DEFAULT_TOP_P,
            temperature = config.temperature.toDouble().coerceAtLeast(0.0),
        )
        val conversationConfig = ConversationConfig(
            samplerConfig = samplerConfig,
            automaticToolCalling = false,
            maxOutputToken = config.maxOutputTokens.takeIf { it > 0 },
            thinkingConfig = ThinkingConfig(
                enableThinking = config.enableThinking,
                thinkingTokenBudget = if (config.enableThinking) {
                    config.thinkingTokenBudget.coerceAtLeast(0)
                } else {
                    0
                },
            ),
        )
        val conversation = try {
            engine.createConversation(conversationConfig)
        } catch (jniError: LiteRtLmJniException) {
            throw LiteRtLmSdkException(
                message = jniError.message ?: "LiteRT-LM failed to create conversation",
                cause = jniError,
            )
        } catch (linkError: UnsatisfiedLinkError) {
            throw LiteRtLmSdkException(
                message = linkError.message ?: "LiteRT-LM native error creating conversation",
                cause = linkError,
            )
        }
        return DesktopLiteRtLmConversationHandle(conversation)
    }

    override fun close() {
        engine.close()
    }

    private companion object {
        const val DEFAULT_TOP_P = 0.95
    }
}

private class DesktopLiteRtLmConversationHandle(
    private val conversation: Conversation,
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
                                arguments = toolCall.arguments.toJsonObject(),
                            ),
                        ),
                    )
                }
            }
        } catch (jniError: LiteRtLmJniException) {
            throw LiteRtLmSdkException(
                message = jniError.message ?: "LiteRT-LM native inference failure",
                cause = jniError,
            )
        } catch (linkError: UnsatisfiedLinkError) {
            throw LiteRtLmSdkException(
                message = linkError.message ?: "LiteRT-LM native linkage failure during inference",
                cause = linkError,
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

internal fun LiteRtLmEngineSpec.toSdkEngineConfig(): EngineConfig {
    val sdkBackend = when (val target = backend) {
        is LiteRtLmBackendSpec.Npu -> Backend.NPU(nativeLibraryDir = target.nativeLibraryDir)
        is LiteRtLmBackendSpec.Gpu -> Backend.GPU()
        is LiteRtLmBackendSpec.Cpu -> Backend.CPU(threadCount = target.threadCount.coerceAtLeast(1))
    }
    return EngineConfig(
        modelPath = modelPath,
        backend = sdkBackend,
        maxNumTokens = maxNumTokens,
        cacheDir = cacheDir,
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
        decodeTokensPerSec = decodeSpeed,
    )
}
