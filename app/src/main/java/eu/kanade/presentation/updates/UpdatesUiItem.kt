package eu.kanade.presentation.updates

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.MeowmiGroupLabel
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.presentation.manga.components.ChapterDownloadIndicator
import eu.kanade.presentation.manga.components.DotSeparatorText
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.ui.updates.UpdatesItem
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toLocalDateTime
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.roundedfilled.Bookmark
import mihon.icons.materialsymbols.roundedfilled.Circle
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Clock

const val MAX_VISIBLE_CHAPTERS_PER_GROUP = 3

internal data class UpdatesDateJumpEntry(
    val header: UpdatesUiModel.Header,
    val lazyListIndex: Int,
)

internal fun LazyListScope.updatesLastUpdatedItem(
    lastUpdated: Long,
) {
    item(key = "updates-lastUpdated") {
        UpdatesLastUpdatedHeader(
            lastUpdated = lastUpdated,
            modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null),
        )
    }
}

@Composable
internal fun UpdatesLastUpdatedHeader(
    lastUpdated: Long,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .padding(horizontal = 20.dp, vertical = MaterialTheme.padding.small),
    ) {
        Text(
            text = stringResource(MR.strings.updates_last_update_info, relativeTimeSpanString(lastUpdated)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal fun LazyListScope.updatesDateJumpStripItem(
    entries: List<UpdatesDateJumpEntry>,
    activeIndex: Int,
    onJumpToDate: (Int) -> Unit,
) {
    item(key = "meowmi-updates-date-jump-strip") {
        UpdatesDateJumpStrip(
            entries = entries,
            activeIndex = activeIndex,
            onJumpToDate = onJumpToDate,
            modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null),
        )
    }
}

@Composable
internal fun UpdatesDateJumpStrip(
    entries: List<UpdatesDateJumpEntry>,
    activeIndex: Int,
    onJumpToDate: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) return

    val today = remember { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date }
    val yesterday = remember(today) { today.minus(1, DateTimeUnit.DAY) }
    val locale = LocalLocale.current.platformLocale

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        entries.forEachIndexed { index, entry ->
            val isSelected = index == activeIndex
            val dateLabel = formatCompactCalendarDate(
                date = entry.header.date,
                today = today,
                yesterday = yesterday,
                locale = locale,
            )
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = if (isSelected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                },
                border = if (isSelected) {
                    null
                } else {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(28.dp))
                    .clickable { onJumpToDate(entry.lazyListIndex) },
            ) {
                Text(
                    text = "$dateLabel (${entry.header.itemCount})",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

internal fun LazyListScope.updatesUiItems(
    uiModels: List<UpdatesUiModel>,
    selectionMode: Boolean,
    expandedGroups: SnapshotStateMap<String, Boolean>,
    onUpdateSelected: (UpdatesItem, Boolean, Boolean) -> Unit,
    onClickCover: (UpdatesItem) -> Unit,
    onClickUpdate: (UpdatesItem) -> Unit,
    onDownloadChapter: (List<UpdatesItem>, ChapterDownloadAction) -> Unit,
) {
    itemsIndexed(
        items = uiModels,
        contentType = { _, model ->
            when (model) {
                is UpdatesUiModel.Header -> "header"
                is UpdatesUiModel.MangaGroup -> "manga_group"
            }
        },
        key = { _, model ->
            when (model) {
                is UpdatesUiModel.Header -> "updatesHeader-${model.date}"
                is UpdatesUiModel.MangaGroup -> "updatesGroup-${model.date}-${model.mangaId}"
            }
        },
    ) { _, model ->
        when (model) {
            is UpdatesUiModel.Header -> {
                val today = remember { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date }
                val yesterday = remember(today) { today.minus(1, DateTimeUnit.DAY) }
                val locale = LocalLocale.current.platformLocale
                MeowmiGroupLabel(
                    modifier = Modifier.animateItem(),
                    text = formatHeaderCalendarDate(
                        date = model.date,
                        today = today,
                        yesterday = yesterday,
                        locale = locale,
                    ),
                    action = {
                        Text(
                            text = model.itemCount.toString(),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    },
                )
            }
            is UpdatesUiModel.MangaGroup -> {
                val groupKey = "${model.date}|${model.mangaId}"
                val isExpanded = expandedGroups[groupKey] == true
                UpdatesMangaGroupCard(
                    group = model,
                    isExpanded = isExpanded,
                    selectionMode = selectionMode,
                    onToggleExpanded = { expandedGroups[groupKey] = !isExpanded },
                    onClickCover = { onClickCover(model.items.first()) }.takeIf { !selectionMode },
                    onClickChapter = { updatesItem ->
                        when {
                            selectionMode -> onUpdateSelected(updatesItem, !updatesItem.selected, false)
                            else -> onClickUpdate(updatesItem)
                        }
                    },
                    onLongClickChapter = { updatesItem ->
                        onUpdateSelected(updatesItem, !updatesItem.selected, true)
                    },
                    onDownloadChapter = if (selectionMode) {
                        null
                    } else {
                        { updatesItem, action ->
                            onDownloadChapter(listOf(updatesItem), action)
                        }
                    },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

@Composable
private fun UpdatesMangaGroupCard(
    group: UpdatesUiModel.MangaGroup,
    isExpanded: Boolean,
    selectionMode: Boolean,
    onToggleExpanded: () -> Unit,
    onClickCover: (() -> Unit)?,
    onClickChapter: (UpdatesItem) -> Unit,
    onLongClickChapter: (UpdatesItem) -> Unit,
    onDownloadChapter: ((UpdatesItem, ChapterDownloadAction) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val coverShape = RoundedCornerShape(8.dp)
    val visibleItems = if (isExpanded || group.items.size <= MAX_VISIBLE_CHAPTERS_PER_GROUP) {
        group.items
    } else {
        group.items.take(MAX_VISIBLE_CHAPTERS_PER_GROUP)
    }
    val hiddenCount = (group.items.size - MAX_VISIBLE_CHAPTERS_PER_GROUP).coerceAtLeast(0)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (onClickCover != null && !selectionMode) {
                            Modifier.clickable(onClick = onClickCover)
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MangaCover.Book(
                    modifier = Modifier
                        .width(40.dp)
                        .height(56.dp)
                        .border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                            shape = coverShape,
                        ),
                    data = group.coverData,
                    shape = coverShape,
                    onClick = onClickCover,
                )

                Text(
                    text = group.mangaTitle,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            visibleItems.forEach { updatesItem ->
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                )
                UpdatesChapterRow(
                    updatesItem = updatesItem,
                    onClick = { onClickChapter(updatesItem) },
                    onLongClick = { onLongClickChapter(updatesItem) },
                    onDownloadChapter = onDownloadChapter?.let { callback ->
                        { action -> callback(updatesItem, action) }
                    },
                )
            }

            if (hiddenCount > 0) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                )
                val toggleLabel = when {
                    isExpanded -> stringResource(MR.strings.updates_show_less_chapters)
                    hiddenCount == 1 -> stringResource(MR.strings.updates_show_more_chapters_one)
                    else -> stringResource(MR.strings.updates_show_more_chapters, hiddenCount)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onToggleExpanded)
                        .heightIn(min = 40.dp)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = toggleLabel,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun UpdatesChapterRow(
    updatesItem: UpdatesItem,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownloadChapter: ((ChapterDownloadAction) -> Unit)?,
) {
    val update = updatesItem.update
    val haptic = LocalHapticFeedback.current
    val textAlpha = if (update.read) READ_TEXT_ALPHA else 1f
    val readProgress = update.lastPageRead
        .takeIf { !update.read && it > 0 }
        ?.let { stringResource(MR.strings.chapter_progress, it + 1) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (updatesItem.selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                } else {
                    Color.Transparent
                },
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    onLongClick()
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                },
            )
            .heightIn(min = 48.dp)
            .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .padding(end = 8.dp)
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                var textHeight by remember { mutableIntStateOf(0) }
                if (!update.read) {
                    Icon(
                        imageVector = MaterialSymbols.RoundedFilled.Circle,
                        contentDescription = stringResource(MR.strings.unread),
                        modifier = Modifier
                            .height(8.dp)
                            .padding(end = 6.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                if (update.bookmark) {
                    Icon(
                        imageVector = MaterialSymbols.RoundedFilled.Bookmark,
                        contentDescription = stringResource(MR.strings.action_filter_bookmarked),
                        modifier = Modifier
                            .sizeIn(maxHeight = with(LocalDensity.current) { textHeight.toDp() - 2.dp }),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                }
                Text(
                    text = update.chapterName,
                    maxLines = 1,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = textAlpha),
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { textHeight = it.size.height },
                    modifier = Modifier.weight(weight = 1f, fill = false),
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = relativeTimeSpanString(update.effectiveDate.toEpochMilliseconds()),
                    maxLines = 1,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = textAlpha),
                    overflow = TextOverflow.Ellipsis,
                )
                if (readProgress != null) {
                    DotSeparatorText()
                    Text(
                        text = readProgress,
                        maxLines = 1,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        ChapterDownloadIndicator(
            enabled = onDownloadChapter != null,
            modifier = Modifier.padding(start = 4.dp),
            downloadStateProvider = updatesItem.downloadStateProvider,
            downloadProgressProvider = updatesItem.downloadProgressProvider,
            onClick = { onDownloadChapter?.invoke(it) },
        )
    }
}

@Composable
private fun formatHeaderCalendarDate(
    date: LocalDate,
    today: LocalDate,
    yesterday: LocalDate,
    locale: Locale,
): String {
    val javaDate = date.toJavaLocalDate()
    val shortDate = remember(date, locale) {
        DateTimeFormatter.ofPattern("MMM d", locale).format(javaDate)
    }
    return when {
        date == today -> stringResource(MR.strings.updates_today_date, shortDate)
        date == yesterday -> stringResource(MR.strings.updates_yesterday_date, shortDate)
        date.year == today.year -> remember(date, locale) {
            DateTimeFormatter.ofPattern("EEE, MMM d", locale).format(javaDate)
        }
        else -> remember(date, locale) {
            DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", locale).format(javaDate)
        }
    }
}

@Composable
private fun formatCompactCalendarDate(
    date: LocalDate,
    today: LocalDate,
    yesterday: LocalDate,
    locale: Locale,
): String {
    val javaDate = date.toJavaLocalDate()
    val shortDate = remember(date, locale) {
        DateTimeFormatter.ofPattern("MMM d", locale).format(javaDate)
    }
    return when {
        date == today -> stringResource(MR.strings.updates_today_date, shortDate)
        date == yesterday -> stringResource(MR.strings.updates_yesterday_date, shortDate)
        date.year == today.year -> shortDate
        else -> remember(date, locale) {
            DateTimeFormatter.ofPattern("MMM d, yyyy", locale).format(javaDate)
        }
    }
}

// Read rows stay legible: dimmed, not greyed out
private const val READ_TEXT_ALPHA = 0.6f
