package tachiyomi.presentation.core.components.material

import androidx.annotation.IntRange
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Slider colours for the TachiMeowmi slider: accent thumb and fill on a quiet neutral track, no tick marks.
 */
@Composable
fun meowmiSliderColors(): SliderColors {
    return SliderDefaults.colors(
        thumbColor = MaterialTheme.colorScheme.primary,
        activeTrackColor = MaterialTheme.colorScheme.primary,
        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        activeTickColor = Color.Transparent,
        inactiveTickColor = Color.Transparent,
    )
}

/**
 * The TachiMeowmi slider handle: a plain round thumb that shows a soft halo while it is held.
 */
@Composable
fun MeowmiSliderThumb(
    interactionSource: MutableInteractionSource,
    modifier: Modifier = Modifier,
    colors: SliderColors = meowmiSliderColors(),
    enabled: Boolean = true,
) {
    val pressed by interactionSource.collectIsPressedAsState()
    val dragged by interactionSource.collectIsDraggedAsState()
    val halo by animateFloatAsState(
        targetValue = if (enabled && (pressed || dragged)) 1f else 0f,
        label = "sliderThumbHalo",
    )
    val color = if (enabled) colors.thumbColor else colors.disabledThumbColor
    Box(
        modifier = modifier
            .size(ThumbSize)
            .drawBehind {
                if (halo > 0f) {
                    drawCircle(
                        color = color.copy(alpha = 0.18f * halo),
                        radius = size.minDimension / 2f + HaloSize.toPx() * halo,
                    )
                }
            }
            .background(color, CircleShape),
    )
}

/**
 * The TachiMeowmi slider track: one thin rounded line, filled up to the thumb.
 */
@Composable
fun MeowmiSliderTrack(
    sliderState: SliderState,
    modifier: Modifier = Modifier,
    colors: SliderColors = meowmiSliderColors(),
    enabled: Boolean = true,
    vertical: Boolean = false,
) {
    val active = if (enabled) colors.activeTrackColor else colors.disabledActiveTrackColor
    val inactive = if (enabled) colors.inactiveTrackColor else colors.disabledInactiveTrackColor
    val sized = if (vertical) {
        modifier
            .width(TrackThickness)
            .fillMaxHeight()
    } else {
        modifier
            .fillMaxWidth()
            .height(TrackThickness)
    }
    Canvas(modifier = sized) {
        val fraction = sliderState.coercedValueAsFraction
        val radius = CornerRadius(size.minDimension / 2f)
        drawRoundRect(color = inactive, cornerRadius = radius)
        if (fraction <= 0f) return@Canvas
        if (vertical) {
            drawRoundRect(
                color = active,
                size = Size(size.width, size.height * fraction),
                cornerRadius = radius,
            )
        } else {
            val filled = size.width * fraction
            val start = if (layoutDirection == LayoutDirection.Rtl) size.width - filled else 0f
            drawRoundRect(
                color = active,
                topLeft = Offset(start, 0f),
                size = Size(filled, size.height),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
fun Slider(
    value: Int,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: IntProgression = 0..1,
    @IntRange(from = 0) steps: Int = with(valueRange) { (last - first) - 1 },
    onValueChangeFinished: (() -> Unit)? = null,
    colors: SliderColors = meowmiSliderColors(),
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    thumb: @Composable (SliderState) -> Unit = {
        MeowmiSliderThumb(
            interactionSource = interactionSource,
            colors = colors,
            enabled = enabled,
        )
    },
    track: @Composable (SliderState) -> Unit = { sliderState ->
        MeowmiSliderTrack(sliderState = sliderState, colors = colors, enabled = enabled)
    },
) {
    val state = key(steps, valueRange) {
        rememberSliderState(
            value = value.toFloat(),
            steps = steps,
            trackRange = with(valueRange) { first.toFloat()..last.toFloat() },
        )
    }
    state.value = value.toFloat()
    Slider(
        state = state,
        modifier = modifier,
        enabled = enabled,
        onValueChange = { onValueChange(it.roundToInt()) },
        onValueChangeFinished = onValueChangeFinished,
        colors = colors,
        interactionSource = interactionSource,
        thumb = thumb,
        track = track,
    )
}

private val ThumbSize = 18.dp
private val HaloSize = 9.dp
private val TrackThickness = 4.dp
