package com.cinchrt.shared.markdown

/**
 * Pure-Kotlin, zero-dependency, linear-time (`O(n)`) Markdown parser designed for
 * prefix-stable incremental rendering of streaming LLM responses.
 *
 * Unclosed code fences and unclosed inline delimiters at EOF fall back cleanly to
 * open blocks or literal text without throwing or dropping content.
 */
object StreamingMarkdownParser {
    private const val MAX_INLINE_DEPTH = 16
    private const val MAX_LINK_PAREN_DEPTH = 4
    private const val MAX_LEADING_SPACES = 3
    private const val MAX_ORDERED_DIGITS = 9

    /**
     * Parses [markdown] into a prefix-stable [MarkdownDocument].
     * Safe for arbitrary partial streaming prefixes (unclosed fences or inline delimiters).
     */
    fun parse(markdown: String): MarkdownDocument {
        if (markdown.isEmpty()) return MarkdownDocument(emptyList())
        val normalized = normalizeLineEndings(markdown)
        if (normalized.isBlank()) return MarkdownDocument(emptyList())

        val lines = normalized.split('\n')
        val blocks = ArrayList<MarkdownBlock>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }

            val fence = parseFenceOpening(line)
            if (fence != null) {
                val contentStart = i + 1
                var closeLine = contentStart
                var isClosed = false
                while (closeLine < lines.size) {
                    if (isClosingFence(lines[closeLine], fence.fenceChar, fence.fenceLength)) {
                        isClosed = true
                        break
                    }
                    closeLine++
                }
                val code = if (contentStart < closeLine) {
                    joinLines(lines, contentStart, closeLine)
                } else {
                    ""
                }
                blocks.add(
                    MarkdownBlock.CodeFence(
                        language = fence.language,
                        code = code,
                        isClosed = isClosed
                    )
                )
                i = if (isClosed) closeLine + 1 else lines.size
                continue
            }

            if (isHorizontalRule(line)) {
                blocks.add(MarkdownBlock.HorizontalRule)
                i++
                continue
            }

            val heading = parseHeading(line)
            if (heading != null) {
                blocks.add(MarkdownBlock.Heading(heading.level, parseInlines(heading.body)))
                i++
                continue
            }

            val firstQuote = parseBlockQuoteLine(line)
            if (firstQuote != null) {
                val quoteLines = ArrayList<String>()
                quoteLines.add(firstQuote)
                i++
                while (i < lines.size) {
                    val nextQuote = parseBlockQuoteLine(lines[i]) ?: break
                    quoteLines.add(nextQuote)
                    i++
                }
                blocks.add(MarkdownBlock.BlockQuote(parseInlines(quoteLines.joinToString("\n"))))
                continue
            }

            val firstBullet = parseBulletItem(line)
            if (firstBullet != null) {
                val items = ArrayList<List<MarkdownInline>>()
                items.add(parseInlines(firstBullet))
                i++
                while (i < lines.size) {
                    val current = lines[i]
                    if (isHorizontalRule(current)) break
                    val nextBullet = parseBulletItem(current) ?: break
                    items.add(parseInlines(nextBullet))
                    i++
                }
                blocks.add(MarkdownBlock.BulletList(items))
                continue
            }

            val firstOrdered = parseOrderedItem(line)
            if (firstOrdered != null) {
                val items = ArrayList<List<MarkdownInline>>()
                items.add(parseInlines(firstOrdered.body))
                i++
                while (i < lines.size) {
                    val nextOrdered = parseOrderedItem(lines[i]) ?: break
                    items.add(parseInlines(nextOrdered.body))
                    i++
                }
                blocks.add(MarkdownBlock.OrderedList(firstOrdered.number, items))
                continue
            }

            val parsedTable = tryParseTable(lines, i)
            if (parsedTable != null) {
                blocks.add(parsedTable.table)
                i = parsedTable.nextLineIndex
                continue
            }

            val paragraphLines = ArrayList<String>()
            paragraphLines.add(line)
            i++
            while (i < lines.size) {
                val next = lines[i]
                if (next.isBlank() || isBlockStarter(next) || canStartTableAt(lines, i)) break
                paragraphLines.add(next)
                i++
            }
            val inlines = parseInlines(paragraphLines.joinToString("\n"))
            if (inlines.isNotEmpty()) {
                blocks.add(MarkdownBlock.Paragraph(inlines))
            }
        }

        return MarkdownDocument(blocks)
    }

    private fun normalizeLineEndings(input: String): String {
        if ('\r' !in input) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '\r') {
                sb.append('\n')
                if (i + 1 < input.length && input[i + 1] == '\n') {
                    i += 2
                } else {
                    i++
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun joinLines(lines: List<String>, start: Int, endExclusive: Int): String {
        val sb = StringBuilder()
        for (idx in start until endExclusive) {
            if (idx > start) sb.append('\n')
            sb.append(lines[idx])
        }
        return sb.toString()
    }

    private fun countLeadingSpaces(line: String): Int {
        var count = 0
        while (count < line.length && count <= MAX_LEADING_SPACES && line[count] == ' ') {
            count++
        }
        return count
    }

    private fun isBlockStarter(line: String): Boolean {
        return parseFenceOpening(line) != null ||
            isHorizontalRule(line) ||
            parseHeading(line) != null ||
            parseBlockQuoteLine(line) != null ||
            parseBulletItem(line) != null ||
            parseOrderedItem(line) != null
    }

    private data class FenceOpening(
        val fenceChar: Char,
        val fenceLength: Int,
        val language: String?
    )

    private fun parseFenceOpening(line: String): FenceOpening? {
        val pos = countLeadingSpaces(line)
        if (pos > MAX_LEADING_SPACES || pos >= line.length) return null
        val fenceChar = line[pos]
        if (fenceChar != '`' && fenceChar != '~') return null

        var end = pos
        while (end < line.length && line[end] == fenceChar) {
            end++
        }
        val fenceLength = end - pos
        if (fenceLength < 3) return null

        val info = line.substring(end)
        // CommonMark: backtick fence info strings cannot contain backticks (e.g. ```inline```).
        if (fenceChar == '`' && '`' in info) return null

        val language = info.trim().ifEmpty { null }
        return FenceOpening(fenceChar, fenceLength, language)
    }

    private fun isClosingFence(line: String, fenceChar: Char, minLength: Int): Boolean {
        val pos = countLeadingSpaces(line)
        if (pos > MAX_LEADING_SPACES || pos >= line.length) return false
        if (line[pos] != fenceChar) return false

        var end = pos
        while (end < line.length && line[end] == fenceChar) {
            end++
        }
        if (end - pos < minLength) return false

        for (i in end until line.length) {
            val ch = line[i]
            if (ch != ' ' && ch != '\t') return false
        }
        return true
    }

    private fun isHorizontalRule(line: String): Boolean {
        val pos = countLeadingSpaces(line)
        if (pos > MAX_LEADING_SPACES || pos >= line.length) return false
        val marker = line[pos]
        if (marker != '-' && marker != '*' && marker != '_') return false

        var markerCount = 0
        for (i in pos until line.length) {
            val ch = line[i]
            when (ch) {
                marker -> markerCount++
                ' ', '\t' -> Unit
                else -> return false
            }
        }
        return markerCount >= 3
    }

    private data class ParsedHeading(val level: Int, val body: String)

    private fun parseHeading(line: String): ParsedHeading? {
        val pos = countLeadingSpaces(line)
        if (pos > MAX_LEADING_SPACES || pos >= line.length) return null
        if (line[pos] != '#') return null

        var hashEnd = pos
        while (hashEnd < line.length && line[hashEnd] == '#') {
            hashEnd++
        }
        val level = hashEnd - pos
        if (level !in 1..6) return null

        if (hashEnd < line.length && line[hashEnd] != ' ' && line[hashEnd] != '\t') {
            return null
        }

        var bodyStart = hashEnd
        while (bodyStart < line.length && (line[bodyStart] == ' ' || line[bodyStart] == '\t')) {
            bodyStart++
        }
        var bodyEnd = line.length
        while (bodyEnd > bodyStart && (line[bodyEnd - 1] == ' ' || line[bodyEnd - 1] == '\t')) {
            bodyEnd--
        }

        // Strip optional closing sequence of `#` characters preceded by whitespace.
        if (bodyEnd > bodyStart && line[bodyEnd - 1] == '#') {
            var trailingHashStart = bodyEnd
            while (trailingHashStart > bodyStart && line[trailingHashStart - 1] == '#') {
                trailingHashStart--
            }
            if (trailingHashStart == bodyStart) {
                bodyEnd = bodyStart
            } else if (line[trailingHashStart - 1] == ' ' || line[trailingHashStart - 1] == '\t') {
                var trimmedEnd = trailingHashStart
                while (trimmedEnd > bodyStart && (line[trimmedEnd - 1] == ' ' || line[trimmedEnd - 1] == '\t')) {
                    trimmedEnd--
                }
                bodyEnd = trimmedEnd
            }
        }

        val body = if (bodyStart < bodyEnd) line.substring(bodyStart, bodyEnd) else ""
        return ParsedHeading(level, body)
    }

    private fun parseBlockQuoteLine(line: String): String? {
        val pos = countLeadingSpaces(line)
        if (pos > MAX_LEADING_SPACES || pos >= line.length) return null
        if (line[pos] != '>') return null

        var contentStart = pos + 1
        if (contentStart < line.length && (line[contentStart] == ' ' || line[contentStart] == '\t')) {
            contentStart++
        }
        return line.substring(contentStart)
    }

    private fun parseBulletItem(line: String): String? {
        val pos = countLeadingSpaces(line)
        if (pos > MAX_LEADING_SPACES || pos + 1 >= line.length) return null
        val marker = line[pos]
        if (marker != '-' && marker != '*' && marker != '+') return null
        val after = line[pos + 1]
        if (after != ' ' && after != '\t') return null
        return line.substring(pos + 2)
    }

    private data class ParsedOrderedItem(val number: Int, val body: String)

    private fun parseOrderedItem(line: String): ParsedOrderedItem? {
        val pos = countLeadingSpaces(line)
        if (pos > MAX_LEADING_SPACES || pos >= line.length) return null

        var digitEnd = pos
        while (digitEnd < line.length && line[digitEnd] in '0'..'9') {
            digitEnd++
            if (digitEnd - pos > MAX_ORDERED_DIGITS) return null
        }
        if (digitEnd == pos || digitEnd + 1 >= line.length) return null

        val punctuation = line[digitEnd]
        if (punctuation != '.' && punctuation != ')') return null
        val after = line[digitEnd + 1]
        if (after != ' ' && after != '\t') return null

        val number = line.substring(pos, digitEnd).toIntOrNull() ?: return null
        return ParsedOrderedItem(number, line.substring(digitEnd + 2))
    }

    private data class ParsedTable(
        val table: MarkdownBlock.Table,
        val nextLineIndex: Int
    )

    private fun canStartTableAt(lines: List<String>, index: Int): Boolean {
        return parseTableHeaderAndAlignments(lines, index) != null
    }

    private fun parseTableHeaderAndAlignments(
        lines: List<String>,
        startIndex: Int
    ): Pair<List<String>, List<TableAlignment>>? {
        if (startIndex + 1 >= lines.size) return null
        val headerLine = lines[startIndex]
        if (headerLine.isBlank() || isBlockStarter(headerLine)) return null
        val headerCells = splitPipeRow(headerLine) ?: return null
        if (headerCells.isEmpty()) return null
        val alignments = parseDelimiterRow(lines[startIndex + 1], headerCells.size) ?: return null
        return headerCells to alignments
    }

    private fun tryParseTable(lines: List<String>, startIndex: Int): ParsedTable? {
        val (headerCells, alignments) = parseTableHeaderAndAlignments(lines, startIndex) ?: return null
        val columnCount = headerCells.size
        val headers = headerCells.map { parseInlines(it) }
        val rows = ArrayList<List<List<MarkdownInline>>>()

        var rowIdx = startIndex + 2
        while (rowIdx < lines.size) {
            val rowLine = lines[rowIdx]
            if (rowLine.isBlank() || isBlockStarter(rowLine)) break
            val rawCells = splitPipeRow(rowLine) ?: break
            val normalizedRow = ArrayList<List<MarkdownInline>>(columnCount)
            for (col in 0 until columnCount) {
                if (col < rawCells.size) {
                    normalizedRow.add(parseInlines(rawCells[col]))
                } else {
                    normalizedRow.add(emptyList())
                }
            }
            rows.add(normalizedRow)
            rowIdx++
        }

        return ParsedTable(
            table = MarkdownBlock.Table(
                headers = headers,
                alignments = alignments,
                rows = rows
            ),
            nextLineIndex = rowIdx
        )
    }

    private fun parseDelimiterRow(line: String, expectedColumns: Int): List<TableAlignment>? {
        if (expectedColumns <= 0 || isBlockStarter(line)) return null
        val cells = splitPipeRow(line) ?: return null
        if (cells.size != expectedColumns) return null
        val alignments = ArrayList<TableAlignment>(cells.size)
        for (cell in cells) {
            val alignment = parseDelimiterCell(cell) ?: return null
            alignments.add(alignment)
        }
        return alignments
    }

    private fun parseDelimiterCell(cell: String): TableAlignment? {
        if (cell.isEmpty()) return null
        var start = 0
        var end = cell.length
        val hasLeftColon = cell[start] == ':'
        if (hasLeftColon) start++
        val hasRightColon = start < end && cell[end - 1] == ':'
        if (hasRightColon) end--
        if (start >= end) return null
        for (idx in start until end) {
            if (cell[idx] != '-') return null
        }
        return when {
            hasLeftColon && hasRightColon -> TableAlignment.CENTER
            hasRightColon -> TableAlignment.RIGHT
            else -> TableAlignment.LEFT
        }
    }

    private fun splitPipeRow(line: String): List<String>? {
        if ('|' !in line) return null

        val nextBacktickRun = if ('`' in line) buildNextBacktickRun(line) else emptyMap()
        val pipeIndices = ArrayList<Int>()
        var pos = 0
        while (pos < line.length) {
            val ch = line[pos]
            if (ch == '\\' && pos + 1 < line.length && isEscapablePunctuation(line[pos + 1])) {
                pos += 2
                continue
            }
            if (ch == '`') {
                val runStart = pos
                while (pos < line.length && line[pos] == '`') {
                    pos++
                }
                val tickCount = pos - runStart
                val closeStart = nextBacktickRun[runStart]
                if (closeStart != null) {
                    pos = closeStart + tickCount
                }
                continue
            }
            if (ch == '|') {
                pipeIndices.add(pos)
            }
            pos++
        }

        if (pipeIndices.isEmpty()) return null

        var firstNonSpace = 0
        while (firstNonSpace < line.length && line[firstNonSpace].isWhitespace()) {
            firstNonSpace++
        }
        var lastNonSpace = line.length - 1
        while (lastNonSpace > firstNonSpace && line[lastNonSpace].isWhitespace()) {
            lastNonSpace--
        }

        val hasLeadingPipe = pipeIndices.first() == firstNonSpace
        val firstInternalPipeIdx = if (hasLeadingPipe) 1 else 0
        val contentStart = if (hasLeadingPipe) firstNonSpace + 1 else firstNonSpace

        val hasTrailingPipe =
            pipeIndices.last() == lastNonSpace && pipeIndices.size - 1 >= firstInternalPipeIdx
        val lastInternalPipeExclusive = if (hasTrailingPipe) pipeIndices.size - 1 else pipeIndices.size
        val contentEnd = if (hasTrailingPipe) lastNonSpace else lastNonSpace + 1

        val cells = ArrayList<String>(lastInternalPipeExclusive - firstInternalPipeIdx + 1)
        var segmentStart = contentStart
        for (idx in firstInternalPipeIdx until lastInternalPipeExclusive) {
            val pipePos = pipeIndices[idx]
            cells.add(line.substring(segmentStart, pipePos).trim())
            segmentStart = pipePos + 1
        }
        cells.add(line.substring(segmentStart, contentEnd).trim())
        return cells
    }

    private class FailedScanBounds {
        var from: Int = Int.MAX_VALUE
        var limit: Int = -1

        fun isKnownToFail(start: Int, end: Int): Boolean =
            start >= from && end <= limit

        fun recordFailure(start: Int, end: Int) {
            if (end > limit) {
                from = start
                limit = end
            } else if (end == limit && start < from) {
                from = start
            }
        }
    }

    private class InlineScanContext(
        val text: String,
        val nextBacktickRun: Map<Int, Int>
    ) {
        val failedDoubleStar = FailedScanBounds()
        val failedSingleStar = FailedScanBounds()
        val failedDoubleUnderscore = FailedScanBounds()
        val failedSingleUnderscore = FailedScanBounds()
        val failedDoubleTilde = FailedScanBounds()

        fun failedBoundsFor(delimChar: Char, isDouble: Boolean): FailedScanBounds = when {
            delimChar == '*' && isDouble -> failedDoubleStar
            delimChar == '*' -> failedSingleStar
            delimChar == '_' && isDouble -> failedDoubleUnderscore
            delimChar == '_' -> failedSingleUnderscore
            else -> failedDoubleTilde
        }
    }

    private fun parseInlines(input: String): List<MarkdownInline> {
        if (input.isEmpty()) return emptyList()
        val nextBacktickRun = buildNextBacktickRun(input)
        val context = InlineScanContext(input, nextBacktickRun)
        return parseInlinesRange(context, start = 0, end = input.length, depth = 0)
    }

    private fun buildNextBacktickRun(input: String): Map<Int, Int> {
        if ('`' !in input) return emptyMap()
        val nextByStart = HashMap<Int, Int>()
        val prevByLen = HashMap<Int, Int>()
        var i = 0
        while (i < input.length) {
            if (input[i] == '`') {
                val runStart = i
                while (i < input.length && input[i] == '`') {
                    i++
                }
                val len = i - runStart
                val prev = prevByLen.put(len, runStart)
                if (prev != null) {
                    nextByStart[prev] = runStart
                }
            } else {
                i++
            }
        }
        return nextByStart
    }

    private fun parseInlinesRange(
        ctx: InlineScanContext,
        start: Int,
        end: Int,
        depth: Int
    ): List<MarkdownInline> {
        if (start >= end) return emptyList()

        val s = ctx.text
        val result = ArrayList<MarkdownInline>()
        val textBuffer = StringBuilder()

        fun flushText() {
            if (textBuffer.isNotEmpty()) {
                result.add(MarkdownInline.Text(textBuffer.toString()))
                textBuffer.clear()
            }
        }

        var pos = start
        while (pos < end) {
            val ch = s[pos]

            // Backslash escape
            if (ch == '\\') {
                if (pos + 1 < end && isEscapablePunctuation(s[pos + 1])) {
                    textBuffer.append(s[pos + 1])
                    pos += 2
                } else {
                    textBuffer.append('\\')
                    pos++
                }
                continue
            }

            // Inline code span (`...` or ``...``)
            if (ch == '`') {
                val runStart = pos
                var runEnd = pos
                while (runEnd < end && s[runEnd] == '`') {
                    runEnd++
                }
                val tickCount = runEnd - runStart
                val closeStart = ctx.nextBacktickRun[runStart]
                if (closeStart != null && closeStart + tickCount <= end) {
                    flushText()
                    val rawCode = s.substring(runEnd, closeStart)
                    result.add(MarkdownInline.InlineCode(normalizeInlineCode(rawCode)))
                    pos = closeStart + tickCount
                } else {
                    textBuffer.append(s.substring(runStart, runEnd))
                    pos = runEnd
                }
                continue
            }

            // Beyond max nesting depth, keep remaining non-code/non-escaped tokens literal.
            if (depth >= MAX_INLINE_DEPTH) {
                textBuffer.append(ch)
                pos++
                continue
            }

            // Markdown links: [label](destination)
            if (ch == '[') {
                val parsedLink = tryParseLink(s, pos, end)
                if (parsedLink != null) {
                    flushText()
                    result.add(MarkdownInline.Link(parsedLink.label, parsedLink.destination))
                    pos = parsedLink.nextIndex
                    continue
                }
                textBuffer.append('[')
                pos++
                continue
            }

            // Strikethrough: ~~text~~
            if (ch == '~') {
                var runEnd = pos
                while (runEnd < end && s[runEnd] == '~') {
                    runEnd++
                }
                val runLen = runEnd - pos
                if (runLen == 2 && pos + 2 < end && !s[pos + 2].isWhitespace()) {
                    val closePos = findClosingDoubleTilde(ctx, pos + 2, end)
                    if (closePos != -1) {
                        flushText()
                        val children = parseInlinesRange(ctx, pos + 2, closePos, depth + 1)
                        result.add(MarkdownInline.Strikethrough(children))
                        pos = closePos + 2
                        continue
                    }
                }
                textBuffer.append(s.substring(pos, runEnd))
                pos = runEnd
                continue
            }

            // Bold / Italic: **, __, *, _
            if (ch == '*' || ch == '_') {
                var runEnd = pos
                while (runEnd < end && s[runEnd] == ch) {
                    runEnd++
                }
                val runLen = runEnd - pos

                if (runLen >= 4) {
                    textBuffer.append(s.substring(pos, runEnd))
                    pos = runEnd
                    continue
                }

                if (runLen >= 2) {
                    if (canOpenDelimiter(s, pos, 2, ch, end)) {
                        val closePos = findClosingDouble(ctx, pos + 2, end, ch)
                        if (closePos != -1) {
                            flushText()
                            val children = parseInlinesRange(ctx, pos + 2, closePos, depth + 1)
                            result.add(MarkdownInline.Bold(children))
                            pos = closePos + 2
                            continue
                        }
                    }
                    textBuffer.append(s.substring(pos, pos + 2))
                    pos += 2
                    continue
                }

                // runLen == 1
                if (canOpenDelimiter(s, pos, 1, ch, end)) {
                    val closePos = findClosingSingle(ctx, pos + 1, end, ch)
                    if (closePos != -1) {
                        flushText()
                        val children = parseInlinesRange(ctx, pos + 1, closePos, depth + 1)
                        result.add(MarkdownInline.Italic(children))
                        pos = closePos + 1
                        continue
                    }
                }
                textBuffer.append(ch)
                pos++
                continue
            }

            textBuffer.append(ch)
            pos++
        }

        flushText()
        return result
    }

    private fun canOpenDelimiter(
        s: String,
        runStart: Int,
        delimLen: Int,
        delimChar: Char,
        end: Int
    ): Boolean {
        val after = runStart + delimLen
        if (after >= end) return false
        if (s[after].isWhitespace()) return false
        if (delimChar == '_') {
            if (runStart > 0 && s[runStart - 1].isLetterOrDigit()) return false
        }
        return true
    }

    private fun canCloseDelimiter(
        s: String,
        runStart: Int,
        runLen: Int,
        delimChar: Char
    ): Boolean {
        if (runStart <= 0) return false
        if (s[runStart - 1].isWhitespace()) return false
        if (delimChar == '_') {
            val after = runStart + runLen
            if (after < s.length && s[after].isLetterOrDigit()) return false
        }
        return true
    }

    private fun findClosingDouble(
        ctx: InlineScanContext,
        start: Int,
        end: Int,
        delimChar: Char
    ): Int {
        val failedBounds = ctx.failedBoundsFor(delimChar, isDouble = true)
        if (start >= end || failedBounds.isKnownToFail(start, end)) return -1

        val s = ctx.text
        var i = start
        var unmatchedSingle = false
        while (i < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end && isEscapablePunctuation(s[i + 1])) {
                i += 2
                continue
            }
            if (ch == '`') {
                val runStart = i
                while (i < end && s[i] == '`') i++
                val closeTick = ctx.nextBacktickRun[runStart]
                if (closeTick != null && closeTick + (i - runStart) <= end) {
                    i = closeTick + (i - runStart)
                }
                continue
            }
            if (ch == delimChar) {
                val runStart = i
                while (i < end && s[i] == delimChar) i++
                val runLen = i - runStart
                if (runLen == 1) {
                    val canOpen = canOpenDelimiter(s, runStart, 1, delimChar, end)
                    val canClose = canCloseDelimiter(s, runStart, 1, delimChar)
                    if (!unmatchedSingle && canOpen) {
                        unmatchedSingle = true
                    } else if (unmatchedSingle && canClose) {
                        unmatchedSingle = false
                    }
                } else if (runLen == 2) {
                    if (runStart > start && canCloseDelimiter(s, runStart, 2, delimChar)) {
                        return runStart
                    }
                } else if (runLen == 3) {
                    if (runStart > start && canCloseDelimiter(s, runStart, 3, delimChar)) {
                        return if (unmatchedSingle) runStart + 1 else runStart
                    }
                }
                continue
            }
            i++
        }

        failedBounds.recordFailure(start, end)
        return -1
    }

    private fun findClosingSingle(
        ctx: InlineScanContext,
        start: Int,
        end: Int,
        delimChar: Char
    ): Int {
        val failedBounds = ctx.failedBoundsFor(delimChar, isDouble = false)
        if (start >= end || failedBounds.isKnownToFail(start, end)) return -1

        val s = ctx.text
        var i = start
        var unmatchedDouble = false
        while (i < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end && isEscapablePunctuation(s[i + 1])) {
                i += 2
                continue
            }
            if (ch == '`') {
                val runStart = i
                while (i < end && s[i] == '`') i++
                val closeTick = ctx.nextBacktickRun[runStart]
                if (closeTick != null && closeTick + (i - runStart) <= end) {
                    i = closeTick + (i - runStart)
                }
                continue
            }
            if (ch == delimChar) {
                val runStart = i
                while (i < end && s[i] == delimChar) i++
                val runLen = i - runStart
                if (runLen == 1) {
                    if (runStart > start && canCloseDelimiter(s, runStart, 1, delimChar)) {
                        return runStart
                    }
                } else if (runLen == 2) {
                    val canOpen = canOpenDelimiter(s, runStart, 2, delimChar, end)
                    val canClose = canCloseDelimiter(s, runStart, 2, delimChar)
                    if (!unmatchedDouble && canOpen) {
                        unmatchedDouble = true
                    } else if (unmatchedDouble && canClose) {
                        unmatchedDouble = false
                    }
                } else if (runLen == 3) {
                    if (runStart > start && canCloseDelimiter(s, runStart, 3, delimChar)) {
                        return if (unmatchedDouble) runStart + 2 else runStart
                    }
                }
                continue
            }
            i++
        }

        failedBounds.recordFailure(start, end)
        return -1
    }

    private fun findClosingDoubleTilde(
        ctx: InlineScanContext,
        start: Int,
        end: Int
    ): Int {
        val failedBounds = ctx.failedDoubleTilde
        if (start >= end || failedBounds.isKnownToFail(start, end)) return -1

        val s = ctx.text
        var i = start
        while (i < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end && isEscapablePunctuation(s[i + 1])) {
                i += 2
                continue
            }
            if (ch == '`') {
                val runStart = i
                while (i < end && s[i] == '`') i++
                val closeTick = ctx.nextBacktickRun[runStart]
                if (closeTick != null && closeTick + (i - runStart) <= end) {
                    i = closeTick + (i - runStart)
                }
                continue
            }
            if (ch == '~') {
                val runStart = i
                while (i < end && s[i] == '~') i++
                val runLen = i - runStart
                if (runLen == 2 && runStart > start && !s[runStart - 1].isWhitespace()) {
                    return runStart
                }
                continue
            }
            i++
        }

        failedBounds.recordFailure(start, end)
        return -1
    }

    private data class ParsedLink(
        val label: String,
        val destination: String,
        val nextIndex: Int
    )

    private fun tryParseLink(s: String, start: Int, end: Int): ParsedLink? {
        val labelBuilder = StringBuilder()
        var i = start + 1
        var closeBracket = -1
        while (i < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end && isEscapablePunctuation(s[i + 1])) {
                labelBuilder.append(s[i + 1])
                i += 2
                continue
            }
            if (ch == '[' || ch == '\n') return null
            if (ch == ']') {
                closeBracket = i
                break
            }
            labelBuilder.append(ch)
            i++
        }
        if (closeBracket == -1) return null
        if (closeBracket + 1 >= end || s[closeBracket + 1] != '(') return null

        var j = closeBracket + 2
        var parenDepth = 1
        val destBuilder = StringBuilder()
        while (j < end) {
            val ch = s[j]
            if (ch == '\n') return null
            if (ch == '\\' && j + 1 < end && isEscapablePunctuation(s[j + 1])) {
                destBuilder.append(s[j + 1])
                j += 2
                continue
            }
            if (ch == '(') {
                parenDepth++
                if (parenDepth > MAX_LINK_PAREN_DEPTH) return null
                destBuilder.append(ch)
                j++
                continue
            }
            if (ch == ')') {
                parenDepth--
                if (parenDepth == 0) {
                    return ParsedLink(
                        label = labelBuilder.toString(),
                        destination = destBuilder.toString().trim(),
                        nextIndex = j + 1
                    )
                }
                destBuilder.append(ch)
                j++
                continue
            }
            destBuilder.append(ch)
            j++
        }
        return null
    }

    private fun normalizeInlineCode(raw: String): String {
        val singleLine = if ('\n' in raw) raw.replace('\n', ' ') else raw
        if (singleLine.length >= 2 &&
            singleLine.first() == ' ' &&
            singleLine.last() == ' ' &&
            singleLine.any { it != ' ' }
        ) {
            return singleLine.substring(1, singleLine.length - 1)
        }
        return singleLine
    }

    private fun isEscapablePunctuation(ch: Char): Boolean {
        return ch in ASCII_ESCAPABLE_PUNCTUATION
    }

    private const val ASCII_ESCAPABLE_PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
}
