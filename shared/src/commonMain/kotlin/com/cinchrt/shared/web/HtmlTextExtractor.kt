package com.cinchrt.shared.web

/**
 * Extracted plain-text representation of an HTML document.
 */
data class ExtractedHtmlText(
    val title: String?,
    val text: String,
    val truncated: Boolean,
    val originalLength: Int
)

/**
 * Linear-time single-pass HTML-to-text extractor.
 *
 * Strips comments, `<script>`, `<style>`, `<noscript>`, `<svg>`, and all HTML tags without
 * backtracking regexes, captures `<title>`, decodes named and numeric HTML entities,
 * normalizes whitespace, and enforces `maxChars` truncation.
 */
object HtmlTextExtractor {

    private val SKIP_CONTENT_TAGS = setOf("script", "style", "noscript", "svg")

    private val BLOCK_TAGS = setOf(
        "p", "div", "br", "li",
        "h1", "h2", "h3", "h4", "h5", "h6",
        "tr", "section", "article", "blockquote", "pre", "hr"
    )

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "mdash" to "\u2014",
        "ndash" to "\u2013",
        "hellip" to "\u2026"
    )

    /**
     * Extracts readable plain text and optional `<title>` from [html], truncating the
     * normalized output to at most [maxChars] characters.
     */
    fun extract(html: String, maxChars: Int = 4000): ExtractedHtmlText {
        require(maxChars >= 0) { "maxChars must be non-negative (got $maxChars)" }
        if (html.isEmpty()) {
            return ExtractedHtmlText(
                title = null,
                text = "",
                truncated = false,
                originalLength = 0
            )
        }

        val rawOut = StringBuilder(html.length)
        var capturedTitle: String? = null
        val n = html.length
        var i = 0

        while (i < n) {
            val ch = html[i]
            when {
                ch == '<' -> {
                    if (startsCommentAt(html, i)) {
                        val endComment = html.indexOf("-->", i + 4)
                        i = if (endComment == -1) n else endComment + 3
                    } else if (i + 1 < n && isTagStartChar(html[i + 1])) {
                        val tagEnd = findTagEnd(html, i + 1)
                        if (tagEnd == -1) {
                            // Unclosed malformed tag: consume linearly to end of input.
                            i = n
                        } else {
                            val parsed = parseTagHeader(html, i + 1, tagEnd)
                            if (!parsed.isClosing && !parsed.isSelfClosing && parsed.name in SKIP_CONTENT_TAGS) {
                                i = findClosingTagEnd(html, tagEnd + 1, parsed.name)
                            } else if (!parsed.isClosing && !parsed.isSelfClosing && parsed.name == "title") {
                                val (closeTagStart, afterCloseTag) = findClosingTagBounds(html, tagEnd + 1, "title")
                                if (capturedTitle == null) {
                                    val rawTitle = html.substring(tagEnd + 1, closeTagStart)
                                    val cleanTitle = normalizeTitle(decodeAndStripInlineTags(rawTitle))
                                    if (cleanTitle.isNotEmpty()) {
                                        capturedTitle = cleanTitle
                                    }
                                }
                                i = afterCloseTag
                            } else {
                                when {
                                    parsed.name in BLOCK_TAGS -> rawOut.append('\n')
                                    parsed.name == "td" || parsed.name == "th" -> rawOut.append(' ')
                                }
                                i = tagEnd + 1
                            }
                        }
                    } else {
                        rawOut.append('<')
                        i++
                    }
                }

                ch == '&' -> {
                    i = decodeEntity(html, i, rawOut)
                }

                else -> {
                    rawOut.append(ch)
                    i++
                }
            }
        }

        val normalized = normalizeBlockText(rawOut)
        val originalLength = normalized.length
        if (originalLength <= maxChars) {
            return ExtractedHtmlText(
                title = capturedTitle,
                text = normalized,
                truncated = false,
                originalLength = originalLength
            )
        }

        val safeLimit = if (maxChars > 0 && normalized[maxChars - 1].isHighSurrogate()) {
            maxChars - 1
        } else {
            maxChars
        }
        return ExtractedHtmlText(
            title = capturedTitle,
            text = normalized.substring(0, safeLimit),
            truncated = true,
            originalLength = originalLength
        )
    }

    private data class ParsedTagHeader(
        val name: String,
        val isClosing: Boolean,
        val isSelfClosing: Boolean
    )

    private fun startsCommentAt(html: String, index: Int): Boolean {
        return index + 3 < html.length &&
            html[index + 1] == '!' &&
            html[index + 2] == '-' &&
            html[index + 3] == '-'
    }

    private fun isTagStartChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch == '/' || ch == '!' || ch == '?'

    private fun findTagEnd(html: String, startAfterOpen: Int): Int {
        var j = startAfterOpen
        var quote: Char? = null
        val n = html.length
        while (j < n) {
            val c = html[j]
            if (quote != null) {
                if (c == quote) {
                    quote = null
                }
            } else {
                when (c) {
                    '\'', '"' -> quote = c
                    '>' -> return j
                }
            }
            j++
        }
        return -1
    }

    private fun parseTagHeader(html: String, start: Int, endExclusive: Int): ParsedTagHeader {
        var pos = start
        val isClosing = pos < endExclusive && html[pos] == '/'
        if (isClosing) {
            pos++
        }
        val nameStart = pos
        while (pos < endExclusive) {
            val c = html[pos]
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9') {
                pos++
            } else {
                break
            }
        }
        val name = html.substring(nameStart, pos).lowercase()

        var tail = endExclusive - 1
        while (tail >= start && html[tail].isWhitespace()) {
            tail--
        }
        val isSelfClosing = !isClosing && tail >= start && html[tail] == '/'
        return ParsedTagHeader(
            name = name,
            isClosing = isClosing,
            isSelfClosing = isSelfClosing
        )
    }

    private fun findClosingTagEnd(html: String, searchFrom: Int, tagName: String): Int {
        return findClosingTagBounds(html, searchFrom, tagName).second
    }

    private fun findClosingTagBounds(
        html: String,
        searchFrom: Int,
        tagName: String
    ): Pair<Int, Int> {
        val n = html.length
        var k = searchFrom
        while (k < n) {
            val closeStart = html.indexOf("</", k)
            if (closeStart == -1) {
                return n to n
            }
            val nameStart = closeStart + 2
            val nameEnd = nameStart + tagName.length
            if (nameEnd <= n && html.regionMatches(nameStart, tagName, 0, tagName.length, ignoreCase = true)) {
                if (nameEnd == n) {
                    return closeStart to n
                }
                val afterName = html[nameEnd]
                if (afterName == '>' || afterName.isWhitespace() || afterName == '/') {
                    val gt = html.indexOf('>', nameEnd)
                    val afterClose = if (gt == -1) n else gt + 1
                    return closeStart to afterClose
                }
            }
            k = nameStart
        }
        return n to n
    }

    private fun decodeAndStripInlineTags(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        val n = raw.length
        while (i < n) {
            val ch = raw[i]
            if (ch == '<' && i + 1 < n && isTagStartChar(raw[i + 1])) {
                val end = findTagEnd(raw, i + 1)
                i = if (end == -1) n else end + 1
            } else if (ch == '&') {
                i = decodeEntity(raw, i, sb)
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun decodeEntity(html: String, ampIndex: Int, out: StringBuilder): Int {
        val maxSearch = minOf(html.length - 1, ampIndex + 12)
        var semi = -1
        for (idx in (ampIndex + 1)..maxSearch) {
            val c = html[idx]
            if (c == ';') {
                semi = idx
                break
            }
            if (c == '&' || c == '<' || c.isWhitespace()) {
                break
            }
        }
        if (semi == -1 || semi == ampIndex + 1) {
            out.append('&')
            return ampIndex + 1
        }

        val entity = html.substring(ampIndex + 1, semi)
        if (entity.startsWith('#')) {
            val codePoint = if (entity.length >= 2 && (entity[1] == 'x' || entity[1] == 'X')) {
                entity.substring(2).takeIf { it.isNotEmpty() }?.toIntOrNull(16)
            } else {
                entity.substring(1).takeIf { it.isNotEmpty() }?.toIntOrNull(10)
            }
            if (codePoint != null && isValidCodePoint(codePoint)) {
                appendCodePoint(out, codePoint)
                return semi + 1
            }
            out.append('&')
            return ampIndex + 1
        }

        val named = NAMED_ENTITIES[entity] ?: NAMED_ENTITIES[entity.lowercase()]
        if (named != null) {
            out.append(named)
            return semi + 1
        }

        out.append('&')
        return ampIndex + 1
    }

    private fun isValidCodePoint(cp: Int): Boolean =
        cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF

    private fun appendCodePoint(out: StringBuilder, cp: Int) {
        if (cp <= 0xFFFF) {
            out.append(Char(cp))
        } else {
            val offset = cp - 0x10000
            val high = Char(0xD800 + (offset ushr 10))
            val low = Char(0xDC00 + (offset and 0x3FF))
            out.append(high)
            out.append(low)
        }
    }

    private fun normalizeTitle(raw: String): String {
        val out = StringBuilder(raw.length)
        var pendingSpace = false
        for (ch in raw) {
            if (ch.isWhitespace() || ch == '\u00A0') {
                if (out.isNotEmpty()) {
                    pendingSpace = true
                }
            } else {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun normalizeBlockText(raw: CharSequence): String {
        val out = StringBuilder(raw.length)
        var pendingNewlines = 0
        var pendingSpace = false
        var hasContent = false

        for (idx in 0 until raw.length) {
            val ch = raw[idx]
            when {
                ch == '\n' || ch == '\r' -> {
                    if (ch == '\n' || idx + 1 >= raw.length || raw[idx + 1] != '\n') {
                        pendingSpace = false
                        if (hasContent && pendingNewlines < 2) {
                            pendingNewlines++
                        }
                    }
                }

                ch == ' ' || ch == '\t' || ch == '\u00A0' || ch == '\u000B' || ch == '\u000C' -> {
                    if (hasContent && pendingNewlines == 0) {
                        pendingSpace = true
                    }
                }

                else -> {
                    if (pendingNewlines > 0) {
                        repeat(pendingNewlines) { out.append('\n') }
                        pendingNewlines = 0
                        pendingSpace = false
                    } else if (pendingSpace) {
                        out.append(' ')
                        pendingSpace = false
                    }
                    out.append(ch)
                    hasContent = true
                }
            }
        }
        return out.toString()
    }
}
