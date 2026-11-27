package com.cinchrt.shared.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class StreamingMarkdownParserTest {

    @Test
    fun emptyBlankAndLineEndingNormalization() {
        assertEquals(MarkdownDocument(emptyList()), StreamingMarkdownParser.parse(""))
        assertEquals(MarkdownDocument(emptyList()), StreamingMarkdownParser.parse("   \r\n\t\r  \n "))

        val doc = StreamingMarkdownParser.parse("# Title\r\n\r\nLine 1\rLine 2")
        assertEquals(
            MarkdownDocument(
                listOf(
                    MarkdownBlock.Heading(1, listOf(MarkdownInline.Text("Title"))),
                    MarkdownBlock.Paragraph(listOf(MarkdownInline.Text("Line 1\nLine 2")))
                )
            ),
            doc
        )
    }

    @Test
    fun parsesHeadingsH1ToH6AndNonHeadingEdgeCases() {
        val md = """
            # H1
            ## H2 ##
            ### H3 ###
            #### H4
            ##### H5
            ###### C#
            ####### Not a heading
            #NoSpace
        """.trimIndent()

        val doc = StreamingMarkdownParser.parse(md)
        assertEquals(7, doc.blocks.size)

        val expectedTitles = listOf("H1", "H2", "H3", "H4", "H5", "C#")
        for (level in 1..6) {
            val heading = assertIs<MarkdownBlock.Heading>(doc.blocks[level - 1])
            assertEquals(level, heading.level)
            assertEquals(listOf(MarkdownInline.Text(expectedTitles[level - 1])), heading.inlines)
        }

        val paragraph = assertIs<MarkdownBlock.Paragraph>(doc.blocks[6])
        assertEquals(
            listOf(MarkdownInline.Text("####### Not a heading\n#NoSpace")),
            paragraph.inlines
        )
    }

    @Test
    fun parsesCodeFencesClosedOpenAndVerbatim() {
        val closedWithLang = """
            ```kotlin
            fun greet() = "**not bold**"
            // # not heading
            ```
        """.trimIndent()
        val closedDoc = StreamingMarkdownParser.parse(closedWithLang)
        assertEquals(1, closedDoc.blocks.size)
        val closedFence = assertIs<MarkdownBlock.CodeFence>(closedDoc.blocks[0])
        assertEquals("kotlin", closedFence.language)
        assertEquals("fun greet() = \"**not bold**\"\n// # not heading", closedFence.code)
        assertTrue(closedFence.isClosed)

        val closedNoLang = "```\nplain code\n```"
        val noLangFence = assertIs<MarkdownBlock.CodeFence>(
            StreamingMarkdownParser.parse(closedNoLang).blocks.single()
        )
        assertNull(noLangFence.language)
        assertEquals("plain code", noLangFence.code)
        assertTrue(noLangFence.isClosed)

        val tildeNestedFence = "~~~~markdown\n```\ncode\n```\n~~~~"
        val tildeFence = assertIs<MarkdownBlock.CodeFence>(
            StreamingMarkdownParser.parse(tildeNestedFence).blocks.single()
        )
        assertEquals("markdown", tildeFence.language)
        assertEquals("```\ncode\n```", tildeFence.code)
        assertTrue(tildeFence.isClosed)

        val unclosedPartial = "```kotlin\nfun main()"
        val openFence = assertIs<MarkdownBlock.CodeFence>(
            StreamingMarkdownParser.parse(unclosedPartial).blocks.single()
        )
        assertEquals("kotlin", openFence.language)
        assertEquals("fun main()", openFence.code)
        assertFalse(openFence.isClosed)

        val partialOpeningLine = "```ko"
        val partialOpenFence = assertIs<MarkdownBlock.CodeFence>(
            StreamingMarkdownParser.parse(partialOpeningLine).blocks.single()
        )
        assertEquals("ko", partialOpenFence.language)
        assertEquals("", partialOpenFence.code)
        assertFalse(partialOpenFence.isClosed)
    }

    @Test
    fun parsesHorizontalRulesListsAndBlockQuotes() {
        val md = """
            ---
            - first **item**
            * second `item`
            + third item
            ***
            3. third ordered
            4) fourth ordered

            > Quote line 1
            > Quote **line 2**
            ___
        """.trimIndent()

        val doc = StreamingMarkdownParser.parse(md)
        assertEquals(6, doc.blocks.size)
        assertIs<MarkdownBlock.HorizontalRule>(doc.blocks[0])

        val bulletList = assertIs<MarkdownBlock.BulletList>(doc.blocks[1])
        assertEquals(3, bulletList.items.size)
        assertEquals(
            listOf(
                MarkdownInline.Text("first "),
                MarkdownInline.Bold(listOf(MarkdownInline.Text("item")))
            ),
            bulletList.items[0]
        )
        assertEquals(
            listOf(
                MarkdownInline.Text("second "),
                MarkdownInline.InlineCode("item")
            ),
            bulletList.items[1]
        )
        assertEquals(listOf(MarkdownInline.Text("third item")), bulletList.items[2])

        assertIs<MarkdownBlock.HorizontalRule>(doc.blocks[2])

        val orderedList = assertIs<MarkdownBlock.OrderedList>(doc.blocks[3])
        assertEquals(3, orderedList.startIndex)
        assertEquals(2, orderedList.items.size)
        assertEquals(listOf(MarkdownInline.Text("third ordered")), orderedList.items[0])
        assertEquals(listOf(MarkdownInline.Text("fourth ordered")), orderedList.items[1])

        val quote = assertIs<MarkdownBlock.BlockQuote>(doc.blocks[4])
        assertEquals(
            listOf(
                MarkdownInline.Text("Quote line 1\nQuote "),
                MarkdownInline.Bold(listOf(MarkdownInline.Text("line 2")))
            ),
            quote.inlines
        )

        assertIs<MarkdownBlock.HorizontalRule>(doc.blocks[5])
    }

    @Test
    fun parsesAllInlineFormattingNestingEscapesAndSnakeCase() {
        val md = "Use **bold**, __altBold__, *italic*, _altItalic_, ~~strike~~, " +
            "`code`, ``a `b` c``, [Docs](https://example.com/Kotlin_(v2)), " +
            "**_boldItalic_**, ***triple***, snake_case_identifier, and \\*escaped\\*."

        val paragraph = assertIs<MarkdownBlock.Paragraph>(
            StreamingMarkdownParser.parse(md).blocks.single()
        )

        assertEquals(
            listOf(
                MarkdownInline.Text("Use "),
                MarkdownInline.Bold(listOf(MarkdownInline.Text("bold"))),
                MarkdownInline.Text(", "),
                MarkdownInline.Bold(listOf(MarkdownInline.Text("altBold"))),
                MarkdownInline.Text(", "),
                MarkdownInline.Italic(listOf(MarkdownInline.Text("italic"))),
                MarkdownInline.Text(", "),
                MarkdownInline.Italic(listOf(MarkdownInline.Text("altItalic"))),
                MarkdownInline.Text(", "),
                MarkdownInline.Strikethrough(listOf(MarkdownInline.Text("strike"))),
                MarkdownInline.Text(", "),
                MarkdownInline.InlineCode("code"),
                MarkdownInline.Text(", "),
                MarkdownInline.InlineCode("a `b` c"),
                MarkdownInline.Text(", "),
                MarkdownInline.Link("Docs", "https://example.com/Kotlin_(v2)"),
                MarkdownInline.Text(", "),
                MarkdownInline.Bold(listOf(MarkdownInline.Italic(listOf(MarkdownInline.Text("boldItalic"))))),
                MarkdownInline.Text(", "),
                MarkdownInline.Bold(listOf(MarkdownInline.Italic(listOf(MarkdownInline.Text("triple"))))),
                MarkdownInline.Text(", snake_case_identifier, and *escaped*.")
            ),
            paragraph.inlines
        )
    }

    @Test
    fun unclosedInlineDelimitersFallBackToLiteralTextWithoutDroppingContent() {
        val unclosedSamples = listOf(
            "**bold" to "**bold",
            "__bold" to "__bold",
            "*italic" to "*italic",
            "_italic" to "_italic",
            "~~strike" to "~~strike",
            "`code" to "`code",
            "[label](https://example.com" to "[label](https://example.com",
            "trailing\\" to "trailing\\"
        )

        unclosedSamples.forEach { (input, expectedText) ->
            val doc = StreamingMarkdownParser.parse(input)
            val paragraph = assertIs<MarkdownBlock.Paragraph>(doc.blocks.single())
            assertEquals(listOf(MarkdownInline.Text(expectedText)), paragraph.inlines)
        }
    }

    @Test
    fun prefixStreamingFuzzPreservesAllNonDelimiterContentAtEveryCharacterPrefix() {
        val fullResponse = """
            # Architecture Summary
            Here is **important** _context_ with ~~old~~ `newCode` and **_nested_** plus [reference](https://example.com/path).

            - Verify `snake_case_name` stays intact
            - Run [offline tests](https://example.org/test)

            1. First step
            2. Second step

            > Keep streaming safe

            ---

            ```kotlin
            fun main() {
                println("Hello CinchRT")
            }
            ```
        """.trimIndent()

        for (prefixLen in 0..fullResponse.length) {
            val prefix = fullResponse.substring(0, prefixLen)
            val doc = StreamingMarkdownParser.parse(prefix)

            doc.blocks.forEach { block ->
                if (block is MarkdownBlock.Heading) {
                    assertTrue(block.level in 1..6)
                }
            }

            val expectedLetters = extractAsciiLetters(prefix)
            val actualLetters = extractAsciiLetters(extractDocumentText(doc))
            assertEquals(
                expectedLetters,
                actualLetters,
                "Letter mismatch at prefixLen=$prefixLen for prefix:\n$prefix"
            )
        }
    }

    @Test
    fun pathologicalAndDeeplyNestedInputsExecuteInLinearTimeWithoutStackOverflow() {
        val elapsed = measureTime {
            val repeatedStars = StreamingMarkdownParser.parse("*".repeat(20_000))
            assertEquals(1, repeatedStars.blocks.size)

            val repeatedBackticks = StreamingMarkdownParser.parse("`".repeat(20_000))
            assertEquals(1, repeatedBackticks.blocks.size)

            val repeatedBrackets = StreamingMarkdownParser.parse("[".repeat(20_000))
            assertEquals(1, repeatedBrackets.blocks.size)

            val unclosedStarWords = StreamingMarkdownParser.parse("*a ".repeat(10_000))
            assertEquals(1, unclosedStarWords.blocks.size)

            val unclosedTildeWords = StreamingMarkdownParser.parse("~~a ".repeat(10_000))
            assertEquals(1, unclosedTildeWords.blocks.size)

            val unclosedLinks = StreamingMarkdownParser.parse("[a](".repeat(10_000))
            assertEquals(1, unclosedLinks.blocks.size)

            val deepNested = StreamingMarkdownParser.parse(
                "**".repeat(200) + "deep" + "**".repeat(200)
            )
            assertTrue(extractDocumentText(deepNested).contains("deep"))
        }

        assertTrue(elapsed < 5.seconds, "Expected linear-time execution under 5s, took $elapsed")
    }

    private fun extractAsciiLetters(text: String): String {
        val sb = StringBuilder()
        for (ch in text) {
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun extractDocumentText(doc: MarkdownDocument): String {
        val sb = StringBuilder()
        for (block in doc.blocks) {
            when (block) {
                is MarkdownBlock.Heading -> appendInlinesText(block.inlines, sb)
                is MarkdownBlock.Paragraph -> appendInlinesText(block.inlines, sb)
                is MarkdownBlock.CodeFence -> {
                    block.language?.let { sb.append(it) }
                    sb.append(block.code)
                }
                is MarkdownBlock.BulletList -> block.items.forEach { appendInlinesText(it, sb) }
                is MarkdownBlock.OrderedList -> block.items.forEach { appendInlinesText(it, sb) }
                is MarkdownBlock.BlockQuote -> appendInlinesText(block.inlines, sb)
                MarkdownBlock.HorizontalRule -> Unit
            }
        }
        return sb.toString()
    }

    private fun appendInlinesText(inlines: List<MarkdownInline>, sb: StringBuilder) {
        for (inline in inlines) {
            when (inline) {
                is MarkdownInline.Text -> sb.append(inline.value)
                is MarkdownInline.Bold -> appendInlinesText(inline.children, sb)
                is MarkdownInline.Italic -> appendInlinesText(inline.children, sb)
                is MarkdownInline.Strikethrough -> appendInlinesText(inline.children, sb)
                is MarkdownInline.InlineCode -> sb.append(inline.code)
                is MarkdownInline.Link -> {
                    sb.append(inline.label)
                    sb.append(inline.destination)
                }
            }
        }
    }
}
