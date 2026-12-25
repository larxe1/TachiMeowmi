package tachiyomi.presentation.core.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.paddingFromBaseline
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import dev.icerock.moko.resources.StringResource
import tachiyomi.presentation.core.components.ActionButton
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.secondaryItemAlpha

data class EmptyScreenAction(
    val stringRes: StringResource,
    val icon: ImageVector,
    val onClick: () -> Unit,
)

@Composable
fun EmptyScreen(
    stringRes: StringResource,
    modifier: Modifier = Modifier,
    actions: List<EmptyScreenAction>? = null,
) {
    EmptyScreen(
        message = stringResource(stringRes),
        modifier = modifier,
        actions = actions,
    )
}

@Composable
fun EmptyScreen(
    message: String,
    modifier: Modifier = Modifier,
    actions: List<EmptyScreenAction>? = null,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        MeowmiEmptyIcon(modifier = Modifier.size(56.dp))

        Text(
            text = message,
            modifier = Modifier
                .paddingFromBaseline(top = 24.dp)
                .secondaryItemAlpha(),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )

        if (!actions.isNullOrEmpty()) {
            Row(
                modifier = Modifier
                    .padding(top = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                actions.fastForEach {
                    ActionButton(
                        modifier = Modifier.weight(1f),
                        title = stringResource(it.stringRes),
                        icon = it.icon,
                        onClick = it.onClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun MeowmiEmptyIcon(modifier: Modifier = Modifier) {
    val pageColor = MaterialTheme.colorScheme.onSurfaceVariant
    val accentColor = MaterialTheme.colorScheme.primary

    Canvas(modifier = modifier) {
        val emblemScale = size.minDimension / 54f
        val offsetX = (size.width - 108f * emblemScale) / 2f
        val offsetY = (size.height - 108f * emblemScale) / 2f
        val strokeWidth = 2.4f

        withTransform({
            translate(left = offsetX, top = offsetY)
            scale(scaleX = emblemScale, scaleY = emblemScale, pivot = Offset.Zero)
        }) {
            val bookmarkRibbon = Path().apply {
                moveTo(51.39f, 63.88f)
                lineTo(56.61f, 63.88f)
                lineTo(56.61f, 75.04f)
                lineTo(54.00f, 72.16f)
                lineTo(51.39f, 75.04f)
                close()
            }
            drawPath(path = bookmarkRibbon, color = accentColor)

            val pageLeft = Path().apply {
                moveTo(52.47f, 43.90f)
                cubicTo(48.96f, 41.20f, 44.37f, 39.85f, 39.96f, 39.49f)
                lineTo(36.63f, 34.00f)
                cubicTo(35.64f, 32.38f, 33.75f, 32.92f, 33.66f, 34.90f)
                lineTo(33.66f, 59.74f)
                cubicTo(33.66f, 61.36f, 34.83f, 62.53f, 36.45f, 62.71f)
                cubicTo(43.02f, 63.43f, 48.15f, 64.78f, 52.47f, 67.12f)
                close()
            }
            drawPath(
                path = pageLeft,
                color = pageColor.copy(alpha = 0.22f),
            )
            drawPath(
                path = pageLeft,
                color = pageColor,
                style = Stroke(width = 2.0f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            val pageRight = Path().apply {
                moveTo(55.53f, 43.90f)
                cubicTo(59.04f, 41.20f, 63.63f, 39.85f, 68.04f, 39.49f)
                lineTo(71.37f, 34.00f)
                cubicTo(72.36f, 32.38f, 74.25f, 32.92f, 74.34f, 34.90f)
                lineTo(74.34f, 59.74f)
                cubicTo(74.34f, 61.36f, 73.17f, 62.53f, 71.55f, 62.71f)
                cubicTo(64.98f, 63.43f, 59.85f, 64.78f, 55.53f, 67.12f)
                close()
            }
            drawPath(
                path = pageRight,
                color = pageColor.copy(alpha = 0.22f),
            )
            drawPath(
                path = pageRight,
                color = pageColor,
                style = Stroke(width = 2.0f, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            val earAccentLeft = Path().apply {
                moveTo(35.64f, 37.06f)
                lineTo(38.52f, 40.93f)
                cubicTo(37.17f, 40.84f, 36.27f, 40.93f, 35.64f, 41.29f)
                close()
            }
            drawPath(path = earAccentLeft, color = accentColor)

            val earAccentRight = Path().apply {
                moveTo(72.36f, 37.06f)
                lineTo(69.48f, 40.93f)
                cubicTo(70.83f, 40.84f, 71.73f, 40.93f, 72.36f, 41.29f)
                close()
            }
            drawPath(path = earAccentRight, color = accentColor)

            val cradleLeft = Path().apply {
                moveTo(30.24f, 43.72f)
                lineTo(30.24f, 63.88f)
                cubicTo(30.24f, 65.50f, 31.41f, 66.49f, 33.03f, 66.67f)
                cubicTo(39.24f, 67.30f, 44.91f, 68.38f, 48.87f, 70.09f)
            }
            drawPath(
                path = cradleLeft,
                color = pageColor,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            val cradleRight = Path().apply {
                moveTo(77.76f, 43.72f)
                lineTo(77.76f, 63.88f)
                cubicTo(77.76f, 65.50f, 76.59f, 66.49f, 74.97f, 66.67f)
                cubicTo(68.76f, 67.30f, 63.09f, 68.38f, 59.13f, 70.09f)
            }
            drawPath(
                path = cradleRight,
                color = pageColor,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}
