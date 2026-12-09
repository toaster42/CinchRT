package com.cinchrt.app.ui.editor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import com.cinchrt.shared.editor.CodeLanguage
import com.cinchrt.shared.editor.CodeSyntaxHighlighter
import com.cinchrt.shared.editor.SyntaxTokenType

/**
 * Pure-Compose [VisualTransformation] that applies syntax-highlighting [SpanStyle]s from
 * [CodeSyntaxHighlighter.tokenize] without altering text characters or offsets.
 */
class SyntaxHighlightTransformation(
    private val language: CodeLanguage,
    private val isDarkTheme: Boolean,
    private val enabled: Boolean = true,
) : VisualTransformation {

    override fun filter(text: AnnotatedString): TransformedText {
        val rawText = text.text
        if (!enabled || language == CodeLanguage.PLAIN_TEXT || rawText.isEmpty()) {
            return TransformedText(AnnotatedString(rawText), OffsetMapping.Identity)
        }

        val spans = CodeSyntaxHighlighter.tokenize(rawText, language)
        if (spans.isEmpty()) {
            return TransformedText(AnnotatedString(rawText), OffsetMapping.Identity)
        }

        val highlighted = buildAnnotatedString {
            append(rawText)
            for (span in spans) {
                if (span.start in 0 until span.end && span.end <= rawText.length) {
                    addStyle(
                        style = styleForToken(span.type, isDarkTheme),
                        start = span.start,
                        end = span.end,
                    )
                }
            }
        }

        check(highlighted.text.length == rawText.length) {
            "SyntaxHighlightTransformation changed text length: ${highlighted.text.length} != ${rawText.length}"
        }
        return TransformedText(highlighted, OffsetMapping.Identity)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyntaxHighlightTransformation) return false
        return language == other.language &&
            isDarkTheme == other.isDarkTheme &&
            enabled == other.enabled
    }

    override fun hashCode(): Int {
        var result = language.hashCode()
        result = 31 * result + isDarkTheme.hashCode()
        result = 31 * result + enabled.hashCode()
        return result
    }

    companion object {
        internal fun styleForToken(type: SyntaxTokenType, isDarkTheme: Boolean): SpanStyle {
            val color = if (isDarkTheme) {
                when (type) {
                    SyntaxTokenType.KEYWORD -> Color(0xFFC084FC)
                    SyntaxTokenType.TYPE_OR_ANNOTATION -> Color(0xFF38BDF8)
                    SyntaxTokenType.STRING -> Color(0xFF4ADE80)
                    SyntaxTokenType.NUMBER -> Color(0xFFFBBF24)
                    SyntaxTokenType.COMMENT -> Color(0xFF94A3B8)
                    SyntaxTokenType.PUNCTUATION -> Color(0xFF2DD4BF)
                    SyntaxTokenType.PROPERTY_KEY -> Color(0xFFFB7185)
                }
            } else {
                when (type) {
                    SyntaxTokenType.KEYWORD -> Color(0xFF7E22CE)
                    SyntaxTokenType.TYPE_OR_ANNOTATION -> Color(0xFF0369A1)
                    SyntaxTokenType.STRING -> Color(0xFF15803D)
                    SyntaxTokenType.NUMBER -> Color(0xFFB45309)
                    SyntaxTokenType.COMMENT -> Color(0xFF64748B)
                    SyntaxTokenType.PUNCTUATION -> Color(0xFF0F766E)
                    SyntaxTokenType.PROPERTY_KEY -> Color(0xFFBE123C)
                }
            }

            return when (type) {
                SyntaxTokenType.KEYWORD -> SpanStyle(color = color, fontWeight = FontWeight.SemiBold)
                SyntaxTokenType.COMMENT -> SpanStyle(color = color, fontStyle = FontStyle.Italic)
                else -> SpanStyle(color = color)
            }
        }
    }
}
