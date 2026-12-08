package com.cinchrt.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.cinchrt.shared.markdown.MarkdownBlock
import com.cinchrt.shared.markdown.MarkdownInline
import com.cinchrt.shared.markdown.StreamingMarkdownParser
import com.cinchrt.shared.markdown.TableAlignment

/**
 * Renders streaming-safe Markdown content using native Material 3 typography and surfaces.
 */
@Composable
fun MarkdownMessageContent(
    markdown: String,
    textColor: Color,
    modifier: Modifier = Modifier,
) {
    val document = remember(markdown) { StreamingMarkdownParser.parse(markdown) }
    val inlineCodeContainerColor = textColor.copy(alpha = 0.12f)
    val linkColor = MaterialTheme.colorScheme.primary

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        document.blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Heading -> {
                    Text(
                        text = buildInlineAnnotatedString(
                            inlines = block.inlines,
                            inlineCodeContainerColor = inlineCodeContainerColor,
                            linkColor = linkColor,
                        ),
                        style = headingTextStyle(block.level),
                        color = textColor,
                    )
                }

                is MarkdownBlock.Paragraph -> {
                    Text(
                        text = buildInlineAnnotatedString(
                            inlines = block.inlines,
                            inlineCodeContainerColor = inlineCodeContainerColor,
                            linkColor = linkColor,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = textColor,
                    )
                }

                is MarkdownBlock.CodeFence -> {
                    CodeFenceBlock(block = block)
                }

                is MarkdownBlock.BulletList -> {
                    MarkdownListBlock(
                        items = block.items,
                        markerForIndex = { "• " },
                        textColor = textColor,
                        inlineCodeContainerColor = inlineCodeContainerColor,
                        linkColor = linkColor,
                    )
                }

                is MarkdownBlock.OrderedList -> {
                    MarkdownListBlock(
                        items = block.items,
                        markerForIndex = { index -> "${block.startIndex + index}. " },
                        textColor = textColor,
                        inlineCodeContainerColor = inlineCodeContainerColor,
                        linkColor = linkColor,
                    )
                }

                is MarkdownBlock.BlockQuote -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                                    shape = MaterialTheme.shapes.extraSmall,
                                ),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = buildInlineAnnotatedString(
                                inlines = block.inlines,
                                inlineCodeContainerColor = inlineCodeContainerColor,
                                linkColor = linkColor,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = textColor.copy(alpha = 0.88f),
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 2.dp),
                        )
                    }
                }

                MarkdownBlock.HorizontalRule -> {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                is MarkdownBlock.Table -> {
                    MarkdownTableBlock(
                        block = block,
                        textColor = MaterialTheme.colorScheme.onSurface,
                        inlineCodeContainerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                        linkColor = linkColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeFenceBlock(block: MarkdownBlock.CodeFence) {
    val languageLabel = block.language?.trim()?.takeIf { it.isNotEmpty() }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("markdown_code_fence"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (languageLabel != null) {
                Text(
                    text = languageLabel,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("markdown_code_fence_language"),
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                Text(
                    text = block.code,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun MarkdownListBlock(
    items: List<List<MarkdownInline>>,
    markerForIndex: (Int) -> String,
    textColor: Color,
    inlineCodeContainerColor: Color,
    linkColor: Color,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEachIndexed { index, itemInlines ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = markerForIndex(index),
                    style = MaterialTheme.typography.bodyMedium,
                    color = textColor,
                )
                Text(
                    text = buildInlineAnnotatedString(
                        inlines = itemInlines,
                        inlineCodeContainerColor = inlineCodeContainerColor,
                        linkColor = linkColor,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = textColor,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun MarkdownTableBlock(
    block: MarkdownBlock.Table,
    textColor: Color,
    inlineCodeContainerColor: Color,
    linkColor: Color,
) {
    val colCount = block.headers.size
    if (colCount == 0) return

    val rowCount = 1 + block.rows.size
    val density = LocalDensity.current
    val minColWidthPx = with(density) { 56.dp.roundToPx() }
    val maxColWidthPx = with(density) { 240.dp.roundToPx() }
    val headerBackgroundColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    val dividerColor = MaterialTheme.colorScheme.outlineVariant
    val headerTextStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold)
    val bodyTextStyle = MaterialTheme.typography.bodySmall

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("markdown_table"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            content = {
                Box(modifier = Modifier.background(headerBackgroundColor))
                for (col in 0 until colCount) {
                    val alignment = block.alignments.getOrElse(col) { TableAlignment.LEFT }
                    TableCell(
                        inlines = block.headers[col],
                        textStyle = headerTextStyle,
                        textColor = textColor,
                        inlineCodeContainerColor = inlineCodeContainerColor,
                        linkColor = linkColor,
                        alignment = alignment,
                    )
                }
                for (row in block.rows) {
                    for (col in 0 until colCount) {
                        val alignment = block.alignments.getOrElse(col) { TableAlignment.LEFT }
                        TableCell(
                            inlines = row.getOrNull(col).orEmpty(),
                            textStyle = bodyTextStyle,
                            textColor = textColor,
                            inlineCodeContainerColor = inlineCodeContainerColor,
                            linkColor = linkColor,
                            alignment = alignment,
                        )
                    }
                }
                repeat(block.rows.size) {
                    HorizontalDivider(color = dividerColor)
                }
            },
        ) { measurables, constraints ->
            val headerBgMeasurable = measurables[0]
            val cellStartIndex = 1
            val cellCount = rowCount * colCount
            val dividerStartIndex = cellStartIndex + cellCount

            val colWidths = IntArray(colCount) { col ->
                var maxWidth = minColWidthPx
                for (row in 0 until rowCount) {
                    val measurable = measurables[cellStartIndex + row * colCount + col]
                    val intrinsicWidth = measurable.maxIntrinsicWidth(Constraints.Infinity)
                    if (intrinsicWidth > maxWidth) {
                        maxWidth = intrinsicWidth
                    }
                }
                maxWidth.coerceIn(minColWidthPx, maxColWidthPx)
            }

            val naturalWidth = colWidths.sum()
            val minTableWidthPx = constraints.minWidth
            if (minTableWidthPx > naturalWidth) {
                val extra = minTableWidthPx - naturalWidth
                val perCol = extra / colCount
                var remainder = extra % colCount
                for (col in 0 until colCount) {
                    colWidths[col] += perCol + if (remainder > 0) {
                        remainder--
                        1
                    } else {
                        0
                    }
                }
            }

            val totalWidth = colWidths.sum()
            val cellPlaceables = ArrayList<Placeable>(cellCount)
            val rowHeights = IntArray(rowCount)

            for (row in 0 until rowCount) {
                var maxRowHeight = 0
                for (col in 0 until colCount) {
                    val measurable = measurables[cellStartIndex + row * colCount + col]
                    val placeable = measurable.measure(
                        Constraints(
                            minWidth = colWidths[col],
                            maxWidth = colWidths[col],
                        ),
                    )
                    cellPlaceables.add(placeable)
                    if (placeable.height > maxRowHeight) {
                        maxRowHeight = placeable.height
                    }
                }
                rowHeights[row] = maxRowHeight
            }

            val headerBgPlaceable = headerBgMeasurable.measure(
                Constraints.fixed(width = totalWidth, height = rowHeights[0]),
            )

            val dividerPlaceables = ArrayList<Placeable>(block.rows.size)
            for (d in 0 until block.rows.size) {
                val dividerMeasurable = measurables[dividerStartIndex + d]
                dividerPlaceables.add(
                    dividerMeasurable.measure(
                        Constraints(minWidth = totalWidth, maxWidth = totalWidth),
                    ),
                )
            }

            var totalHeight = 0
            for (row in 0 until rowCount) {
                totalHeight += rowHeights[row]
                if (row < dividerPlaceables.size) {
                    totalHeight += dividerPlaceables[row].height
                }
            }

            val layoutHeight = totalHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(totalWidth, layoutHeight) {
                headerBgPlaceable.placeRelative(0, 0)
                var y = 0
                for (row in 0 until rowCount) {
                    var x = 0
                    val rowHeight = rowHeights[row]
                    for (col in 0 until colCount) {
                        val placeable = cellPlaceables[row * colCount + col]
                        val cellY = y + (rowHeight - placeable.height) / 2
                        placeable.placeRelative(x, cellY)
                        x += colWidths[col]
                    }
                    y += rowHeight
                    if (row < dividerPlaceables.size) {
                        val divider = dividerPlaceables[row]
                        divider.placeRelative(0, y)
                        y += divider.height
                    }
                }
            }
        }
    }
}

@Composable
private fun TableCell(
    inlines: List<MarkdownInline>,
    textStyle: TextStyle,
    textColor: Color,
    inlineCodeContainerColor: Color,
    linkColor: Color,
    alignment: TableAlignment,
) {
    Box(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = buildInlineAnnotatedString(
                inlines = inlines,
                inlineCodeContainerColor = inlineCodeContainerColor,
                linkColor = linkColor,
            ),
            style = textStyle,
            color = textColor,
            modifier = Modifier.fillMaxWidth(),
            textAlign = alignment.toTextAlign(),
        )
    }
}

private fun TableAlignment.toTextAlign(): TextAlign = when (this) {
    TableAlignment.LEFT -> TextAlign.Start
    TableAlignment.CENTER -> TextAlign.Center
    TableAlignment.RIGHT -> TextAlign.End
}

@Composable
private fun headingTextStyle(level: Int): TextStyle = when (level) {
    1 -> MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
    2 -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
    3 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
    4 -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
    5 -> MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
    else -> MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
}

internal fun buildInlineAnnotatedString(
    inlines: List<MarkdownInline>,
    inlineCodeContainerColor: Color,
    linkColor: Color,
): AnnotatedString = buildAnnotatedString {
    appendInlineList(
        inlines = inlines,
        inlineCodeContainerColor = inlineCodeContainerColor,
        linkColor = linkColor,
    )
}

private fun AnnotatedString.Builder.appendInlineList(
    inlines: List<MarkdownInline>,
    inlineCodeContainerColor: Color,
    linkColor: Color,
) {
    inlines.forEach { inline ->
        when (inline) {
            is MarkdownInline.Text -> append(inline.value)
            is MarkdownInline.Bold -> {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendInlineList(inline.children, inlineCodeContainerColor, linkColor)
                }
            }

            is MarkdownInline.Italic -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    appendInlineList(inline.children, inlineCodeContainerColor, linkColor)
                }
            }

            is MarkdownInline.Strikethrough -> {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    appendInlineList(inline.children, inlineCodeContainerColor, linkColor)
                }
            }

            is MarkdownInline.InlineCode -> {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = inlineCodeContainerColor,
                    ),
                ) {
                    append(inline.code)
                }
            }

            is MarkdownInline.Link -> {
                // Render label as styled text only (no clickable links / Intent / WebView).
                withStyle(
                    SpanStyle(
                        color = linkColor,
                        textDecoration = TextDecoration.Underline,
                    ),
                ) {
                    append(inline.label)
                }
            }
        }
    }
}
