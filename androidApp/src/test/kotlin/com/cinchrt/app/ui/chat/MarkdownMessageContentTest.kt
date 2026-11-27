package com.cinchrt.app.ui.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.cinchrt.app.ui.theme.CinchRtTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarkdownMessageContentTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun rendersHeadingsAndInlineFormattedParagraphWithoutLaunchingLinks() {
        val markdown = """
            # Architecture Overview
            ### Subheading Three
            ###### Level Six
            Use **bold**, *italic*, ~~deprecated~~, `val x = 1`, and [CinchRT Docs](https://example.com/docs).
        """.trimIndent()

        composeRule.setContent {
            CinchRtTheme {
                MarkdownMessageContent(
                    markdown = markdown,
                    textColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        composeRule.onNodeWithText("Architecture Overview").assertIsDisplayed()
        composeRule.onNodeWithText("Subheading Three").assertIsDisplayed()
        composeRule.onNodeWithText("Level Six").assertIsDisplayed()

        val expectedParagraph = "Use bold, italic, deprecated, val x = 1, and CinchRT Docs."
        val paragraphNode = composeRule.onNodeWithText(expectedParagraph)
        paragraphNode.assertIsDisplayed()

        val annotatedText = paragraphNode.fetchSemanticsNode()
            .config[SemanticsProperties.Text]
            .single()
        val spanStyles = annotatedText.spanStyles

        assertTrue(
            "Expected bold span on 'bold'",
            spanStyles.any {
                annotatedText.text.substring(it.start, it.end) == "bold" &&
                    it.item.fontWeight == FontWeight.Bold
            },
        )
        assertTrue(
            "Expected italic span on 'italic'",
            spanStyles.any {
                annotatedText.text.substring(it.start, it.end) == "italic" &&
                    it.item.fontStyle == FontStyle.Italic
            },
        )
        assertTrue(
            "Expected strikethrough span on 'deprecated'",
            spanStyles.any {
                annotatedText.text.substring(it.start, it.end) == "deprecated" &&
                    it.item.textDecoration == TextDecoration.LineThrough
            },
        )
        assertTrue(
            "Expected monospace span on inline code",
            spanStyles.any {
                annotatedText.text.substring(it.start, it.end) == "val x = 1" &&
                    it.item.fontFamily == FontFamily.Monospace
            },
        )
        assertTrue(
            "Expected underlined link span on link label",
            spanStyles.any {
                annotatedText.text.substring(it.start, it.end) == "CinchRT Docs" &&
                    it.item.textDecoration == TextDecoration.Underline
            },
        )

        // Verify tapping the link text does not launch any external Intent/Activity.
        assertNull(paragraphNode.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick))
        paragraphNode.performClick()
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, composeRule.onAllNodesWithTag("markdown_code_fence").fetchSemanticsNodes().size)
    }

    @Test
    fun rendersBulletListsOrderedListsBlockQuotesAndHorizontalRules() {
        val markdown = """
            - First **bullet**
            - Second `item`

            3. Third ordered
            4. Fourth ordered

            > Important **note** inside quote

            ---
        """.trimIndent()

        composeRule.setContent {
            CinchRtTheme {
                MarkdownMessageContent(
                    markdown = markdown,
                    textColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        assertEquals(2, composeRule.onAllNodesWithText("• ").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("First bullet").assertIsDisplayed()
        composeRule.onNodeWithText("Second item").assertIsDisplayed()
        composeRule.onNodeWithText("3. ").assertIsDisplayed()
        composeRule.onNodeWithText("Third ordered").assertIsDisplayed()
        composeRule.onNodeWithText("4. ").assertIsDisplayed()
        composeRule.onNodeWithText("Fourth ordered").assertIsDisplayed()
        composeRule.onNodeWithText("Important note inside quote").assertIsDisplayed()
    }

    @Test
    fun rendersClosedCodeFenceWithLanguageTagAndHorizontalScrolling() {
        // Exceed 240.dp + scroll delta even under Robolectric's 1px/char ShadowPaint metrics.
        val repeatedArgs = (1..25).joinToString(", ") { index -> "parameter$index = ${index * 100}" }
        val longLine = "val result = veryLongFunctionNameThatExceedsTheViewportWidth($repeatedArgs)"
        val markdown = """
            ```kotlin
            $longLine
            println(result)
            ```
        """.trimIndent()

        composeRule.setContent {
            CinchRtTheme {
                Box(modifier = Modifier.width(240.dp)) {
                    MarkdownMessageContent(
                        markdown = markdown,
                        textColor = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("markdown_code_fence").assertIsDisplayed()
        composeRule.onNodeWithTag("markdown_code_fence_language")
            .assertIsDisplayed()
            .assertTextEquals("kotlin")

        val codeTextNode = composeRule.onNodeWithText("$longLine\nprintln(result)")
        codeTextNode.assertIsDisplayed()

        val scrollNode = composeRule.onNode(hasScrollAction())
        val scrollAxis = scrollNode.fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
        assertTrue("Expected horizontal scroll range > 0 for long code line", scrollAxis != null && scrollAxis.maxValue() > 0f)

        scrollNode.performSemanticsAction(SemanticsActions.ScrollBy) { scrollBy ->
            scrollBy(120f, 0f)
        }
        composeRule.waitForIdle()
        val updatedAxis = scrollNode.fetchSemanticsNode()
            .config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue("Expected horizontal scroll offset to advance", updatedAxis.value() > 0f)
    }

    @Test
    fun rendersUnclosedCodeFenceAndCodeFenceWithoutLanguageTag() {
        var markdown by mutableStateOf(
            """
            ```python
            def greet(name):
                return f"Hello, {name}"
            """.trimIndent(),
        )

        composeRule.setContent {
            CinchRtTheme {
                MarkdownMessageContent(
                    markdown = markdown,
                    textColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        // Unclosed fence during streaming should still render language header and code content.
        composeRule.onNodeWithTag("markdown_code_fence").assertIsDisplayed()
        composeRule.onNodeWithTag("markdown_code_fence_language")
            .assertIsDisplayed()
            .assertTextEquals("python")
        composeRule.onNodeWithText("def greet(name):\n    return f\"Hello, {name}\"")
            .assertIsDisplayed()

        // Switching to a fence without a language tag omits the language header strip.
        markdown = """
            ```
            plain code line
            ```
        """.trimIndent()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("markdown_code_fence").assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("markdown_code_fence_language").fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithText("plain code line").assertIsDisplayed()
    }
}
