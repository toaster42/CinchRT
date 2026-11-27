package com.cinchrt.app.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.cinchrt.app.ui.theme.CinchRtTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TypingIndicatorTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun typingIndicator_advancesAnimationClockCleanlyAndExposesThinkingSemantics() {
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            CinchRtTheme {
                TypingIndicator()
            }
        }

        composeRule.mainClock.advanceTimeBy(160L)
        composeRule.onNodeWithTag("chat_typing_indicator").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_typing_indicator").assertContentDescriptionEquals("Thinking")
        composeRule.onNodeWithContentDescription("Thinking").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(320L)
        composeRule.onNodeWithTag("chat_typing_indicator").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertIsDisplayed()
    }

    @Test
    fun pulsingTypingDots_rendersAcrossStaggeredAnimationOffsetsWithoutRecompositionStall() {
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            CinchRtTheme {
                PulsingTypingDots(
                    dotColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("pulsing_dots"),
                )
            }
        }

        composeRule.mainClock.advanceTimeBy(160L)
        composeRule.onNodeWithTag("pulsing_dots").assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(320L)
        composeRule.onNodeWithTag("pulsing_dots").assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(480L)
        composeRule.onNodeWithTag("pulsing_dots").assertIsDisplayed()
    }

    @Test
    fun streamingBelowIndicator_displaysLabelAndInvokesOnClick() {
        composeRule.mainClock.autoAdvance = false
        var clickCount = 0

        composeRule.setContent {
            CinchRtTheme {
                StreamingBelowIndicator(
                    onClick = { clickCount += 1 },
                )
            }
        }

        composeRule.mainClock.advanceTimeBy(160L)
        composeRule.onNodeWithTag("chat_streaming_below_indicator")
            .assertIsDisplayed()
            .assertHasClickAction()
            .assertContentDescriptionEquals("Streaming below, tap to scroll to bottom")
        composeRule.onNodeWithText("Streaming below").assertIsDisplayed()
        assertEquals(0, clickCount)

        composeRule.mainClock.advanceTimeBy(320L)
        composeRule.onNodeWithTag("chat_streaming_below_indicator").performClick()
        composeRule.mainClock.advanceTimeBy(160L)

        assertEquals(1, clickCount)
    }
}
