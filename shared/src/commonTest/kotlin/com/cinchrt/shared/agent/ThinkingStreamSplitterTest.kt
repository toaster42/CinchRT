package com.cinchrt.shared.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThinkingStreamSplitterTest {

    @Test
    fun splitsThinkTagsAcrossOneCharChunksWithoutDroppingOrFlashingTags() {
        val input = "Pre <think>step 1 < 2\nstep 2</think>Final answer!"
        val splitter = ThinkingStreamSplitter()
        val thoughts = StringBuilder()
        val answers = StringBuilder()
        val insideStates = mutableListOf<Boolean>()

        for (ch in input) {
            val delta = splitter.processChunk(ch.toString())
            thoughts.append(delta.thoughtText)
            answers.append(delta.answerText)
            insideStates.add(delta.isInsideThinking)
            assertFalse(answers.contains("<thi"))
            assertFalse(thoughts.contains("</thi"))
        }
        val tail = splitter.finish()
        thoughts.append(tail.thoughtText)
        answers.append(tail.answerText)

        assertEquals("step 1 < 2\nstep 2", thoughts.toString())
        assertEquals("Pre Final answer!", answers.toString())
        assertTrue(insideStates.any { it })
        assertFalse(tail.isInsideThinking)
    }

    @Test
    fun splitsThoughtPipeTagsAcrossTwoCharAndBoundaryChunks() {
        val input = "<|thought|>analyze edge case<|/thought|>Result: 42"
        val splitter = ThinkingStreamSplitter()
        val thoughts = StringBuilder()
        val answers = StringBuilder()

        var i = 0
        while (i < input.length) {
            val chunk = input.substring(i, minOf(i + 2, input.length))
            val delta = splitter.processChunk(chunk)
            thoughts.append(delta.thoughtText)
            answers.append(delta.answerText)
            assertFalse(answers.contains("<|"))
            assertFalse(thoughts.contains("<|/"))
            i += 2
        }
        val tail = splitter.finish()
        thoughts.append(tail.thoughtText)
        answers.append(tail.answerText)

        assertEquals("analyze edge case", thoughts.toString())
        assertEquals("Result: 42", answers.toString())
        assertFalse(tail.isInsideThinking)
    }

    @Test
    fun handlesBoundarySplitTagsAndMultipleThinkingBlocks() {
        val splitter = ThinkingStreamSplitter()
        val chunks = listOf(
            "<th",
            "ink>first",
            "</th",
            "ink>mid ",
            "<|thou",
            "ght|>second<|/thou",
            "ght|>end"
        )
        val thoughts = StringBuilder()
        val answers = StringBuilder()
        for (chunk in chunks) {
            val delta = splitter.processChunk(chunk)
            thoughts.append(delta.thoughtText)
            answers.append(delta.answerText)
        }
        val tail = splitter.finish()
        thoughts.append(tail.thoughtText)
        answers.append(tail.answerText)

        assertEquals("firstsecond", thoughts.toString())
        assertEquals("mid end", answers.toString())
    }

    @Test
    fun finishFlushesIncompleteTagPrefixesWithoutDroppingCharacters() {
        // Incomplete opening tag at end of answer
        val answerSplitter = ThinkingStreamSplitter()
        val d1 = answerSplitter.processChunk("2 < 3 and trailing <th")
        val d2 = answerSplitter.finish()
        assertEquals("2 < 3 and trailing ", d1.answerText)
        assertEquals("<th", d2.answerText)
        assertEquals("", d1.thoughtText + d2.thoughtText)

        // Incomplete closing tag inside unclosed thinking block
        val thinkingSplitter = ThinkingStreamSplitter()
        val t1 = thinkingSplitter.processChunk("<think>reasoning </th")
        assertTrue(t1.isInsideThinking)
        val t2 = thinkingSplitter.finish()
        assertEquals("reasoning </th", t1.thoughtText + t2.thoughtText)
        assertEquals("", t1.answerText + t2.answerText)
        assertFalse(t2.isInsideThinking)
    }

    @Test
    fun falseAlarmPrefixBeforeRealOpeningTagPreservesAllChars() {
        val splitter = ThinkingStreamSplitter()
        val d1 = splitter.processChunk("<th<think>inner</think>out")
        val d2 = splitter.finish()
        assertEquals("inner", d1.thoughtText + d2.thoughtText)
        assertEquals("<thout", d1.answerText + d2.answerText)
    }
}
