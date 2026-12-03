package com.cinchrt.shared.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Depth-tracking recursive-descent parser for Gemma 4 tool-call syntax:
 * - Canonical native strings: `<|tool_call>call:read_file{path:<|"|>AGENTS.md<|"|>}<tool_call|>`
 * - Hybrid JSON quotes:       `<|tool_call>call:read_file{path: "AGENTS.md"}<tool_call|>`
 * - Parallel back-to-back blocks, nested objects/arrays, scalars, and optional `default_api:` prefix.
 * - Optional decoder-stripped `call:<knownTool>{...}` fallback when [knownToolNames] is provided.
 */
internal object Gemma4ToolCallParser {
    const val OPEN_TAG = "<|tool_call>"
    private const val CLOSE_TAG = "<tool_call|>"
    private const val ALT_CLOSE_TAG = "<|tool_call|>"
    private const val CALL_PREFIX = "call:"
    private const val NATIVE_QUOTE = "<|\"|>"
    private const val DEFAULT_NAMESPACE = "default_api:"

    private val INTEGER_REGEX = Regex("^-?(?:0|[1-9]\\d*)$")
    private val FLOAT_REGEX = Regex("^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$")

    data class Match(
        val call: ParsedToolCall,
        val range: IntRange
    )

    fun extractTagged(
        text: String,
        allowMissingClosingTag: Boolean = true,
        stripDefaultNamespace: Boolean = true,
        maxDepth: Int = 64
    ): List<Match> {
        val matches = mutableListOf<Match>()
        var searchFrom = 0

        while (searchFrom < text.length) {
            val startIdx = text.indexOf(OPEN_TAG, startIndex = searchFrom)
            if (startIdx < 0) break

            val cursor = Cursor(text, startIdx + OPEN_TAG.length, maxDepth)
            try {
                cursor.skipWhitespace()
                if (!cursor.consumeLiteral(CALL_PREFIX)) {
                    throw ParseException("Missing '$CALL_PREFIX' at ${cursor.pos}")
                }

                val toolName = normalizeToolName(cursor.parseToolName(), stripDefaultNamespace)
                cursor.skipWhitespace()
                val arguments = cursor.parseObject(depth = 0)
                cursor.skipWhitespace()

                val hasCloseTag = cursor.consumeLiteral(CLOSE_TAG) || cursor.consumeLiteral(ALT_CLOSE_TAG)
                if (!hasCloseTag) {
                    val atSafeBoundary = cursor.isAtEnd() || cursor.startsWith(OPEN_TAG)
                    if (!allowMissingClosingTag || !atSafeBoundary) {
                        throw ParseException("Missing '$CLOSE_TAG' at ${cursor.pos}")
                    }
                }

                matches.add(
                    Match(
                        call = ParsedToolCall(toolName = toolName, arguments = arguments),
                        range = startIdx until cursor.pos
                    )
                )
                searchFrom = cursor.pos
            } catch (_: ParseException) {
                searchFrom = startIdx + OPEN_TAG.length
            }
        }

        return matches
    }

    /**
     * Fallback for decoder-stripped Gemma 4 E2B output (`call:read_file{path:"AGENTS.md"}`)
     * without `<|tool_call>` wrappers. Strictly gated to [knownToolNames] so prose/code
     * snippets cannot trigger false positives.
     */
    fun extractBareKnownCalls(
        text: String,
        knownToolNames: Set<String>,
        stripDefaultNamespace: Boolean = true,
        maxDepth: Int = 64
    ): List<Match> {
        if (knownToolNames.isEmpty()) return emptyList()
        val matches = mutableListOf<Match>()
        var searchFrom = 0

        while (searchFrom < text.length) {
            val startIdx = text.indexOf(CALL_PREFIX, startIndex = searchFrom)
            if (startIdx < 0) break

            val prevChar = if (startIdx > 0) text[startIdx - 1] else null
            if (prevChar != null && (prevChar.isLetterOrDigit() || prevChar == '_')) {
                searchFrom = startIdx + CALL_PREFIX.length
                continue
            }

            val cursor = Cursor(text, startIdx + CALL_PREFIX.length, maxDepth)
            try {
                val toolName = normalizeToolName(cursor.parseToolName(), stripDefaultNamespace)
                if (toolName !in knownToolNames) {
                    searchFrom = startIdx + CALL_PREFIX.length
                    continue
                }
                cursor.skipWhitespace()
                val arguments = cursor.parseObject(depth = 0)
                matches.add(
                    Match(
                        call = ParsedToolCall(toolName = toolName, arguments = arguments),
                        range = startIdx until cursor.pos
                    )
                )
                searchFrom = cursor.pos
            } catch (_: ParseException) {
                searchFrom = startIdx + CALL_PREFIX.length
            }
        }

        return matches
    }

    private fun normalizeToolName(rawName: String, stripDefaultNamespace: Boolean): String =
        if (stripDefaultNamespace) rawName.removePrefix(DEFAULT_NAMESPACE) else rawName

    private class ParseException(message: String) : Exception(message)

    private class Cursor(
        private val input: String,
        var pos: Int,
        private val maxDepth: Int
    ) {
        fun isAtEnd(): Boolean = pos >= input.length

        fun startsWith(literal: String): Boolean = input.startsWith(literal, pos)

        fun consumeLiteral(literal: String): Boolean {
            if (!startsWith(literal)) return false
            pos += literal.length
            return true
        }

        fun skipWhitespace() {
            while (!isAtEnd() && input[pos].isWhitespace()) {
                pos += 1
            }
        }

        fun parseToolName(): String {
            val start = pos
            while (!isAtEnd() && input[pos] != '{' && !input[pos].isWhitespace()) {
                val c = input[pos]
                if (!c.isLetterOrDigit() && c != '_' && c != '-' && c != '.' && c != ':') {
                    throw ParseException("Invalid char '$c' in tool name")
                }
                pos += 1
            }
            if (pos == start) throw ParseException("Empty tool name")
            return input.substring(start, pos)
        }

        fun parseObject(depth: Int): JsonObject {
            if (depth > maxDepth) throw ParseException("Max depth exceeded")
            if (isAtEnd() || input[pos] != '{') throw ParseException("Expected '{'")
            pos += 1
            skipWhitespace()

            val map = linkedMapOf<String, JsonElement>()
            if (!isAtEnd() && input[pos] == '}') {
                pos += 1
                return JsonObject(map)
            }

            while (true) {
                skipWhitespace()
                if (isAtEnd()) throw ParseException("Unterminated object")
                if (input[pos] == '}') {
                    pos += 1 // allow trailing comma
                    break
                }

                val key = parseKey()
                skipWhitespace()
                if (isAtEnd() || input[pos] != ':') throw ParseException("Expected ':' after '$key'")
                pos += 1
                skipWhitespace()

                map[key] = parseValue(depth + 1)
                skipWhitespace()

                if (isAtEnd()) throw ParseException("Unterminated object")
                when (input[pos]) {
                    ',' -> pos += 1
                    '}' -> {
                        pos += 1
                        break
                    }
                    else -> throw ParseException("Expected ',' or '}'")
                }
            }
            return JsonObject(map)
        }

        private fun parseArray(depth: Int): JsonArray {
            if (depth > maxDepth) throw ParseException("Max depth exceeded")
            if (isAtEnd() || input[pos] != '[') throw ParseException("Expected '['")
            pos += 1
            skipWhitespace()

            val items = mutableListOf<JsonElement>()
            if (!isAtEnd() && input[pos] == ']') {
                pos += 1
                return JsonArray(items)
            }

            while (true) {
                skipWhitespace()
                if (isAtEnd()) throw ParseException("Unterminated array")
                if (input[pos] == ']') {
                    pos += 1 // allow trailing comma
                    break
                }

                items.add(parseValue(depth + 1))
                skipWhitespace()

                if (isAtEnd()) throw ParseException("Unterminated array")
                when (input[pos]) {
                    ',' -> pos += 1
                    ']' -> {
                        pos += 1
                        break
                    }
                    else -> throw ParseException("Expected ',' or ']'")
                }
            }
            return JsonArray(items)
        }

        private fun parseValue(depth: Int): JsonElement {
            skipWhitespace()
            if (isAtEnd()) throw ParseException("Unexpected EOF")
            return when {
                startsWith(NATIVE_QUOTE) -> JsonPrimitive(parseNativeString())
                input[pos] == '"' -> JsonPrimitive(parseJsonString())
                input[pos] == '{' -> parseObject(depth)
                input[pos] == '[' -> parseArray(depth)
                else -> parseBareScalar()
            }
        }

        private fun parseKey(): String = when {
            startsWith(NATIVE_QUOTE) -> parseNativeString()
            input[pos] == '"' -> parseJsonString()
            else -> {
                val start = pos
                while (
                    !isAtEnd() &&
                    !input[pos].isWhitespace() &&
                    input[pos] !in KEY_DELIMITERS
                ) {
                    pos += 1
                }
                if (pos == start) throw ParseException("Expected key")
                input.substring(start, pos)
            }
        }

        private fun parseNativeString(): String {
            pos += NATIVE_QUOTE.length
            val endIdx = input.indexOf(NATIVE_QUOTE, startIndex = pos)
            if (endIdx < 0) throw ParseException("Unterminated native string")
            val value = input.substring(pos, endIdx)
            pos = endIdx + NATIVE_QUOTE.length
            return value
        }

        private fun parseJsonString(): String {
            pos += 1 // opening '"'
            val sb = StringBuilder()
            while (!isAtEnd()) {
                val c = input[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (isAtEnd()) throw ParseException("Unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) throw ParseException("Short unicode escape")
                                val hex = input.substring(pos, pos + 4)
                                val codePoint = hex.toIntOrNull(16)
                                    ?: throw ParseException("Bad unicode escape")
                                sb.append(codePoint.toChar())
                                pos += 4
                            }
                            else -> sb.append('\\').append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw ParseException("Unterminated JSON string")
        }

        private fun parseBareScalar(): JsonElement {
            val start = pos
            while (
                !isAtEnd() &&
                input[pos] !in SCALAR_DELIMITERS &&
                !startsWith(CLOSE_TAG) &&
                !startsWith(ALT_CLOSE_TAG)
            ) {
                pos += 1
            }
            val raw = input.substring(start, pos).trim()
            if (raw.isEmpty()) throw ParseException("Empty scalar")

            return when {
                raw == "true" -> JsonPrimitive(true)
                raw == "false" -> JsonPrimitive(false)
                raw == "null" -> JsonNull
                INTEGER_REGEX.matches(raw) -> raw.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(raw)
                FLOAT_REGEX.matches(raw) -> raw.toDoubleOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(raw)
                else -> JsonPrimitive(raw)
            }
        }
    }

    private val KEY_DELIMITERS = charArrayOf(':', ',', '}', '{', '[', ']')
    private val SCALAR_DELIMITERS = charArrayOf(',', '}', ']')
}