package com.cinchrt.app.ui.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private const val TYPING_DOT_COUNT = 3
private val TYPING_DOT_SIZE = 7.dp
private val TYPING_DOT_SPACING = 4.dp
private const val TYPING_PULSE_DURATION_MS = 480
private const val TYPING_DOT_STAGGER_MS = 160
private const val MIN_DOT_ALPHA = 0.35f
private const val MAX_DOT_ALPHA = 1.0f
private const val MIN_DOT_SCALE = 0.75f
private const val MAX_DOT_SCALE = 1.0f

/**
 * Renders 3 staggered pulsing circular dots using [rememberInfiniteTransition].
 *
 * Animated [State] values are read exclusively inside [Modifier.graphicsLayer] so pulsing runs
 * in the draw/layer phase without triggering per-frame Compose recompositions.
 */
@Composable
fun PulsingTypingDots(
    dotColor: Color,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "typing_dots")
    val dotStates: List<State<Float>> = List(TYPING_DOT_COUNT) { index ->
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = TYPING_PULSE_DURATION_MS,
                    easing = FastOutSlowInEasing,
                ),
                repeatMode = RepeatMode.Reverse,
                initialStartOffset = StartOffset(offsetMillis = index * TYPING_DOT_STAGGER_MS),
            ),
            label = "typing_dot_$index",
        )
    }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(TYPING_DOT_SPACING),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        dotStates.forEach { dotState ->
            Box(
                modifier = Modifier
                    .size(TYPING_DOT_SIZE)
                    .graphicsLayer {
                        val progress = dotState.value
                        val scale = MIN_DOT_SCALE + (MAX_DOT_SCALE - MIN_DOT_SCALE) * progress
                        alpha = MIN_DOT_ALPHA + (MAX_DOT_ALPHA - MIN_DOT_ALPHA) * progress
                        scaleX = scale
                        scaleY = scale
                    }
                    .background(color = dotColor, shape = CircleShape),
            )
        }
    }
}

/**
 * Inline pre-TTFT typing indicator displayed in an assistant bubble before the first token arrives.
 */
@Composable
fun TypingIndicator(
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .testTag("chat_typing_indicator")
            .semantics(mergeDescendants = true) {
                contentDescription = "Thinking"
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PulsingTypingDots(dotColor = MaterialTheme.colorScheme.primary)
        Text(
            text = "Thinking…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Floating pill indicator anchored above the composer when active streaming output extends below
 * the bottom of the visible chat viewport.
 */
@Composable
fun StreamingBelowIndicator(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier
            .testTag("chat_streaming_below_indicator")
            .semantics(mergeDescendants = true) {
                contentDescription = "Streaming below, tap to scroll to bottom"
            },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = 4.dp,
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PulsingTypingDots(dotColor = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(
                text = "Streaming below",
                style = MaterialTheme.typography.labelMedium,
            )
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowDown,
                contentDescription = null,
            )
        }
    }
}
