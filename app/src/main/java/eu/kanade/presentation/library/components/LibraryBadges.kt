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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.ui.home.SmartShelfSort
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Folder
import java.math.BigDecimal
import java.util.Locale

private val DarkBadgeScrim = Color(0xD1111318)
private val LightBadgeScrim = Color(0xD9FFFFFF)
private val PillBadgeShape = RoundedCornerShape(6.dp)

// Unread and downloaded marks sit on artwork of any colour, so they keep one dark ink in every theme
private val InkBadge = Color(0xE6111318)
private val InkBadgeContent = Color(0xFFF4F2EE)
private val InkBadgeDot = Color(0xFFF45D58)
private val InkBadgeGreenDot = Color(0xFF34D399)
private val InkBadgeScore = Color(0xFFF6C768)
private val InkBadgeShape = RoundedCornerShape(999.dp)

internal fun formatReviewScoreBadge(
    scores: MangaReviewScores?,
    sort: SmartShelfSort? = null,
): Pair<String, String>? {
    if (scores == null) return null
    val prefix: String
    val rawScore: Double?
    val sourceLabel: String
    when (sort) {
        SmartShelfSort.REVIEW_MANGADEX -> {
            prefix = "MD"
            rawScore = scores.mangadex?.score
            sourceLabel = "MangaDex score"
        }
        SmartShelfSort.REVIEW_ANILIST -> {
            prefix = "AL"
            rawScore = scores.anilist?.score
            sourceLabel = "AniList score"
        }
        SmartShelfSort.REVIEW_MAL -> {
            prefix = "MAL"
            rawScore = scores.mal?.score
            sourceLabel = "MyAnimeList score"
        }
        SmartShelfSort.REVIEW_MANGA_UPDATES -> {
            prefix = "MU"
            rawScore = scores.mangaUpdates?.score
            sourceLabel = "MangaUpdates score"
        }
        else -> {
            prefix = "\u2605"
            rawScore = scores.averageScore
            sourceLabel = "Average review score"
        }
    }
    if (rawScore == null || !rawScore.isFinite() || rawScore <= 0.0) return null
    val formatted = String.format(Locale.US, "%.1f", rawScore)
    return "$prefix $formatted" to "$sourceLabel: $formatted / 10"
}

@Composable
internal fun ReviewScoreBadge(
    label: String?,
    contentDescriptionText: String? = null,
) {
    if (label.isNullOrBlank()) return
    Box(
        modifier = Modifier
            .semantics(mergeDescendants = true) {
                if (!contentDescriptionText.isNullOrBlank()) {
                    contentDescription = contentDescriptionText
                }
            }
            .clip(InkBadgeShape)
            .background(InkBadge)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
            color = InkBadgeScore,
            maxLines = 1,
        )
    }
}

internal fun formatLatestChapterLabel(
    latestChapterNumber: Double?,
    totalChapters: Long,
): String? {
    if (latestChapterNumber != null && latestChapterNumber.isFinite() && latestChapterNumber >= 0.0) {
        val numberText = BigDecimal.valueOf(latestChapterNumber).stripTrailingZeros().toPlainString()
        return "Ch. $numberText"
    }
    if (totalChapters > 0L) {
        return "$totalChapters ch"
    }
    return null
}

@Composable
internal fun LatestChapterBadge(
    unreadCount: Long,
    latestChapterNumber: Double?,
    totalChapters: Long,
) {
    val label = formatLatestChapterLabel(latestChapterNumber, totalChapters) ?: return
    val hasUnread = unreadCount > 0L
    val dotColor = if (hasUnread) InkBadgeDot else InkBadgeGreenDot
    val statusDescription = if (hasUnread) "$unreadCount unread" else "all read"
    val description = "Latest: $label ($statusDescription)"
    Row(
        modifier = Modifier
            .semantics(mergeDescendants = true) {
                contentDescription = description
            }
            .clip(InkBadgeShape)
            .background(InkBadge)
            .padding(start = 6.dp, top = 2.dp, end = 7.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(dotColor, CircleShape),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
            color = InkBadgeContent,
            maxLines = 1,
        )
    }
}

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
            LatestChapterBadge(unreadCount = 5, latestChapterNumber = 142.0, totalChapters = 142)
            LatestChapterBadge(unreadCount = 0, latestChapterNumber = 142.5, totalChapters = 143)
            ReviewScoreBadge(label = "\u2605 8.4", contentDescriptionText = "Average review score: 8.4 / 10")
            LanguageBadge(isLocal = true, sourceLanguage = "EN")
            LanguageBadge(isLocal = false, sourceLanguage = "EN")
        }
    }
}
