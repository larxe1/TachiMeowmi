package app.tachimeowmi.ui.manga

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.data.SimilarWorkItem
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.LocalLibrary
import mihon.icons.materialsymbols.rounded.Search
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale

private val InkPillColor = Color(0xE6111318)
private val InkPillTextColor = Color(0xFFF5F7FA)
private val CoverCardWidth = 124.dp
private val CoverShape = RoundedCornerShape(12.dp)
private val PillShape = RoundedCornerShape(8.dp)
private val NonAlnumRegex = Regex("[^\\p{L}\\p{N}]+")
private val MultiSpaceRegex = Regex("\\s+")

/**
 * Formats an AniList 0..100 score into a compact rating pill such as `"★ 8.6"`.
 */
fun formatSimilarScore(averageScore: Int?): String? {
    if (averageScore == null || averageScore <= 0) return null
    val clamped = averageScore.coerceAtMost(100)
    return String.format(Locale.US, "★ %.1f", clamped / 10.0)
}

/**
 * Formats chapter count or release status for cover overlays (`"200 ch"`, `"Ongoing"`, etc.).
 */
fun formatSimilarChapters(chapters: Int?, status: String?): String? {
    if (chapters != null && chapters > 0) return "$chapters ch"
    return formatSimilarStatus(status)
}

/**
 * Formats an AniList publishing status enum value into a display label.
 */
fun formatSimilarStatus(status: String?): String? {
    return when (status?.trim()?.uppercase(Locale.US)) {
        "RELEASING", "ONGOING" -> "Ongoing"
        "FINISHED", "COMPLETED" -> "Finished"
        "HIATUS", "ON_HIATUS" -> "Hiatus"
        "CANCELLED", "CANCELED" -> "Cancelled"
        "NOT_YET_RELEASED", "UPCOMING" -> "Upcoming"
        else -> null
    }
}

/**
 * Formats an AniList relation or recommendation type into a concise label.
 */
fun formatSimilarRelation(relation: String): String {
    val key = relation.trim().uppercase(Locale.US)
    return when (key) {
        "PREQUEL" -> "Prequel"
        "SEQUEL" -> "Sequel"
        "SPIN_OFF" -> "Spin-off"
        "SIDE_STORY" -> "Side story"
        "ADAPTATION" -> "Adaptation"
        "PARENT" -> "Parent"
        "ALTERNATIVE" -> "Alternative"
        "SIMILAR", "RECOMMENDATION" -> "Similar"
        "CHARACTER" -> "Character"
        "SUMMARY" -> "Summary"
        "COMPILATION" -> "Compilation"
        "CONTAINS" -> "Contains"
        "" -> "Related"
        else ->
            key
                .split('_')
                .filter { it.isNotEmpty() }
                .joinToString(" ") { part ->
                    part.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }
                }
                .ifEmpty { "Related" }
    }
}

/**
 * Normalizes a title for case-insensitive, punctuation-insensitive library matching.
 */
fun normalizeSimilarMatchTitle(raw: String): String {
    return raw
        .lowercase(Locale.US)
        .replace(NonAlnumRegex, " ")
        .replace(MultiSpaceRegex, " ")
        .trim()
}

/**
 * Resolves a [SimilarWorkItem] to a visible non-Vault library manga ID when matched by ID or title.
 */
fun matchSimilarWorkToLibraryId(
    item: SimilarWorkItem,
    visibleLibraryIds: Set<Long>,
    visibleTitleToMangaId: Map<String, Long>,
): Long? {
    val existingId = item.libraryMangaId
    if (existingId != null && existingId in visibleLibraryIds) {
        return existingId
    }
    val primaryKey = normalizeSimilarMatchTitle(item.title)
    if (primaryKey.isNotEmpty()) {
        visibleTitleToMangaId[primaryKey]?.let { return it }
    }
    for (synonym in item.synonyms) {
        val key = normalizeSimilarMatchTitle(synonym)
        if (key.isNotEmpty()) {
            visibleTitleToMangaId[key]?.let { return it }
        }
    }
    return null
}

/**
 * Picks the most recently read chapter with `lastPageRead > 0` before its last page, even if the
 * chapter is marked `read == true` via partial-read completion.
 */
fun selectLastReadChapter(
    chapters: List<Chapter>,
    historyReadAtByChapterId: Map<Long, Long>,
    pageCountByChapterId: Map<Long, Int> = emptyMap(),
): Chapter? {
    return chapters
        .asSequence()
        .filter { chapter ->
            val maxPages = pageCountByChapterId[chapter.id]
            chapter.lastPageRead > 0 && (maxPages == null || maxPages <= 1 || chapter.lastPageRead < maxPages - 1)
        }
        .maxWithOrNull(
            compareBy<Chapter>(
                { historyReadAtByChapterId[it.id] ?: Long.MIN_VALUE },
                { it.dateFetch.toEpochMilliseconds() },
                { it.chapterNumber },
                { it.id },
            ),
        )
}

/**
 * Returns `true` when [lastReadChapter] provides an in-progress resume point to surface alongside
 * [nextUnreadChapter].
 */
fun shouldShowContinueWhereLeftOff(
    lastReadChapter: Chapter?,
    nextUnreadChapter: Chapter?,
): Boolean {
    if (lastReadChapter == null || lastReadChapter.lastPageRead <= 0) return false
    if (nextUnreadChapter == null) return true
    return lastReadChapter.id != nextUnreadChapter.id || lastReadChapter.lastPageRead > 0
}

@Composable
fun MeowmiSimilarWorksSection(
    items: List<SimilarWorkItem>,
    isLoading: Boolean,
    onOpenInLibrary: (Long) -> Unit,
    onSearchSources: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!isLoading && items.isEmpty()) return

    var selectedItem by remember { mutableStateOf<SimilarWorkItem?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(MR.strings.meowmi_similar_works_title),
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        if (items.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(
                    items = items,
                    key = { "${it.anilistId}:${it.relation}" },
                ) { item ->
                    SimilarWorkCard(
                        item = item,
                        onClick = { selectedItem = item },
                    )
                }
            }
        } else {
            Text(
                text = stringResource(MR.strings.meowmi_similar_works_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }

    selectedItem?.let { current ->
        SimilarWorkPreviewSheet(
            item = current,
            onDismissRequest = { selectedItem = null },
            onOpenInLibrary = { mangaId ->
                selectedItem = null
                onOpenInLibrary(mangaId)
            },
            onSearchSources = { title ->
                selectedItem = null
                onSearchSources(title)
            },
        )
    }
}

@Composable
private fun SimilarWorkCard(
    item: SimilarWorkItem,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val scoreText = remember(item.averageScore) { formatSimilarScore(item.averageScore) }
    val chapterText = remember(item.chapters, item.status) {
        formatSimilarChapters(item.chapters, item.status)
    }
    val relationLabel = remember(item.relation) { formatSimilarRelation(item.relation) }

    Column(
        modifier = Modifier
            .width(CoverCardWidth)
            .clip(CoverShape)
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(CoverShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            if (!item.coverUrl.isNullOrBlank()) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(item.coverUrl)
                        .crossfade(true)
                        .build(),
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            if (scoreText != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp),
                    shape = PillShape,
                    color = InkPillColor,
                    contentColor = InkPillTextColor,
                ) {
                    Text(
                        text = scoreText,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        maxLines = 1,
                    )
                }
            }

            if (item.libraryMangaId != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                    shape = PillShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Text(
                        text = stringResource(MR.strings.meowmi_similar_works_in_library),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        maxLines = 1,
                    )
                }
            }

            if (chapterText != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp),
                    shape = PillShape,
                    color = InkPillColor,
                    contentColor = InkPillTextColor,
                ) {
                    Text(
                        text = chapterText,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        maxLines = 1,
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = relationLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = FontWeight.Medium,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SimilarWorkPreviewSheet(
    item: SimilarWorkItem,
    onDismissRequest: () -> Unit,
    onOpenInLibrary: (Long) -> Unit,
    onSearchSources: (String) -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scoreText = remember(item.averageScore) { formatSimilarScore(item.averageScore) }
    val chapterCountText = remember(item.chapters) {
        item.chapters?.takeIf { it > 0 }?.let { "$it ch" }
    }
    val statusText = remember(item.status) { formatSimilarStatus(item.status) }
    val relationLabel = remember(item.relation) { formatSimilarRelation(item.relation) }
    val visibleTags = remember(item.tags) { item.tags.filter { it.isNotBlank() }.take(10) }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .width(96.dp)
                        .aspectRatio(2f / 3f)
                        .clip(CoverShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                ) {
                    if (!item.coverUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(item.coverUrl)
                                .crossfade(true)
                                .build(),
                            contentDescription = item.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = onDismissRequest,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Close,
                                contentDescription = stringResource(MR.strings.meowmi_similar_works_close),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PreviewMetaChip(
                            text = relationLabel,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        if (scoreText != null) {
                            PreviewMetaChip(
                                text = scoreText,
                                containerColor = InkPillColor,
                                contentColor = InkPillTextColor,
                            )
                        }
                        if (chapterCountText != null) {
                            PreviewMetaChip(
                                text = chapterCountText,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (statusText != null) {
                            PreviewMetaChip(
                                text = statusText,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            val synopsisText = item.synopsis?.takeIf { it.isNotBlank() }
                ?: stringResource(MR.strings.meowmi_similar_works_no_synopsis)
            Text(
                text = synopsisText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
            )

            if (visibleTags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    visibleTags.forEach { tag ->
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                            ),
                        ) {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            val libraryId = item.libraryMangaId
            if (libraryId != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { onOpenInLibrary(libraryId) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.LocalLibrary,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(MR.strings.meowmi_similar_works_open_library),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        onClick = { onSearchSources(item.title) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(MR.strings.meowmi_similar_works_search_sources),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Button(
                    onClick = { onSearchSources(item.title) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(MR.strings.meowmi_similar_works_search_sources),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewMetaChip(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = PillShape,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            maxLines = 1,
        )
    }
}
