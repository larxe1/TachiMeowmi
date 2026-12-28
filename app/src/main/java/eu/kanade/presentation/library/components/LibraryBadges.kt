package eu.kanade.presentation.library.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Folder

private val DarkBadgeScrim = Color(0xD1111318)
private val LightBadgeScrim = Color(0xD9FFFFFF)
private val PillBadgeShape = RoundedCornerShape(6.dp)

// Unread and downloaded marks sit on artwork of any colour, so they keep one dark ink in every theme
private val InkBadge = Color(0xE6111318)
private val InkBadgeContent = Color(0xFFF4F2EE)
private val InkBadgeDot = Color(0xFFF45D58)
private val InkBadgeShape = RoundedCornerShape(999.dp)

@Composable
private fun floatingScrimColor(): Color {
    return if (MaterialTheme.colorScheme.background.luminance() > 0.5f) {
        LightBadgeScrim
    } else {
        DarkBadgeScrim
    }
}

@Composable
internal fun DownloadsBadge(count: Int) {
    if (count > 0) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(InkBadge),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Check,
                contentDescription = null,
                tint = InkBadgeContent,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

@Composable
internal fun UnreadBadge(count: Long) {
    if (count > 0) {
        Row(
            modifier = Modifier
                .clip(InkBadgeShape)
                .background(InkBadge)
                .padding(start = 6.dp, top = 2.dp, end = 7.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(InkBadgeDot, CircleShape),
            )
            Text(
                text = "$count",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = InkBadgeContent,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun LanguageBadge(
    isLocal: Boolean,
    sourceLanguage: String,
) {
    if (isLocal) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(floatingScrimColor())
                .border(
                    width = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(12.dp),
            )
        }
    } else if (sourceLanguage.isNotEmpty()) {
        Box(
            modifier = Modifier
                .clip(PillBadgeShape)
                .background(floatingScrimColor())
                .border(
                    width = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    shape = PillBadgeShape,
                )
                .padding(horizontal = 5.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = sourceLanguage.uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

@PreviewLightDark
@Composable
private fun BadgePreview() {
    TachiyomiPreviewTheme {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DownloadsBadge(count = 10)
            UnreadBadge(count = 10)
            LanguageBadge(isLocal = true, sourceLanguage = "EN")
            LanguageBadge(isLocal = false, sourceLanguage = "EN")
        }
    }
}
