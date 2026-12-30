package app.tachimeowmi.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.data.TrackerTagEntry
import eu.kanade.presentation.components.meowmiFilterChipColors
import eu.kanade.tachiyomi.ui.library.LibraryItem
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Search
import mihon.icons.materialsymbols.rounded.Sync
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

enum class TagFilterMode {
    AND,
    OR,
}

enum class TagTriState {
    OFF,
    INCLUDE,
    EXCLUDE,
}

@Immutable
data class TagFilterState(
    val included: Set<String> = emptySet(),
    val excluded: Set<String> = emptySet(),
    val mode: TagFilterMode = TagFilterMode.AND,
) {
    val isActive: Boolean
        get() = included.isNotEmpty() || excluded.isNotEmpty()

    fun stateOf(normalizedTag: String): TagTriState = when {
        normalizedTag in included -> TagTriState.INCLUDE
        normalizedTag in excluded -> TagTriState.EXCLUDE
        else -> TagTriState.OFF
    }

    fun toggle(tag: String): TagFilterState {
        val key = normalizeTagKey(tag)
        if (key.isEmpty()) return this
        return when (stateOf(key)) {
            TagTriState.OFF -> copy(included = included + key, excluded = excluded - key)
            TagTriState.INCLUDE -> copy(included = included - key, excluded = excluded + key)
            TagTriState.EXCLUDE -> copy(included = included - key, excluded = excluded - key)
        }
    }

    fun clear(): TagFilterState = TagFilterState(mode = mode)
}

@Immutable
data class TagCountItem(
    val key: String,
    val label: String,
    val count: Int,
)

@Immutable
data class TagEnrichmentProgress(
    val isRunning: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val lastUpdatedCount: Int? = null,
)

internal fun normalizeTagKey(tag: String): String = tag.trim().lowercase()

internal fun collectUniqueTags(
    sourceGenres: List<String>?,
    trackerTags: List<String>?,
): Map<String, String> {
    val merged = linkedMapOf<String, String>()
    for (raw in sourceGenres.orEmpty()) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) continue
        merged.putIfAbsent(trimmed.lowercase(), trimmed)
    }
    for (raw in trackerTags.orEmpty()) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) continue
        merged.putIfAbsent(trimmed.lowercase(), trimmed)
    }
    return merged
}

internal fun mergeTags(
    sourceGenres: List<String>?,
    trackerTags: List<String>?,
): List<String> = collectUniqueTags(sourceGenres, trackerTags).values.toList()

internal fun aggregateTagCounts(
    items: List<LibraryItem>,
    trackerTagsByMangaId: Map<Long, TrackerTagEntry>,
): List<TagCountItem> {
    val labels = mutableMapOf<String, String>()
    val counts = mutableMapOf<String, Int>()
    for (item in items) {
        val tags = collectUniqueTags(
            sourceGenres = item.libraryManga.manga.genre,
            trackerTags = trackerTagsByMangaId[item.id]?.tags,
        )
        for ((key, label) in tags) {
            labels.putIfAbsent(key, label)
            counts[key] = (counts[key] ?: 0) + 1
        }
    }
    return counts.entries
        .map { (key, count) ->
            TagCountItem(
                key = key,
                label = labels.getValue(key),
                count = count,
            )
        }
        .sortedWith(compareByDescending<TagCountItem> { it.count }.thenBy { it.key })
}

internal fun matchesTagFilter(
    normalizedTags: Set<String>,
    filter: TagFilterState,
): Boolean {
    if (!filter.isActive) return true
    if (filter.excluded.any { it in normalizedTags }) return false
    if (filter.included.isEmpty()) return true
    return when (filter.mode) {
        TagFilterMode.AND -> filter.included.all { it in normalizedTags }
        TagFilterMode.OR -> filter.included.any { it in normalizedTags }
    }
}

internal fun matchesTagFilter(
    sourceGenres: List<String>?,
    trackerTags: List<String>?,
    filter: TagFilterState,
): Boolean {
    if (!filter.isActive) return true
    val keys = collectUniqueTags(sourceGenres, trackerTags).keys
    return matchesTagFilter(keys, filter)
}

internal fun displayTagsWithActiveSelections(
    availableTags: List<TagCountItem>,
    filterState: TagFilterState,
    query: String,
): List<TagCountItem> {
    val existingKeys = availableTags.mapTo(mutableSetOf()) { it.key }
    val missingActive = (filterState.included + filterState.excluded)
        .filter { it !in existingKeys }
        .sorted()
        .map { TagCountItem(key = it, label = it, count = 0) }
    val all = availableTags + missingActive
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return all
    return all.filter { it.label.contains(trimmed, ignoreCase = true) }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun MeowmiTagFilterSheet(
    availableTags: List<TagCountItem>,
    filterState: TagFilterState,
    enrichmentProgress: TagEnrichmentProgress,
    onToggleTag: (String) -> Unit,
    onModeChange: (TagFilterMode) -> Unit,
    onClearFilters: () -> Unit,
    onFetchTags: () -> Unit,
    onDismiss: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val shownTags = remember(availableTags, filterState, searchQuery) {
        displayTagsWithActiveSelections(availableTags, filterState, searchQuery)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(MR.strings.meowmi_tags_sheet_title),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (filterState.isActive) {
                        Text(
                            text = stringResource(
                                MR.strings.meowmi_tags_active_summary,
                                filterState.included.size,
                                filterState.excluded.size,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (filterState.isActive) {
                    TextButton(onClick = onClearFilters) {
                        Text(stringResource(MR.strings.meowmi_tags_clear_filters))
                    }
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(stringResource(MR.strings.meowmi_tags_search_placeholder)) },
                leadingIcon = {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Search,
                        contentDescription = null,
                    )
                },
                trailingIcon = if (searchQuery.isEmpty()) {
                    null
                } else {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Close,
                                contentDescription = stringResource(MR.strings.meowmi_tags_clear_search),
                            )
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = filterState.mode == TagFilterMode.AND,
                    onClick = { onModeChange(TagFilterMode.AND) },
                    label = { Text(stringResource(MR.strings.meowmi_tags_match_all)) },
                    colors = meowmiFilterChipColors(),
                )
                FilterChip(
                    selected = filterState.mode == TagFilterMode.OR,
                    onClick = { onModeChange(TagFilterMode.OR) },
                    label = { Text(stringResource(MR.strings.meowmi_tags_match_any)) },
                    colors = meowmiFilterChipColors(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    onClick = onFetchTags,
                    enabled = !enrichmentProgress.isRunning,
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (enrichmentProgress.isRunning) {
                            stringResource(
                                MR.strings.meowmi_tags_fetch_progress,
                                enrichmentProgress.completed,
                                enrichmentProgress.total,
                            )
                        } else {
                            stringResource(MR.strings.meowmi_tags_fetch_action)
                        },
                        modifier = Modifier.padding(start = 8.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!enrichmentProgress.isRunning && enrichmentProgress.lastUpdatedCount != null) {
                    Text(
                        text = stringResource(
                            MR.strings.meowmi_tags_fetch_done,
                            enrichmentProgress.lastUpdatedCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (enrichmentProgress.isRunning && enrichmentProgress.total > 0) {
                val fraction = (enrichmentProgress.completed.toFloat() / enrichmentProgress.total.toFloat())
                    .coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Text(
                text = stringResource(MR.strings.meowmi_tags_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                when {
                    availableTags.isEmpty() && !filterState.isActive -> {
                        Text(
                            text = stringResource(MR.strings.meowmi_tags_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                    shownTags.isEmpty() -> {
                        Text(
                            text = stringResource(MR.strings.meowmi_tags_no_matches),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                    else -> {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            shownTags.forEach { item ->
                                val tagState = filterState.stateOf(item.key)
                                val chipDescription = when (tagState) {
                                    TagTriState.OFF -> stringResource(
                                        MR.strings.meowmi_tags_chip_include,
                                        item.label,
                                        item.count,
                                    )
                                    TagTriState.INCLUDE -> stringResource(
                                        MR.strings.meowmi_tags_chip_exclude,
                                        item.label,
                                        item.count,
                                    )
                                    TagTriState.EXCLUDE -> stringResource(
                                        MR.strings.meowmi_tags_chip_clear,
                                        item.label,
                                        item.count,
                                    )
                                }
                                val colors = when (tagState) {
                                    TagTriState.EXCLUDE -> FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.errorContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.onErrorContainer,
                                        selectedLeadingIconColor = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    else -> meowmiFilterChipColors()
                                }
                                FilterChip(
                                    selected = tagState != TagTriState.OFF,
                                    onClick = { onToggleTag(item.key) },
                                    label = {
                                        Text(
                                            text = "${item.label} (${item.count})",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    leadingIcon = when (tagState) {
                                        TagTriState.INCLUDE -> {
                                            {
                                                Icon(
                                                    imageVector = MaterialSymbols.Rounded.Check,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        }
                                        TagTriState.EXCLUDE -> {
                                            {
                                                Icon(
                                                    imageVector = MaterialSymbols.Rounded.Close,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        }
                                        TagTriState.OFF -> null
                                    },
                                    colors = colors,
                                    modifier = Modifier.semantics {
                                        contentDescription = chipDescription
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
