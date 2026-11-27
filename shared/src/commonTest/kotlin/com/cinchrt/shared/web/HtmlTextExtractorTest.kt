package com.cinchrt.shared.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HtmlTextExtractorTest {

    @Test
    fun extractsTitleAndStripsScriptStyleNoscriptSvgAndComments() {
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <TITLE>  Kotlin &amp; Coroutines   Guide </TITLE>
              <style type="text/css">body { color: red; }</style>
              <SCRIPT data-info="x > y">alert("secret js");</SCRIPT>
            </head>
            <body>
              <!-- secret comment -->
              <noscript>Enable JS please</noscript>
              <svg viewBox="0 0 10 10"><path d="M0 0"/><text>SVG TEXT</text></svg>
              <h1>Overview</h1>
              <p>Kotlin coroutines simplify async code.</p>
            </body>
            </html>
        """.trimIndent()

        val result = HtmlTextExtractor.extract(html, maxChars = 4000)
        assertEquals("Kotlin & Coroutines Guide", result.title)
        assertFalse(result.truncated)
        assertFalse(result.text.contains("secret js"))
        assertFalse(result.text.contains("color: red"))
        assertFalse(result.text.contains("secret comment"))
        assertFalse(result.text.contains("Enable JS"))
        assertFalse(result.text.contains("SVG TEXT"))
        assertEquals("Overview\n\nKotlin coroutines simplify async code.", result.text)
        assertEquals(result.text.length, result.originalLength)
    }

    @Test
    fun decodesNamedAndNumericEntitiesWithoutDoubleDecoding() {
        val html = """
            <p>&lt;div&gt; &amp; &quot;quotes&quot; &apos;single&apos; &#39;dec&#39; &#x27;hex&#x27;</p>
            <p>Spaces:&nbsp;&nbsp;here &mdash; &ndash; &hellip; &amp;lt;literal&amp;gt; &#x1F680;</p>
            <p>3 < 5 and AT&amp;T &unknown; stay intact</p>
        """.trimIndent()

        val result = HtmlTextExtractor.extract(html, maxChars = 4000)
        assertNull(result.title)
        assertTrue(result.text.contains("<div> & \"quotes\" 'single' 'dec' 'hex'"))
        assertTrue(result.text.contains("Spaces: here \u2014 \u2013 \u2026 &lt;literal&gt; \uD83D\uDE80"))
        assertTrue(result.text.contains("3 < 5 and AT&T &unknown; stay intact"))
    }

    @Test
    fun normalizesWhitespaceAndBlockAndTableCellTags() {
        val html = """
            <div>
              <h2>  Section   One </h2>
              <ul>
                <li>First   item</li>
                <li>Second<br/>line</li>
              </ul>
              <table>
                <tr><th>Key</th><th>Value</th></tr>
                <tr><td>k1</td><td>v1</td></tr>
              </table>
            </div>
        """.trimIndent()

        val result = HtmlTextExtractor.extract(html, maxChars = 4000)
        assertEquals(
            "Section One\n\nFirst item\n\nSecond\nline\n\nKey Value\n\nk1 v1",
            result.text
        )
    }

    @Test
    fun enforcesMaxCharsTruncationAndRecordsOriginalLength() {
        val html = "<p>" + "abcd ".repeat(30).trim() + "</p>"
        val full = HtmlTextExtractor.extract(html, maxChars = 4000)
        assertFalse(full.truncated)
        assertEquals(149, full.originalLength)

        val limited = HtmlTextExtractor.extract(html, maxChars = 40)
        assertTrue(limited.truncated)
        assertEquals(149, limited.originalLength)
        assertEquals(40, limited.text.length)
        assertEquals(full.text.take(40), limited.text)
    }

    @Test
    fun handlesMalformedUnclosedTagsAndLargeInputInLinearTime() {
        val malformed = "<div>Visible text <span class=\"broken"
        val res = HtmlTextExtractor.extract(malformed, maxChars = 4000)
        assertEquals("Visible text", res.text)

        val unclosedScript = "<p>Before</p><script>console.log('never closed')"
        val scriptRes = HtmlTextExtractor.extract(unclosedScript, maxChars = 4000)
        assertEquals("Before", scriptRes.text)

        val largeHtml = buildString {
            append("<title>Big Page</title>")
            repeat(10_000) { idx ->
                append("<div attr=\"x > y\">Item ").append(idx).append("</div>")
            }
        }
        val largeRes = HtmlTextExtractor.extract(largeHtml, maxChars = 500)
        assertEquals("Big Page", largeRes.title)
        assertTrue(largeRes.truncated)
        assertEquals(500, largeRes.text.length)
        assertTrue(largeRes.originalLength > 500)
    }
}
