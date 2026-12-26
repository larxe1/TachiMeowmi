package eu.kanade.presentation.more

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.tachiyomi.R

@Composable
fun LogoHeader(
    iconPadding: PaddingValues = PaddingValues(),
    showDivider: Boolean = true,
    versionText: String? = null,
) {
    val inkColor = MaterialTheme.colorScheme.onSurface
    val accentColor = MaterialTheme.colorScheme.primary
    val mark = remember(inkColor, accentColor) {
        buildCatBookMark(inkColor = inkColor, accentColor = accentColor)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            modifier = Modifier.padding(iconPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = mark,
                contentDescription = null,
                tint = Color.Unspecified,
                modifier = Modifier.size(48.dp),
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.meowmi_browse_brand_name),
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                ),
                color = inkColor,
            )
            if (!versionText.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = versionText,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (showDivider) {
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
            )
        }
    }
}

private fun buildCatBookMark(
    inkColor: Color,
    accentColor: Color,
): ImageVector {
    val ink = SolidColor(inkColor)
    val accent = SolidColor(accentColor)
    return ImageVector.Builder(
        name = "TachiMeowmiCatBookMark",
        defaultWidth = 64.dp,
        defaultHeight = 64.dp,
        viewportWidth = 56f,
        viewportHeight = 56f,
    ).apply {
        addGroup(
            name = "cat_book_emblem",
            translationX = -26f,
            translationY = -26f,
        )
        addPath(
            pathData = PathParser().parsePathString(BOOKMARK_RIBBON_PATH).toNodes(),
            fill = accent,
        )
        addPath(
            pathData = PathParser().parsePathString(PAGE_LEFT_PATH).toNodes(),
            fill = ink,
        )
        addPath(
            pathData = PathParser().parsePathString(PAGE_RIGHT_PATH).toNodes(),
            fill = ink,
        )
        addPath(
            pathData = PathParser().parsePathString(EAR_ACCENT_LEFT_PATH).toNodes(),
            fill = accent,
        )
        addPath(
            pathData = PathParser().parsePathString(EAR_ACCENT_RIGHT_PATH).toNodes(),
            fill = accent,
        )
        addPath(
            pathData = PathParser().parsePathString(CRADLE_LEFT_PATH).toNodes(),
            stroke = ink,
            strokeLineWidth = 2.4f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        addPath(
            pathData = PathParser().parsePathString(CRADLE_RIGHT_PATH).toNodes(),
            stroke = ink,
            strokeLineWidth = 2.4f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        clearGroup()
    }.build()
}

private const val BOOKMARK_RIBBON_PATH =
    "M 51.39,63.88 L 56.61,63.88 L 56.61,75.04 L 54.00,72.16 L 51.39,75.04 Z"
private const val PAGE_LEFT_PATH =
    "M 52.47,43.90 C 48.96,41.20 44.37,39.85 39.96,39.49 L 36.63,34.00 " +
        "C 35.64,32.38 33.75,32.92 33.66,34.90 L 33.66,59.74 " +
        "C 33.66,61.36 34.83,62.53 36.45,62.71 C 43.02,63.43 48.15,64.78 52.47,67.12 Z"
private const val PAGE_RIGHT_PATH =
    "M 55.53,43.90 C 59.04,41.20 63.63,39.85 68.04,39.49 L 71.37,34.00 " +
        "C 72.36,32.38 74.25,32.92 74.34,34.90 L 74.34,59.74 " +
        "C 74.34,61.36 73.17,62.53 71.55,62.71 C 64.98,63.43 59.85,64.78 55.53,67.12 Z"
private const val EAR_ACCENT_LEFT_PATH =
    "M 35.64,37.06 L 38.52,40.93 C 37.17,40.84 36.27,40.93 35.64,41.29 Z"
private const val EAR_ACCENT_RIGHT_PATH =
    "M 72.36,37.06 L 69.48,40.93 C 70.83,40.84 71.73,40.93 72.36,41.29 Z"
private const val CRADLE_LEFT_PATH =
    "M 30.24,43.72 L 30.24,63.88 C 30.24,65.50 31.41,66.49 33.03,66.67 " +
        "C 39.24,67.30 44.91,68.38 48.87,70.09"
private const val CRADLE_RIGHT_PATH =
    "M 77.76,43.72 L 77.76,63.88 C 77.76,65.50 76.59,66.49 74.97,66.67 " +
        "C 68.76,67.30 63.09,68.38 59.13,70.09"
