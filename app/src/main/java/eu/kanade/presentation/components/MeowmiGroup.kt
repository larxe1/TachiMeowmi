package eu.kanade.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * A titled group of rows on one bordered surface: the TachiMeowmi list container.
 *
 * Rows go straight inside; never nest another card in it.
 */
@Composable
fun MeowmiSectionGroup(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.4.sp,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(GroupRadius),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                content = content,
            )
        }
    }
}

@Composable
fun MeowmiRowDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = 16.dp,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent, end = 16.dp),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
    )
}

/**
 * The quiet label above a group in a lazy list, with an optional trailing action on the same line.
 */
@Composable
fun MeowmiGroupLabel(
    text: String,
    modifier: Modifier = Modifier,
    action: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .padding(start = 20.dp, top = 8.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.4.sp,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        action()
    }
}

/**
 * One row of a group card in a lazy list. Consecutive segments join into a single bordered card:
 * the first rounds the top, the last rounds the bottom, and the rows between are split by an inset divider.
 */
@Composable
fun MeowmiGroupSegment(
    isFirst: Boolean,
    isLast: Boolean,
    modifier: Modifier = Modifier,
    dividerStartIndent: Dp = 16.dp,
    content: @Composable () -> Unit,
) {
    val fill = MaterialTheme.colorScheme.surfaceContainerLow
    val stroke = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val top = if (isFirst) GroupRadius else 0.dp
    val bottom = if (isLast) GroupRadius else 0.dp
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom))
            .background(fill)
            .drawWithContent {
                drawContent()
                val line = 1.dp.toPx()
                val half = line / 2f
                val radius = GroupRadius.toPx()
                // Edges this segment does not own are pushed outside the clip so they never draw
                val overshoot = radius * 2f
                val topY = if (isFirst) half else -overshoot
                val bottomY = if (isLast) size.height - half else size.height + overshoot
                drawRoundRect(
                    color = stroke,
                    topLeft = Offset(half, topY),
                    size = Size(size.width - line, bottomY - topY),
                    cornerRadius = CornerRadius(radius - half),
                    style = Stroke(width = line),
                )
                if (!isFirst) {
                    val startInset = dividerStartIndent.toPx()
                    val endInset = 16.dp.toPx()
                    val isRtl = layoutDirection == LayoutDirection.Rtl
                    drawLine(
                        color = divider,
                        start = Offset(if (isRtl) endInset else startInset, half),
                        end = Offset(size.width - if (isRtl) startInset else endInset, half),
                        strokeWidth = line,
                    )
                }
            },
    ) {
        content()
    }
}

private val GroupRadius = 14.dp
