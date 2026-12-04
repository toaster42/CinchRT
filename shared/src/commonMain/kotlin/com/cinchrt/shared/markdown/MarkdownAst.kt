package com.cinchrt.shared.markdown

/**
 * Horizontal text alignment for a [MarkdownBlock.Table] column.
 */
enum class TableAlignment {
    LEFT,
    CENTER,
    RIGHT
}

/**
 * Parsed representation of a Markdown message produced by [StreamingMarkdownParser].
 */
data class MarkdownDocument(
    val blocks: List<MarkdownBlock>
)

/**
 * Top-level structural Markdown blocks supported in CinchRT assistant messages.
 */
sealed interface MarkdownBlock {
    data class Heading(
        val level: Int,
        val inlines: List<MarkdownInline>
    ) : MarkdownBlock {
        init {
            require(level in 1..6) { "Heading level must be between 1 and 6, got $level" }
        }
    }

    data class Paragraph(
        val inlines: List<MarkdownInline>
    ) : MarkdownBlock

    data class CodeFence(
        val language: String?,
        val code: String,
        val isClosed: Boolean
    ) : MarkdownBlock

    data class BulletList(
        val items: List<List<MarkdownInline>>
    ) : MarkdownBlock

    data class OrderedList(
        val startIndex: Int,
        val items: List<List<MarkdownInline>>
    ) : MarkdownBlock

    data class BlockQuote(
        val inlines: List<MarkdownInline>
    ) : MarkdownBlock

    data object HorizontalRule : MarkdownBlock

    data class Table(
        val headers: List<List<MarkdownInline>>,
        val alignments: List<TableAlignment>,
        val rows: List<List<List<MarkdownInline>>>
    ) : MarkdownBlock
}

/**
 * Inline formatting spans contained within block elements.
 */
sealed interface MarkdownInline {
    data class Text(val value: String) : MarkdownInline
    data class Bold(val children: List<MarkdownInline>) : MarkdownInline
    data class Italic(val children: List<MarkdownInline>) : MarkdownInline
    data class Strikethrough(val children: List<MarkdownInline>) : MarkdownInline
    data class InlineCode(val code: String) : MarkdownInline
    data class Link(val label: String, val destination: String) : MarkdownInline
}
