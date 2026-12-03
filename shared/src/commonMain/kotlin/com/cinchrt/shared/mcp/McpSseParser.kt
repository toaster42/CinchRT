package com.cinchrt.shared.mcp

/**
 * Single Server-Sent Events (SSE) frame parsed by [McpSseParser].
 */
data class McpSseEvent(
    val event: String = "message",
    val data: String,
    val id: String? = null
)

/**
 * Stateful, incremental WHATWG Server-Sent Events (SSE) frame parser.
 *
 * Handles arbitrary chunk boundaries including `\r\n` split across chunks, comment lines (`:`),
 * single leading space stripping after `field:`, multi-line `data:` concatenation, and EOF flushing.
 */
class McpSseParser {
    private val lineBuffer = StringBuilder()
    private val dataLines = mutableListOf<String>()
    private var currentEventType: String = DEFAULT_EVENT
    private var lastEventId: String? = null
    private var pendingCr: Boolean = false
    private var seenAnyChar: Boolean = false

    fun feedChunk(chunk: String): List<McpSseEvent> {
        if (chunk.isEmpty()) return emptyList()
        val emitted = mutableListOf<McpSseEvent>()

        for (i in chunk.indices) {
            val ch = chunk[i]
            if (!seenAnyChar) {
                seenAnyChar = true
                if (ch == UTF8_BOM) continue
            }

            if (pendingCr) {
                pendingCr = false
                if (ch == '\n') {
                    continue
                }
            }

            when (ch) {
                '\r' -> {
                    pendingCr = true
                    processCompletedLine(emitted)
                }

                '\n' -> {
                    processCompletedLine(emitted)
                }

                else -> {
                    lineBuffer.append(ch)
                }
            }
        }
        return emitted
    }

    /**
     * Processes any trailing unterminated line and flushes any buffered event at EOF.
     */
    fun finish(): List<McpSseEvent> {
        pendingCr = false
        val emitted = mutableListOf<McpSseEvent>()
        if (lineBuffer.isNotEmpty()) {
            processCompletedLine(emitted)
        }
        flushCurrentEvent(emitted)
        return emitted
    }

    private fun processCompletedLine(emitted: MutableList<McpSseEvent>) {
        val line = lineBuffer.toString()
        lineBuffer.setLength(0)

        if (line.isEmpty()) {
            flushCurrentEvent(emitted)
            return
        }

        if (line.startsWith(':')) {
            return
        }

        val colonIndex = line.indexOf(':')
        val field: String
        val value: String
        if (colonIndex == -1) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colonIndex)
            val rawValue = line.substring(colonIndex + 1)
            value = if (rawValue.startsWith(' ')) rawValue.substring(1) else rawValue
        }

        when (field) {
            "event" -> currentEventType = value.ifEmpty { DEFAULT_EVENT }
            "data" -> dataLines.add(value)
            "id" -> if (!value.contains('\u0000')) {
                lastEventId = value
            }
        }
    }

    private fun flushCurrentEvent(emitted: MutableList<McpSseEvent>) {
        if (dataLines.isNotEmpty()) {
            val data = dataLines.joinToString("\n")
            if (data.isNotEmpty()) {
                emitted.add(
                    McpSseEvent(
                        event = currentEventType,
                        data = data,
                        id = lastEventId
                    )
                )
            }
        }
        dataLines.clear()
        currentEventType = DEFAULT_EVENT
    }

    private companion object {
        const val DEFAULT_EVENT = "message"
        const val UTF8_BOM = '\uFEFF'
    }
}
