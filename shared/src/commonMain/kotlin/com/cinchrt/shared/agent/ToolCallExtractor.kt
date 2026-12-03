package com.cinchrt.shared.agent

import com.cinchrt.shared.engine.TokenStreamEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Normalized tool invocation extracted from either native runtime tool events or JSON fallback text.
 */
data class ParsedToolCall(
    val toolName: String,
    val arguments: JsonObject
)

/**
 * Dual-mode tool call extractor:
 * 1) Prefers native [TokenStreamEvent.ToolCallEvent]s emitted by the runtime.
 * 2) Falls back to parsing JSON tool-call envelopes from fenced code blocks, raw JSON, or
 *    balanced JSON objects/arrays embedded in prose.
 */
object ToolCallExtractor {

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private data class SpanResult(
        val calls: List<ParsedToolCall>,
        val spansToStrip: List<IntRange>
    )

    fun extract(
        nativeToolCalls: List<TokenStreamEvent.ToolCallEvent>,
        answerText: String,
        knownToolNames: Set<String> = emptySet()
    ): List<ParsedToolCall> {
        if (nativeToolCalls.isNotEmpty()) {
            return nativeToolCalls.map { event ->
                ParsedToolCall(
                    toolName = event.toolName,
                    arguments = event.arguments
                )
            }
        }
        return extractFromText(answerText, knownToolNames).calls
    }

    internal fun stripToolEnvelopes(
        answerText: String,
        knownToolNames: Set<String> = emptySet()
    ): String {
        val result = extractFromText(answerText, knownToolNames)
        if (result.spansToStrip.isEmpty()) {
            return answerText.trim()
        }
        val sorted = result.spansToStrip.sortedBy { it.first }
        val kept = StringBuilder(answerText.length)
        var cursor = 0
        for (span in sorted) {
            if (span.first > cursor) {
                kept.appendRange(answerText, cursor, span.first)
            }
            if (span.last + 1 > cursor) {
                cursor = span.last + 1
            }
        }
        if (cursor < answerText.length) {
            kept.appendRange(answerText, cursor, answerText.length)
        }
        return kept.toString().trim()
    }

    private fun extractFromText(
        answerText: String,
        knownToolNames: Set<String>
    ): SpanResult {
        if (answerText.isBlank()) {
            return SpanResult(emptyList(), emptyList())
        }

        // 1. Check fenced markdown code blocks first (`json` blocks, then untagged/other blocks).
        val fencedBlocks = findFencedBlocks(answerText)
        if (fencedBlocks.isNotEmpty()) {
            val jsonBlocks = fencedBlocks.filter { it.language == "json" }
            val jsonMatches = collectFencedMatches(jsonBlocks, knownToolNames)
            if (jsonMatches.calls.isNotEmpty()) {
                return jsonMatches
            }
            val otherBlocks = fencedBlocks.filter { it.language != "json" }
            val otherMatches = collectFencedMatches(otherBlocks, knownToolNames)
            if (otherMatches.calls.isNotEmpty()) {
                return otherMatches
            }
        }

        // 2. Check Gemma 4 `<|tool_call>call:...<tool_call|>` blocks (raw, prose-wrapped, or parallel).
        val gemmaTagged = Gemma4ToolCallParser.extractTagged(answerText)
        if (gemmaTagged.isNotEmpty()) {
            return SpanResult(
                calls = gemmaTagged.map { it.call },
                spansToStrip = gemmaTagged.map { it.range }
            )
        }

        // 3. Check raw trimmed JSON object or array.
        val trimmed = answerText.trim()
        if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
            val rawParsed = parseJsonToolCalls(trimmed, knownToolNames)
            if (rawParsed.isNotEmpty()) {
                return SpanResult(rawParsed, listOf(0 until answerText.length))
            }
        }

        // 4. Balanced `{...}` / `[...]` scanning inside surrounding prose.
        val foundCalls = mutableListOf<ParsedToolCall>()
        val foundSpans = mutableListOf<IntRange>()
        var i = 0
        while (i < answerText.length) {
            val ch = answerText[i]
            if (ch == '{' || ch == '[') {
                val closeCh = if (ch == '{') '}' else ']'
                val endIdx = findBalancedJsonEnd(answerText, i, ch, closeCh)
                if (endIdx > i) {
                    val candidate = answerText.substring(i, endIdx + 1)
                    val parsed = parseJsonToolCalls(candidate, knownToolNames)
                    if (parsed.isNotEmpty()) {
                        foundCalls.addAll(parsed)
                        foundSpans.add(i..endIdx)
                        i = endIdx + 1
                        continue
                    }
                }
            }
            i += 1
        }
        if (foundCalls.isNotEmpty()) {
            return SpanResult(foundCalls, foundSpans)
        }

        // 5. Fallback for decoder-stripped Gemma 4 `call:<knownTool>{...}` calls.
        val gemmaBare = Gemma4ToolCallParser.extractBareKnownCalls(answerText, knownToolNames)
        if (gemmaBare.isNotEmpty()) {
            return SpanResult(
                calls = gemmaBare.map { it.call },
                spansToStrip = gemmaBare.map { it.range }
            )
        }

        return SpanResult(emptyList(), emptyList())
    }

    private data class FencedBlock(
        val language: String,
        val body: String,
        val range: IntRange
    )

    private fun collectFencedMatches(
        blocks: List<FencedBlock>,
        knownToolNames: Set<String>
    ): SpanResult {
        val calls = mutableListOf<ParsedToolCall>()
        val spans = mutableListOf<IntRange>()
        for (block in blocks) {
            val jsonCalls = parseJsonToolCalls(block.body, knownToolNames)
            if (jsonCalls.isNotEmpty()) {
                calls.addAll(jsonCalls)
                spans.add(block.range)
                continue
            }
            val gemmaCalls = Gemma4ToolCallParser.extractTagged(block.body)
            if (gemmaCalls.isNotEmpty()) {
                calls.addAll(gemmaCalls.map { it.call })
                spans.add(block.range)
            }
        }
        return SpanResult(calls, spans)
    }
    private fun findFencedBlocks(text: String): List<FencedBlock> {
        val blocks = mutableListOf<FencedBlock>()
        var cursor = 0
        while (cursor < text.length) {
            val openIdx = text.indexOf("```", startIndex = cursor)
            if (openIdx < 0) break
            val contentStart = openIdx + 3
            val closeIdx = text.indexOf("```", startIndex = contentStart)
            if (closeIdx < 0) break

            val rawInside = text.substring(contentStart, closeIdx)
            val newlineIdx = rawInside.indexOf('\n')
            val (lang, body) = if (newlineIdx >= 0) {
                val header = rawInside.substring(0, newlineIdx).trim().lowercase()
                val rest = rawInside.substring(newlineIdx + 1).trim()
                header to rest
            } else {
                val trimmedInline = rawInside.trim()
                if (trimmedInline.startsWith("json", ignoreCase = true) &&
                    trimmedInline.length > 4 &&
                    trimmedInline[4].isWhitespace()
                ) {
                    "json" to trimmedInline.substring(4).trim()
                } else {
                    "" to trimmedInline
                }
            }

            blocks.add(
                FencedBlock(
                    language = lang,
                    body = body,
                    range = openIdx..(closeIdx + 2)
                )
            )
            cursor = closeIdx + 3
        }
        return blocks
    }

    private fun findBalancedJsonEnd(
        text: String,
        startIdx: Int,
        openChar: Char,
        closeChar: Char
    ): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startIdx until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }

            when (c) {
                '"' -> inString = true
                openChar -> depth += 1
                closeChar -> {
                    depth -= 1
                    if (depth == 0) {
                        return i
                    }
                    if (depth < 0) {
                        return -1
                    }
                }
            }
        }
        return -1
    }

    private fun parseJsonToolCalls(
        rawJson: String,
        knownToolNames: Set<String>
    ): List<ParsedToolCall> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || (!trimmed.startsWith('{') && !trimmed.startsWith('['))) {
            return emptyList()
        }
        val element: JsonElement = try {
            lenientJson.parseToJsonElement(trimmed)
        } catch (_: Throwable) {
            return emptyList()
        }
        return when (element) {
            is JsonObject -> listOfNotNull(parseToolCallObject(element, knownToolNames))
            is JsonArray -> {
                if (element.isEmpty()) return emptyList()
                val parsed = ArrayList<ParsedToolCall>(element.size)
                for (item in element) {
                    val obj = item as? JsonObject ?: return emptyList()
                    val call = parseToolCallObject(obj, knownToolNames) ?: return emptyList()
                    parsed.add(call)
                }
                parsed
            }
            else -> emptyList()
        }
    }

    private fun parseToolCallObject(
        obj: JsonObject,
        knownToolNames: Set<String>
    ): ParsedToolCall? {
        val nameElement = obj["tool"] ?: obj["name"] ?: return null
        val namePrimitive = nameElement as? JsonPrimitive ?: return null
        if (!namePrimitive.isString) return null
        val toolName = namePrimitive.content.trim()
        if (toolName.isEmpty()) return null

        val hasArgumentsKey = "arguments" in obj || "args" in obj
        val arguments = if (hasArgumentsKey) {
            val rawArgs = obj["arguments"] ?: obj["args"]
            rawArgs as? JsonObject ?: return null
        } else {
            if (toolName !in knownToolNames) return null
            JsonObject(emptyMap())
        }
        return ParsedToolCall(toolName = toolName, arguments = arguments)
    }
}
