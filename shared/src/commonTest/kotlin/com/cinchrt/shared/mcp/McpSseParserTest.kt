package com.cinchrt.shared.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpSseParserTest {

    @Test
    fun parsesEventsAcrossSplitLfAndCrlfChunks() {
        val parser = McpSseParser()

        // Split right between '\r' and '\n', and split inside field/value
        val events1 = parser.feedChunk("event: endp")
        assertTrue(events1.isEmpty())

        val events2 = parser.feedChunk("oint\r")
        assertTrue(events2.isEmpty())

        val events3 = parser.feedChunk("\ndata: /messages?session=abc\r\n\r")
        assertEquals(
            listOf(McpSseEvent(event = "endpoint", data = "/messages?session=abc", id = null)),
            events3
        )

        val events4 = parser.feedChunk("\n")
        assertTrue(events4.isEmpty())

        val events5 = parser.feedChunk("id: 42\ndata: {\"jsonrpc\":\"2.0\"}\n\n")
        assertEquals(
            listOf(McpSseEvent(event = "message", data = "{\"jsonrpc\":\"2.0\"}", id = "42")),
            events5
        )
    }

    @Test
    fun distinguishesSplitCrLfFromConsecutiveCrBlankLines() {
        val parser = McpSseParser()

        // Split '\r' + '\n' is a single line ending, so the second data line stays in the same event
        assertTrue(parser.feedChunk("data: first\r").isEmpty())
        assertTrue(parser.feedChunk("\ndata: second\r").isEmpty())

        // A second '\r' is a separate line ending (blank line) and immediately emits the event
        assertEquals(
            listOf(McpSseEvent(event = "message", data = "first\nsecond", id = null)),
            parser.feedChunk("\r")
        )

        // Subsequent CR-only stream emits cleanly without residual pendingCr interference
        assertEquals(
            listOf(McpSseEvent(event = "ping", data = "ok", id = null)),
            parser.feedChunk("event: ping\rdata: ok\r\r")
        )
    }

    @Test
    fun handlesMultiLineDataCommentsLeadingSpaceStrippingAndReset() {
        val parser = McpSseParser()
        val stream = buildString {
            append(": keepalive comment\n")
            append("event: custom\n")
            append("id: evt-1\n")
            append("data: line one\n")
            append("data:  line two keeps second space\n")
            append("data:line three without space\n")
            append("\n")
            append(": another comment\n")
            append("data: second event\n")
            append("\n")
        }

        val events = parser.feedChunk(stream)
        assertEquals(2, events.size)

        assertEquals("custom", events[0].event)
        assertEquals("evt-1", events[0].id)
        assertEquals(
            "line one\n line two keeps second space\nline three without space",
            events[0].data
        )

        // Event type resets to "message" while id persists per SSE spec
        assertEquals("message", events[1].event)
        assertEquals("evt-1", events[1].id)
        assertEquals("second event", events[1].data)
    }

    @Test
    fun finishFlushesBufferedEventWithoutTrailingBlankLineAndIgnoresBom() {
        val parser = McpSseParser()
        val initial = parser.feedChunk("\uFEFF: ping\n\ndata: {\"ok\":true}")
        assertTrue(initial.isEmpty())

        val flushed = parser.finish()
        assertEquals(
            listOf(McpSseEvent(event = "message", data = "{\"ok\":true}", id = null)),
            flushed
        )

        // Calling finish again is idempotent
        assertTrue(parser.finish().isEmpty())

        val emptyParser = McpSseParser()
        assertTrue(emptyParser.feedChunk("event: empty\n\n").isEmpty())
        assertNull(emptyParser.finish().firstOrNull())
    }
}
