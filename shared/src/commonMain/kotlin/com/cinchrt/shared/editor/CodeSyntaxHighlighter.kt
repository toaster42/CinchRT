package com.cinchrt.shared.editor

/**
 * Semantic token categories emitted by [CodeSyntaxHighlighter].
 */
enum class SyntaxTokenType {
    KEYWORD,
    TYPE_OR_ANNOTATION,
    STRING,
    NUMBER,
    COMMENT,
    PUNCTUATION,
    PROPERTY_KEY
}

/**
 * Half-open character range `[start, end)` in the source string with its [SyntaxTokenType].
 */
data class SyntaxSpan(
    val start: Int,
    val end: Int,
    val type: SyntaxTokenType
)

/**
 * Zero-dependency, single-pass `O(n)` syntax highlighter with a `128 KB` size guard.
 */
object CodeSyntaxHighlighter {
    const val MAX_HIGHLIGHT_BYTES: Int = 128 * 1024

    private const val MAX_CHAR_LITERAL_LOOKAHEAD = 12

    fun isHighlightingEnabledForSize(byteLength: Int): Boolean =
        byteLength <= MAX_HIGHLIGHT_BYTES

    /**
     * Tokenizes [text] for [language] in a single linear pass (`O(n)`).
     *
     * Returns `emptyList()` for empty text, [CodeLanguage.PLAIN_TEXT], or inputs whose UTF-8
     * encoding exceeds [MAX_HIGHLIGHT_BYTES].
     */
    fun tokenize(text: String, language: CodeLanguage): List<SyntaxSpan> {
        if (text.isEmpty() || language == CodeLanguage.PLAIN_TEXT || exceedsMaxHighlightBytes(text)) {
            return emptyList()
        }

        val spans = ArrayList<SyntaxSpan>(minOf(text.length / 4 + 8, 4096))
        var lastEnd = 0
        val n = text.length

        fun emit(start: Int, end: Int, type: SyntaxTokenType) {
            if (start >= lastEnd && start < end && end <= n) {
                spans.add(SyntaxSpan(start, end, type))
                lastEnd = end
            }
        }

        when (language) {
            CodeLanguage.XML -> tokenizeXml(text, ::emit)
            CodeLanguage.MARKDOWN -> tokenizeMarkdown(text, ::emit)
            else -> tokenizeCode(text, language, ::emit)
        }

        return spans
    }

    private fun exceedsMaxHighlightBytes(text: String): Boolean {
        val len = text.length
        if (len > MAX_HIGHLIGHT_BYTES) return true
        if (len * 3 <= MAX_HIGHLIGHT_BYTES) return false

        var bytes = 0
        var i = 0
        while (i < len) {
            val c = text[i]
            val code = c.code
            bytes += when {
                code < 0x80 -> 1
                code < 0x800 -> 2
                c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate() -> {
                    i++
                    4
                }
                else -> 3
            }
            if (bytes > MAX_HIGHLIGHT_BYTES) return true
            i++
        }
        return false
    }

    private inline fun tokenizeXml(
        text: String,
        emit: (start: Int, end: Int, type: SyntaxTokenType) -> Unit
    ) {
        val n = text.length
        var i = 0
        var inTag = false

        while (i < n) {
            if (!inTag) {
                if (text.startsWith("<!--", i)) {
                    val end = scanUntilSequence(text, i + 4, "-->")
                    emit(i, end, SyntaxTokenType.COMMENT)
                    i = end
                } else if (text.startsWith("<![CDATA[", i)) {
                    val end = scanUntilSequence(text, i + 9, "]]>")
                    emit(i, end, SyntaxTokenType.STRING)
                    i = end
                } else if (text[i] == '<') {
                    val prefixLen = when {
                        text.startsWith("</", i) && i + 2 < n && isXmlNameStart(text[i + 2]) -> 2
                        text.startsWith("<?", i) -> 2
                        text.startsWith("<!", i) -> 2
                        i + 1 < n && isXmlNameStart(text[i + 1]) -> 1
                        else -> 0
                    }
                    if (prefixLen > 0) {
                        emit(i, i + prefixLen, SyntaxTokenType.PUNCTUATION)
                        i += prefixLen
                        if (i < n && isXmlNameStart(text[i])) {
                            val nameEnd = scanXmlNameEnd(text, i)
                            emit(i, nameEnd, SyntaxTokenType.KEYWORD)
                            i = nameEnd
                        }
                        inTag = true
                    } else {
                        emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                        i++
                    }
                } else {
                    i++
                }
            } else {
                val c = text[i]
                when {
                    c == ' ' || c == '\t' || c == '\n' || c == '\r' -> i++
                    text.startsWith("/>", i) || text.startsWith("?>", i) -> {
                        emit(i, i + 2, SyntaxTokenType.PUNCTUATION)
                        i += 2
                        inTag = false
                    }
                    c == '>' -> {
                        emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                        i++
                        inTag = false
                    }
                    c == '<' -> {
                        inTag = false
                    }
                    c == '=' -> {
                        emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                        i++
                    }
                    c == '"' || c == '\'' -> {
                        val end = scanQuotedStringEnd(text, i, c)
                        emit(i, end, SyntaxTokenType.STRING)
                        i = end
                    }
                    isXmlNameStart(c) -> {
                        val nameEnd = scanXmlNameEnd(text, i)
                        val lookahead = skipHorizontalSpaces(text, nameEnd)
                        if (lookahead < n && text[lookahead] == '=') {
                            emit(i, nameEnd, SyntaxTokenType.PROPERTY_KEY)
                        }
                        i = lookahead
                    }
                    c in '0'..'9' -> {
                        val end = scanNumberEnd(text, i)
                        emit(i, end, SyntaxTokenType.NUMBER)
                        i = end
                    }
                    isPunctuationChar(c) -> {
                        emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                        i++
                    }
                    else -> i++
                }
            }
        }
    }

    private inline fun tokenizeMarkdown(
        text: String,
        emit: (start: Int, end: Int, type: SyntaxTokenType) -> Unit
    ) {
        val n = text.length
        var i = 0
        var atLineStart = true
        var leadingSpaces = 0

        while (i < n) {
            val c = text[i]
            when {
                c == '\n' || c == '\r' -> {
                    atLineStart = true
                    leadingSpaces = 0
                    i++
                }
                text.startsWith("<!--", i) -> {
                    val end = scanUntilSequence(text, i + 4, "-->")
                    emit(i, end, SyntaxTokenType.COMMENT)
                    atLineStart = false
                    i = end
                }
                atLineStart && c == ' ' -> {
                    leadingSpaces++
                    i++
                }
                atLineStart && c == '\t' -> {
                    leadingSpaces += 4
                    i++
                }
                atLineStart && leadingSpaces <= 3 && c == '#' -> {
                    var hashes = i
                    while (hashes < n && text[hashes] == '#' && hashes - i < 7) {
                        hashes++
                    }
                    val hashCount = hashes - i
                    val isAtxHeading = hashCount in 1..6 && (
                        hashes >= n ||
                            text[hashes] == ' ' ||
                            text[hashes] == '\t' ||
                            text[hashes] == '\n' ||
                            text[hashes] == '\r'
                        )
                    if (isAtxHeading) {
                        val lineEnd = scanToLineEnd(text, hashes)
                        emit(i, lineEnd, SyntaxTokenType.KEYWORD)
                        i = lineEnd
                    } else {
                        i = hashes
                    }
                    atLineStart = false
                }
                c == '`' -> {
                    atLineStart = false
                    if (text.startsWith("```", i)) {
                        var ticks = i + 3
                        while (ticks < n && text[ticks] == '`') ticks++
                        val fenceLen = ticks - i
                        val end = scanClosingBackticks(text, ticks, fenceLen, stopAtNewline = false)
                        emit(i, end, SyntaxTokenType.STRING)
                        i = end
                    } else {
                        val end = scanClosingBackticks(text, i + 1, 1, stopAtNewline = true)
                        emit(i, end, SyntaxTokenType.STRING)
                        i = end
                    }
                }
                c in "[]()*_~|>!" -> {
                    atLineStart = false
                    emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                    i++
                }
                else -> {
                    atLineStart = false
                    i++
                }
            }
        }
    }

    private inline fun tokenizeCode(
        text: String,
        language: CodeLanguage,
        emit: (start: Int, end: Int, type: SyntaxTokenType) -> Unit
    ) {
        val n = text.length
        var i = 0
        var atYamlKeyBoundary = language == CodeLanguage.YAML
        val keywords = keywordsFor(language)
        val allowSlashComments = supportsSlashComments(language)
        val allowHashComments = language == CodeLanguage.PYTHON ||
            language == CodeLanguage.SHELL ||
            language == CodeLanguage.YAML
        val allowTripleDoubleQuotes = language == CodeLanguage.KOTLIN ||
            language == CodeLanguage.PYTHON ||
            language == CodeLanguage.GRADLE
        val allowTripleSingleQuotes = language == CodeLanguage.PYTHON
        val allowSingleQuoteStrings = language == CodeLanguage.PYTHON ||
            language == CodeLanguage.JAVASCRIPT ||
            language == CodeLanguage.TYPESCRIPT ||
            language == CodeLanguage.SHELL ||
            language == CodeLanguage.YAML
        val allowCharLiterals = language == CodeLanguage.KOTLIN ||
            language == CodeLanguage.JAVA ||
            language == CodeLanguage.C_CPP ||
            language == CodeLanguage.GO ||
            language == CodeLanguage.RUST
        val allowBacktickStrings = language == CodeLanguage.JAVASCRIPT ||
            language == CodeLanguage.TYPESCRIPT ||
            language == CodeLanguage.GO
        val allowAnnotations = language == CodeLanguage.KOTLIN ||
            language == CodeLanguage.JAVA ||
            language == CodeLanguage.PYTHON ||
            language == CodeLanguage.TYPESCRIPT
        val allowNestedBlockComments = language == CodeLanguage.KOTLIN || language == CodeLanguage.RUST
        val allowDollarIdentifier = language == CodeLanguage.KOTLIN ||
            language == CodeLanguage.JAVA ||
            language == CodeLanguage.JAVASCRIPT ||
            language == CodeLanguage.TYPESCRIPT

        while (i < n) {
            val c = text[i]
            when {
                c == '\n' || c == '\r' -> {
                    if (language == CodeLanguage.YAML) {
                        atYamlKeyBoundary = true
                    }
                    i++
                }
                c == ' ' || c == '\t' -> {
                    i++
                }
                allowSlashComments && text.startsWith("//", i) -> {
                    val end = scanToLineEnd(text, i + 2)
                    emit(i, end, SyntaxTokenType.COMMENT)
                    i = end
                }
                allowSlashComments && text.startsWith("/*", i) -> {
                    val end = scanBlockCommentEnd(text, i + 2, allowNestedBlockComments)
                    emit(i, end, SyntaxTokenType.COMMENT)
                    i = end
                }
                allowHashComments && c == '#' && isHashCommentStart(text, i, language) -> {
                    val end = scanToLineEnd(text, i + 1)
                    emit(i, end, SyntaxTokenType.COMMENT)
                    i = end
                }
                allowTripleDoubleQuotes && text.startsWith("\"\"\"", i) -> {
                    val end = scanTripleQuotedEnd(
                        text = text,
                        startAfterOpening = i + 3,
                        quoteChar = '"',
                        allowEscapes = language == CodeLanguage.PYTHON
                    )
                    emit(i, end, SyntaxTokenType.STRING)
                    atYamlKeyBoundary = false
                    i = end
                }
                allowTripleSingleQuotes && text.startsWith("'''", i) -> {
                    val end = scanTripleQuotedEnd(
                        text = text,
                        startAfterOpening = i + 3,
                        quoteChar = '\'',
                        allowEscapes = true
                    )
                    emit(i, end, SyntaxTokenType.STRING)
                    i = end
                }
                c == '"' -> {
                    val end = scanQuotedStringEnd(text, i, '"')
                    if (language == CodeLanguage.JSON) {
                        val lookahead = skipHorizontalSpaces(text, end)
                        val isKey = lookahead < n && text[lookahead] == ':'
                        emit(i, end, if (isKey) SyntaxTokenType.PROPERTY_KEY else SyntaxTokenType.STRING)
                        i = lookahead
                    } else if (language == CodeLanguage.YAML && atYamlKeyBoundary) {
                        val lookahead = skipHorizontalSpaces(text, end)
                        val isKey = isYamlColonAt(text, lookahead)
                        emit(i, end, if (isKey) SyntaxTokenType.PROPERTY_KEY else SyntaxTokenType.STRING)
                        atYamlKeyBoundary = false
                        i = lookahead
                    } else {
                        emit(i, end, SyntaxTokenType.STRING)
                        atYamlKeyBoundary = false
                        i = end
                    }
                }
                c == '\'' && allowSingleQuoteStrings -> {
                    val end = scanQuotedStringEnd(text, i, '\'')
                    if (language == CodeLanguage.YAML && atYamlKeyBoundary) {
                        val lookahead = skipHorizontalSpaces(text, end)
                        val isKey = isYamlColonAt(text, lookahead)
                        emit(i, end, if (isKey) SyntaxTokenType.PROPERTY_KEY else SyntaxTokenType.STRING)
                        atYamlKeyBoundary = false
                        i = lookahead
                    } else {
                        emit(i, end, SyntaxTokenType.STRING)
                        atYamlKeyBoundary = false
                        i = end
                    }
                }
                c == '\'' && allowCharLiterals -> {
                    val charEnd = findShortCharLiteralEnd(text, i)
                    if (charEnd > i) {
                        emit(i, charEnd, SyntaxTokenType.STRING)
                        i = charEnd
                    } else if (language == CodeLanguage.RUST && i + 1 < n && isIdentifierStart(text[i + 1], allowDollar = false)) {
                        val lifetimeEnd = scanIdentifierEnd(text, i + 1, allowDollar = false)
                        emit(i, lifetimeEnd, SyntaxTokenType.TYPE_OR_ANNOTATION)
                        i = lifetimeEnd
                    } else {
                        emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                        i++
                    }
                }
                c == '`' && allowBacktickStrings -> {
                    val end = if (language == CodeLanguage.GO) {
                        scanRawQuotedEnd(text, i + 1, '`')
                    } else {
                        scanQuotedStringEnd(text, i, '`')
                    }
                    emit(i, end, SyntaxTokenType.STRING)
                    i = end
                }
                c == '@' && allowAnnotations -> {
                    if (i + 1 < n && isIdentifierStart(text[i + 1], allowDollar = false)) {
                        val idEnd = scanIdentifierEnd(text, i + 1, allowDollar = false)
                        emit(i, idEnd, SyntaxTokenType.TYPE_OR_ANNOTATION)
                        i = idEnd
                    } else {
                        emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                        i++
                    }
                }
                language == CodeLanguage.YAML && atYamlKeyBoundary && c == '-' && isYamlListMarker(text, i) -> {
                    emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                    i++
                }
                language == CodeLanguage.YAML && atYamlKeyBoundary && isYamlKeyStart(c) -> {
                    val tokenEnd = scanYamlKeyCandidateEnd(text, i)
                    val lookahead = skipHorizontalSpaces(text, tokenEnd)
                    if (isYamlColonAt(text, lookahead)) {
                        emit(i, tokenEnd, SyntaxTokenType.PROPERTY_KEY)
                        atYamlKeyBoundary = false
                        i = lookahead
                    } else {
                        atYamlKeyBoundary = false
                        if (c in '0'..'9' && scanNumberEnd(text, i) == tokenEnd) {
                            emit(i, tokenEnd, SyntaxTokenType.NUMBER)
                            i = lookahead
                        } else {
                            val word = text.substring(i, tokenEnd)
                            if (word in keywords) {
                                emit(i, tokenEnd, SyntaxTokenType.KEYWORD)
                            }
                            i = lookahead
                        }
                    }
                }
                c in '0'..'9' && (i == 0 || !isIdentifierPart(text[i - 1], allowDollar = allowDollarIdentifier)) -> {
                    val end = scanNumberEnd(text, i)
                    emit(i, end, SyntaxTokenType.NUMBER)
                    atYamlKeyBoundary = false
                    i = end
                }
                isIdentifierStart(c, allowDollar = allowDollarIdentifier) -> {
                    val end = scanIdentifierEnd(text, i, allowDollar = allowDollarIdentifier)
                    val word = text.substring(i, end)
                    when {
                        word in keywords -> emit(i, end, SyntaxTokenType.KEYWORD)
                        language != CodeLanguage.JSON && language != CodeLanguage.YAML && isPascalCase(word) ->
                            emit(i, end, SyntaxTokenType.TYPE_OR_ANNOTATION)
                    }
                    atYamlKeyBoundary = false
                    i = end
                }
                isPunctuationChar(c) || (c == '$' && language == CodeLanguage.SHELL) -> {
                    emit(i, i + 1, SyntaxTokenType.PUNCTUATION)
                    if (language == CodeLanguage.YAML) {
                        atYamlKeyBoundary = (c == '{' || c == ',')
                    }
                    i++
                }
                else -> {
                    if (language == CodeLanguage.YAML && !c.isWhitespace()) {
                        atYamlKeyBoundary = false
                    }
                    i++
                }
            }
        }
    }

    private fun supportsSlashComments(language: CodeLanguage): Boolean =
        language == CodeLanguage.KOTLIN ||
            language == CodeLanguage.JAVA ||
            language == CodeLanguage.JAVASCRIPT ||
            language == CodeLanguage.TYPESCRIPT ||
            language == CodeLanguage.C_CPP ||
            language == CodeLanguage.RUST ||
            language == CodeLanguage.GO ||
            language == CodeLanguage.GRADLE

    private fun isHashCommentStart(text: String, index: Int, language: CodeLanguage): Boolean =
        when (language) {
            CodeLanguage.PYTHON -> true
            CodeLanguage.YAML -> index == 0 || text[index - 1] in " \t\n\r"
            CodeLanguage.SHELL -> index == 0 || text[index - 1].isWhitespace() || text[index - 1] in ";|&()"
            else -> false
        }

    private fun scanToLineEnd(text: String, start: Int): Int {
        var j = start
        val n = text.length
        while (j < n && text[j] != '\n' && text[j] != '\r') {
            j++
        }
        return j
    }

    private fun scanUntilSequence(text: String, start: Int, delimiter: String): Int {
        val n = text.length
        var j = start
        while (j < n) {
            if (text.startsWith(delimiter, j)) {
                return j + delimiter.length
            }
            j++
        }
        return n
    }

    private fun scanBlockCommentEnd(text: String, startAfterOpen: Int, allowNested: Boolean): Int {
        val n = text.length
        var j = startAfterOpen
        var depth = 1
        while (j < n) {
            if (allowNested && text.startsWith("/*", j)) {
                depth++
                j += 2
            } else if (text.startsWith("*/", j)) {
                depth--
                j += 2
                if (depth == 0) return j
            } else {
                j++
            }
        }
        return n
    }

    private fun scanTripleQuotedEnd(
        text: String,
        startAfterOpening: Int,
        quoteChar: Char,
        allowEscapes: Boolean
    ): Int {
        val n = text.length
        var j = startAfterOpening
        while (j < n) {
            val c = text[j]
            if (allowEscapes && c == '\\') {
                j = minOf(j + 2, n)
            } else if (
                c == quoteChar &&
                j + 2 < n &&
                text[j + 1] == quoteChar &&
                text[j + 2] == quoteChar
            ) {
                return j + 3
            } else {
                j++
            }
        }
        return n
    }

    private fun scanQuotedStringEnd(text: String, start: Int, quoteChar: Char): Int {
        val n = text.length
        var j = start + 1
        while (j < n) {
            val c = text[j]
            if (c == '\\') {
                j = minOf(j + 2, n)
            } else if (c == quoteChar) {
                return j + 1
            } else {
                j++
            }
        }
        return n
    }

    private fun scanRawQuotedEnd(text: String, startAfterOpen: Int, quoteChar: Char): Int {
        val n = text.length
        var j = startAfterOpen
        while (j < n) {
            if (text[j] == quoteChar) {
                return j + 1
            }
            j++
        }
        return n
    }

    private fun findShortCharLiteralEnd(text: String, start: Int): Int {
        val n = text.length
        if (start + 2 >= n) return -1
        val next = text[start + 1]
        if (next == '\n' || next == '\r' || next == '\'') return -1

        if (next != '\\') {
            return if (text[start + 2] == '\'') start + 3 else -1
        }

        // Escaped char literal: '\n', '\'', '\u0041', '\u{1F600}', etc.
        var j = start + 2
        val limit = minOf(n, start + MAX_CHAR_LITERAL_LOOKAHEAD)
        if (j < limit) {
            // Skip the escaped character itself so '\'' works.
            if (text[j] == '\n' || text[j] == '\r') return -1
            j++
        }
        while (j < limit) {
            val c = text[j]
            if (c == '\'') return j + 1
            if (c == '\n' || c == '\r') return -1
            j++
        }
        return -1
    }

    private fun scanClosingBackticks(
        text: String,
        startAfterOpen: Int,
        fenceLen: Int,
        stopAtNewline: Boolean
    ): Int {
        val n = text.length
        var j = startAfterOpen
        while (j < n) {
            val c = text[j]
            if (stopAtNewline && (c == '\n' || c == '\r')) {
                return j
            }
            if (c == '`') {
                var k = j
                while (k < n && text[k] == '`') k++
                if (k - j >= fenceLen) {
                    return j + fenceLen
                }
                j = k
            } else {
                j++
            }
        }
        return n
    }

    private fun scanNumberEnd(text: String, start: Int): Int {
        val n = text.length
        var j = start

        if (text[j] == '0' && j + 2 < n) {
            val prefix = text[j + 1]
            if ((prefix == 'x' || prefix == 'X') && isHexDigit(text[j + 2])) {
                j += 2
                while (j < n && (isHexDigit(text[j]) || text[j] == '_')) j++
                return scanNumericSuffix(text, j)
            }
            if ((prefix == 'b' || prefix == 'B') && (text[j + 2] == '0' || text[j + 2] == '1')) {
                j += 2
                while (j < n && (text[j] == '0' || text[j] == '1' || text[j] == '_')) j++
                return scanNumericSuffix(text, j)
            }
            if ((prefix == 'o' || prefix == 'O') && text[j + 2] in '0'..'7') {
                j += 2
                while (j < n && (text[j] in '0'..'7' || text[j] == '_')) j++
                return scanNumericSuffix(text, j)
            }
        }

        while (j < n && (text[j] in '0'..'9' || text[j] == '_')) j++

        if (j + 1 < n && text[j] == '.' && text[j + 1] in '0'..'9') {
            j++
            while (j < n && (text[j] in '0'..'9' || text[j] == '_')) j++
        }

        if (j < n && (text[j] == 'e' || text[j] == 'E')) {
            var expPos = j + 1
            if (expPos < n && (text[expPos] == '+' || text[expPos] == '-')) {
                expPos++
            }
            if (expPos < n && text[expPos] in '0'..'9') {
                j = expPos
                while (j < n && (text[j] in '0'..'9' || text[j] == '_')) j++
            }
        }

        return scanNumericSuffix(text, j)
    }

    private fun scanNumericSuffix(text: String, start: Int): Int {
        val n = text.length
        var j = start
        if (j < n && text[j] in "fFdDlLuUiI") {
            while (j < n && text[j].isLetterOrDigit()) {
                j++
            }
        }
        return j
    }

    private fun skipHorizontalSpaces(text: String, start: Int): Int {
        val n = text.length
        var k = start
        while (k < n && (text[k] == ' ' || text[k] == '\t')) {
            k++
        }
        return k
    }

    private fun isYamlListMarker(text: String, index: Int): Boolean {
        val nextIdx = index + 1
        return nextIdx >= text.length || text[nextIdx] in " \t\r\n"
    }

    private fun isYamlColonAt(text: String, index: Int): Boolean {
        if (index >= text.length || text[index] != ':') return false
        val after = index + 1
        return after >= text.length || text[after] in " \t\r\n,}"
    }

    private fun isYamlKeyStart(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '.' || c == '/'

    private fun scanYamlKeyCandidateEnd(text: String, start: Int): Int {
        val n = text.length
        var j = start
        while (j < n) {
            val c = text[j]
            if (c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '/') {
                j++
            } else {
                break
            }
        }
        return j
    }

    private fun isXmlNameStart(c: Char): Boolean =
        c.isLetter() || c == '_' || c == ':'

    private fun scanXmlNameEnd(text: String, start: Int): Int {
        val n = text.length
        var j = start + 1
        while (j < n) {
            val c = text[j]
            if (c.isLetterOrDigit() || c == '_' || c == '-' || c == ':' || c == '.') {
                j++
            } else {
                break
            }
        }
        return j
    }

    private fun isIdentifierStart(c: Char, allowDollar: Boolean): Boolean =
        c.isLetter() || c == '_' || (allowDollar && c == '$')

    private fun isIdentifierPart(c: Char, allowDollar: Boolean): Boolean =
        c.isLetterOrDigit() || c == '_' || (allowDollar && c == '$')

    private fun scanIdentifierEnd(text: String, start: Int, allowDollar: Boolean): Int {
        val n = text.length
        var j = start + 1
        while (j < n && isIdentifierPart(text[j], allowDollar)) {
            j++
        }
        return j
    }

    private fun isPascalCase(identifier: String): Boolean {
        if (identifier.isEmpty() || !identifier[0].isUpperCase()) return false
        for (i in 1 until identifier.length) {
            if (identifier[i].isLowerCase()) return true
        }
        return false
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isPunctuationChar(c: Char): Boolean =
        c in "{}()[];,.:=+-*/%<>!&|^~?"

    private fun keywordsFor(language: CodeLanguage): Set<String> = when (language) {
        CodeLanguage.KOTLIN -> KOTLIN_KEYWORDS
        CodeLanguage.GRADLE -> GRADLE_KEYWORDS
        CodeLanguage.JAVA -> JAVA_KEYWORDS
        CodeLanguage.PYTHON -> PYTHON_KEYWORDS
        CodeLanguage.JAVASCRIPT -> JS_KEYWORDS
        CodeLanguage.TYPESCRIPT -> TS_KEYWORDS
        CodeLanguage.JSON, CodeLanguage.YAML -> JSON_YAML_KEYWORDS
        CodeLanguage.SHELL -> SHELL_KEYWORDS
        CodeLanguage.C_CPP -> C_CPP_KEYWORDS
        CodeLanguage.RUST -> RUST_KEYWORDS
        CodeLanguage.GO -> GO_KEYWORDS
        CodeLanguage.XML, CodeLanguage.MARKDOWN, CodeLanguage.PLAIN_TEXT -> emptySet()
    }

    private val KOTLIN_KEYWORDS = setOf(
        "package", "import", "class", "interface", "object", "enum", "data", "sealed", "value",
        "inner", "annotation", "fun", "val", "var", "const", "lateinit", "by", "override", "open",
        "final", "abstract", "private", "protected", "public", "internal", "companion", "suspend",
        "inline", "noinline", "crossinline", "reified", "tailrec", "operator", "infix", "external",
        "expect", "actual", "if", "else", "when", "for", "while", "do", "break", "continue",
        "return", "throw", "try", "catch", "finally", "in", "is", "as", "this", "super", "true",
        "false", "null", "where", "typealias", "init", "constructor", "get", "set", "field", "it",
        "vararg", "out", "typeof"
    )

    private val GRADLE_KEYWORDS = KOTLIN_KEYWORDS + setOf("def")

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
        "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
        "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
        "interface", "long", "native", "new", "package", "private", "protected", "public",
        "record", "return", "sealed", "permits", "short", "static", "strictfp", "super", "switch",
        "synchronized", "this", "throw", "throws", "transient", "try", "var", "void", "volatile",
        "while", "yield", "true", "false", "null"
    )

    private val PYTHON_KEYWORDS = setOf(
        "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class",
        "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global",
        "if", "import", "in", "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return",
        "try", "while", "with", "yield", "match", "case"
    )

    private val JS_KEYWORDS = setOf(
        "async", "await", "break", "case", "catch", "class", "const", "continue", "debugger",
        "default", "delete", "do", "else", "enum", "export", "extends", "false", "finally", "for",
        "from", "function", "get", "if", "import", "in", "instanceof", "let", "new", "null", "of",
        "return", "set", "static", "super", "switch", "this", "throw", "true", "try", "typeof",
        "undefined", "var", "void", "while", "with", "yield"
    )

    private val TS_KEYWORDS = JS_KEYWORDS + setOf(
        "abstract", "any", "as", "asserts", "bigint", "boolean", "declare", "implements",
        "infer", "interface", "is", "keyof", "module", "namespace", "never", "number", "object",
        "override", "private", "protected", "public", "readonly", "require", "satisfies",
        "string", "symbol", "type", "unknown"
    )

    private val JSON_YAML_KEYWORDS = setOf("true", "false", "null")

    private val SHELL_KEYWORDS = setOf(
        "if", "then", "else", "elif", "fi", "case", "esac", "for", "select", "while", "until",
        "do", "done", "in", "function", "time", "coproc", "local", "export", "readonly", "unset",
        "declare", "typeset", "return", "exit", "break", "continue", "source", "eval", "exec",
        "trap", "true", "false"
    )

    private val C_CPP_KEYWORDS = setOf(
        "alignas", "alignof", "and", "and_eq", "asm", "auto", "bitand", "bitor", "bool", "break",
        "case", "catch", "char", "char8_t", "char16_t", "char32_t", "class", "compl", "concept",
        "const", "consteval", "constexpr", "constinit", "const_cast", "continue", "co_await",
        "co_return", "co_yield", "decltype", "default", "delete", "do", "double", "dynamic_cast",
        "else", "enum", "explicit", "export", "extern", "false", "float", "for", "friend",
        "goto", "if", "inline", "int", "long", "mutable", "namespace", "new", "noexcept", "not",
        "not_eq", "nullptr", "operator", "or", "or_eq", "private", "protected", "public",
        "register", "reinterpret_cast", "requires", "return", "short", "signed", "sizeof",
        "static", "static_assert", "static_cast", "struct", "switch", "template", "this",
        "thread_local", "throw", "true", "try", "typedef", "typeid", "typename", "union",
        "unsigned", "using", "virtual", "void", "volatile", "wchar_t", "while", "xor", "xor_eq",
        "include", "define", "ifdef", "ifndef", "endif", "pragma"
    )

    private val RUST_KEYWORDS = setOf(
        "as", "async", "await", "break", "const", "continue", "crate", "dyn", "else", "enum",
        "extern", "false", "fn", "for", "if", "impl", "in", "let", "loop", "match", "mod",
        "move", "mut", "pub", "ref", "return", "self", "Self", "static", "struct", "super",
        "trait", "true", "type", "unsafe", "use", "where", "while", "abstract", "become", "box",
        "do", "final", "macro", "override", "priv", "try", "typeof", "unsized", "virtual", "yield"
    )

    private val GO_KEYWORDS = setOf(
        "break", "case", "chan", "const", "continue", "default", "defer", "else", "fallthrough",
        "for", "func", "go", "goto", "if", "import", "interface", "map", "package", "range",
        "return", "select", "struct", "switch", "type", "var", "true", "false", "nil", "iota"
    )
}
