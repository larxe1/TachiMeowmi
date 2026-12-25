package eu.kanade.presentation.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Help
import mihon.icons.materialsymbols.rounded.Refresh
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.ActionButton
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction

/**
 * Restrained editorial empty-state mark combining an open book silhouette with subtle cat ears
 * and a small amber bookmark ribbon accent.
 */
@Composable
fun MeowmiEmptyMark(
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    accent: Color = MaterialTheme.colorScheme.primary,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = (w * 0.048f).coerceAtLeast(1.5f)
        val stroke = Stroke(
            width = strokeWidth,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )

        // Subtle cat-ear ridge above the open book pages
        val earsPath = Path().apply {
            moveTo(w * 0.24f, h * 0.36f)
            lineTo(w * 0.29f, h * 0.17f)
            lineTo(w * 0.42f, h * 0.31f)
            quadraticTo(w * 0.50f, h * 0.29f, w * 0.58f, h * 0.31f)
            lineTo(w * 0.71f, h * 0.17f)
            lineTo(w * 0.76f, h * 0.36f)
        }
        drawPath(path = earsPath, color = tint, style = stroke)

        // Open book pages (left & right wings curving into center spine)
        val bookPath = Path().apply {
            // Left outer edge and bottom curve
            moveTo(w * 0.14f, h * 0.40f)
            lineTo(w * 0.14f, h * 0.74f)
            quadraticTo(w * 0.32f, h * 0.71f, w * 0.50f, h * 0.80f)
            // Right bottom curve and outer edge
            quadraticTo(w * 0.68f, h * 0.71f, w * 0.86f, h * 0.74f)
            lineTo(w * 0.86f, h * 0.40f)
            // Top page edges meeting at center spine
            quadraticTo(w * 0.68f, h * 0.36f, w * 0.50f, h * 0.45f)
            quadraticTo(w * 0.32f, h * 0.36f, w * 0.14f, h * 0.40f)
            close()
        }
        drawPath(path = bookPath, color = tint, style = stroke)

        // Center spine crease
        val spinePath = Path().apply {
            moveTo(w * 0.50f, h * 0.45f)
            lineTo(w * 0.50f, h * 0.80f)
        }
        drawPath(path = spinePath, color = tint, style = stroke)

        // Small amber bookmark ribbon on right page
        val ribbonPath = Path().apply {
            moveTo(w * 0.64f, h * 0.40f)
            lineTo(w * 0.64f, h * 0.61f)
            lineTo(w * 0.685f, h * 0.56f)
            lineTo(w * 0.73f, h * 0.61f)
            lineTo(w * 0.73f, h * 0.40f)
        }
        drawPath(path = ribbonPath, color = accent.copy(alpha = 0.9f))
    }
}

@PreviewLightDark
@Composable
private fun MeowmiEmptyMarkPreview() {
    TachiyomiPreviewTheme {
        Surface {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                MeowmiEmptyMark()
                Text(
                    text = stringResource(MR.strings.empty_screen),
                    modifier = Modifier.padding(top = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Row(
                    modifier = Modifier.padding(top = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    ActionButton(
                        modifier = Modifier.weight(1f),
                        title = stringResource(MR.strings.action_retry),
                        icon = MaterialSymbols.Rounded.Refresh,
                        onClick = {},
                    )
                }
            }
        }
    }
}

@PreviewLightDark
@Composable
private fun NoActionPreview() {
    TachiyomiPreviewTheme {
        Surface {
            EmptyScreen(
                stringRes = MR.strings.empty_screen,
            )
        }
    }
}

@PreviewLightDark
@Composable
private fun WithActionPreview() {
    TachiyomiPreviewTheme {
        Surface {
            EmptyScreen(
                stringRes = MR.strings.empty_screen,
                actions = listOf(
                    EmptyScreenAction(
                        stringRes = MR.strings.action_retry,
                        icon = MaterialSymbols.Rounded.Refresh,
                        onClick = {},
                    ),
                    EmptyScreenAction(
                        stringRes = MR.strings.getting_started_guide,
                        icon = MaterialSymbols.AutoMirroredRounded.Help,
                        onClick = {},
                    ),
                ),
            )
        }
    }
}
