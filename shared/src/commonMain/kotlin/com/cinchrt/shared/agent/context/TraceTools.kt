package com.cinchrt.shared.agent.context

import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolArguments
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.tools.runToolWithValidation
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random

object TraceToolNames {
    const val READ = "read_trace"
    const val SEARCH = "search_trace"
    val reserved = setOf(READ, SEARCH)

    fun checkAvailable(names: Collection<String>) {
        require(names.none { it in reserved }) { "Reserved turn-local trace tool name" }
    }
}

@Serializable
internal data class TracePage(
    val id: String,
    val from: Int,
    val to: Int,
    val text: String,
    val next: String?,
    val capture: ProducerCoverage,
    val store: StoreCoverage,
    val duplicate: Boolean
)

/** Only the current turn's registry holds these opaque cursor bindings. */
internal class TraceTools(private val store: TraceStore, private val maxChars: Int) {
    /** Set by the loop to test the exact next serialized request before issuing a cursor. */
    var pageFits: (String, String, Boolean) -> Boolean = { _, _, _ -> true }
    private data class Position(val line: Int, val offset: Int = 0)
    private data class Request(val id: String, val query: String?, val start: Position)
    private val cursors = mutableMapOf<String, Request>()
    private val visited = mutableSetOf<Pair<Request, Int>>()

    fun overlay(base: ToolRegistry): ToolRegistry {
        TraceToolNames.checkAvailable(base.listToolNames())
        return ToolRegistry(base.listTools() + PageTool(false) + PageTool(true))
    }

    private inner class PageTool(private val search: Boolean) : AgentTool {
        override val name = if (search) TraceToolNames.SEARCH else TraceToolNames.READ
        override val description = if (search) "Find literal text in a captured trace."
            else "Read a captured trace by one-based line or cursor."
        override val parameterSchemaSummary = if (search)
            """{"id":string,"query":string,"cursor"?:string,"limit"?:1..60}"""
            else """{"id":string,"startLine"?:int,"cursor"?:string,"limit"?:1..60}"""
        override val riskTierOverride = ToolRiskTier.READ_ONLY

        override suspend fun execute(arguments: JsonObject) = runToolWithValidation(name) {
            fun error(code: String) = ToolExecutionResult(name, false, code, code)
            val id = ToolArguments.requiredNonBlankString(arguments, "id")
            val query = if (search) ToolArguments.requiredString(arguments, "query") else null
            val cursor = ToolArguments.optionalString(arguments, "cursor")
            val start = ToolArguments.optionalInt(arguments, "startLine", 1, min = 1)
            val limit = ToolArguments.optionalInt(arguments, "limit", 20, 1, 60)
            if (arguments.keys.any { it !in setOf("id", "cursor", "limit", if (search) "query" else "startLine") } ||
                (cursor != null && "startLine" in arguments) ||
                (query != null && (query.isEmpty() || query.length > 512 ||
                    query.encodeToByteArray().decodeToString() != query ||
                    query.count { !it.isLowSurrogate() } > 256 ||
                    '\r' in query || '\n' in query))
            ) return@runToolWithValidation error("INVALID_ARGUMENT")
            val record = store.describe(id) ?: return@runToolWithValidation error("UNKNOWN_TRACE")
            if (store.isStale(id)) return@runToolWithValidation error("STALE_TRACE")
            val request = if (cursor == null) Request(id, query, Position(start))
                else cursors[cursor]?.takeIf { it.id == id && it.query == query }
                    ?: return@runToolWithValidation error("INVALID_CURSOR")
            val output = render(request, record, limit) ?: return@runToolWithValidation error("PAGE_TOO_SMALL")
            ToolExecutionResult(name, true, Json.encodeToString(output), metadata = mapOf(
                "duplicate" to output.duplicate.toString()
            ))
        }
    }

    private fun render(request: Request, record: TraceRecord, limit: Int, ceiling: Int = maxChars): TracePage? {
        val duplicate = (request to limit) in visited
        val template = TracePage(request.id, Int.MAX_VALUE, Int.MAX_VALUE, "", "0".repeat(20),
            record.coverage, record.stored.storeCoverage, duplicate)
        val overhead = Json.encodeToString(template).length
        var room = ceiling - overhead
        if (room < 0) return null
        val text = record.text
        val buffer = StringBuilder()
        var from = 0
        var to = 0
        var matches = 0
        var pending: Position? = null
        var line = 1
        var begin = 0
        while (begin < text.length) {
            val end = text.indexOfAny(charArrayOf('\r', '\n'), begin).let { if (it < 0) text.length else it }
            val after = when {
                end == text.length -> end
                text[end] == '\r' && text.getOrNull(end + 1) == '\n' -> end + 2
                else -> end + 1
            }
            if (line >= request.start.line &&
                (request.query == null || text.substring(begin, end).contains(request.query))) {
                var offset = if (line == request.start.line) request.start.offset else 0
                if (matches == limit) {
                    pending = Position(line, offset)
                    break
                }
                val first = offset
                while (begin + offset < after) {
                    val c = text[begin + offset]
                    val units = if (c.isHighSurrogate() || (c == '\r' && text.getOrNull(begin + offset + 1) == '\n')) 2 else 1
                    val cost = when {
                        c == '\r' && units == 2 -> 4
                        c == '"' || c == '\\' || c == '\n' || c == '\r' || c == '\t' -> 2
                        c < ' ' -> 6
                        else -> units
                    }
                    if (cost > room) break
                    room -= cost
                    offset += units
                }
                if (offset > first) {
                    if (from == 0) from = line
                    to = line
                    matches++
                    buffer.appendRange(text, begin + first, begin + offset)
                }
                if (begin + offset < after) {
                    if (buffer.isEmpty()) return null
                    pending = Position(line, offset)
                    break
                }
            }
            begin = after
            line++
        }
        val next = pending?.let { request.copy(start = it) }
        val key = next?.let { Random.nextLong().toString() }
        val page = template.copy(from = from, to = to, text = buffer.toString(), next = key)
        val encoded = Json.encodeToString(page)
        val name = if (request.query == null) TraceToolNames.READ else TraceToolNames.SEARCH
        if (encoded.length > ceiling || !pageFits(name, encoded, duplicate)) {
            // Retry with a strictly smaller payload before committing cursor or duplicate state.
            if (buffer.isEmpty()) return null
            val used = ceiling - overhead - room
            return render(request, record, limit, overhead + used / 2)
        }
        if (next != null && key != null) cursors[key] = next
        visited.add(request to limit)
        return page
    }
}
