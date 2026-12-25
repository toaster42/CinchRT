package com.cinchrt.app.chat

import com.cinchrt.shared.chat.ApiEvent
import com.cinchrt.shared.chat.ApiFailure
import com.cinchrt.shared.mcp.McpSseParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal class Failed(val reason: ApiFailure) : Exception()

// Bound bytes before decoding. A complete SSE line always ends on a UTF-8 boundary.
internal suspend fun readCompletion(input: InputStream, send: suspend (ApiEvent) -> Unit) {
    val parser = McpSseParser()
    val line = ByteArrayOutputStream()
    var total = 0
    var frame = 0
    var afterCr = false
    var stopped = false
    var answered = false
    val source = input.buffered()
    while (true) {
        val b = source.read()
        if (b < 0) break
        if (++total > 4 * 1024 * 1024) throw Failed(ApiFailure.LIMIT)
        if (afterCr && b == 10) {
            afterCr = false
            continue
        }
        afterCr = b == 13
        if (++frame > 256 * 1024) throw Failed(ApiFailure.LIMIT)
        if (b != 10 && b != 13) {
            line.write(b)
            continue
        }
        currentCoroutineContext().ensureActive()
        if (line.size() == 0) frame = 0
        val events = parser.feedChunk(line.toByteArray().decodeToString(throwOnInvalidSequence = true) + "\n")
        line.reset()
        for (event in events) {
            require(event.event != "error")
            if (event.data.trim() == "[DONE]") {
                require(answered)
                return
            }
            val obj = Json.parseToJsonElement(event.data).jsonObject
            require("error" !in obj)
            val choices = obj["choices"]?.jsonArray
            if (choices.isNullOrEmpty()) {
                require("usage" in obj)
                continue
            }
            val choice = choices.map { it.jsonObject }.firstOrNull {
                it["index"]?.jsonPrimitive?.int == 0 || ("index" !in it && choices.size == 1)
            } ?: continue
            val delta = choice["delta"]?.jsonObject
            require(delta?.get("tool_calls") == null && delta?.get("function_call") == null)
            val content = delta?.get("content")?.jsonPrimitive
            if (content != null && content != JsonNull) {
                require(content.isString && !stopped)
                if (content.content.isNotEmpty()) {
                    send(ApiEvent.Text(content.content))
                    answered = true
                }
            }
            when (choice["finish_reason"]?.jsonPrimitive?.contentOrNull) {
                null -> require(delta != null)
                "stop" -> stopped = true
                "length" -> throw Failed(ApiFailure.LIMIT)
                else -> throw Failed(ApiFailure.PROTOCOL)
            }
        }
    }
    require(stopped && answered && frame == 0)
}
