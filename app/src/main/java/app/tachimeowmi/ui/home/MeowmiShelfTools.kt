package app.tachimeowmi.ui.home

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.data.ReviewScoreFetchProgress
import eu.kanade.presentation.components.meowmiFilterChipColors
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.ArrowDownward
import mihon.icons.materialsymbols.rounded.ArrowUpward
import mihon.icons.materialsymbols.rounded.Sync
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun smartShelfSortLabel(sort: SmartShelfSort): String = when (sort) {
    SmartShelfSort.LIBRARY_DEFAULT -> stringResource(MR.strings.meowmi_shelf_sort_default)
    SmartShelfSort.LAST_UPDATED -> stringResource(MR.strings.meowmi_shelf_sort_last_updated)
    SmartShelfSort.REVIEW_AVG -> stringResource(MR.strings.meowmi_shelf_sort_review_avg)
    SmartShelfSort.REVIEW_ANILIST -> stringResource(MR.strings.meowmi_shelf_sort_review_anilist)
    SmartShelfSort.REVIEW_MAL -> stringResource(MR.strings.meowmi_shelf_sort_review_mal)
    SmartShelfSort.REVIEW_MANGA_UPDATES -> stringResource(MR.strings.meowmi_shelf_sort_review_mu)
    SmartShelfSort.REVIEW_MANGADEX -> stringResource(MR.strings.meowmi_shelf_sort_review_mangadex)
    SmartShelfSort.LAST_READ -> stringResource(MR.strings.meowmi_shelf_sort_last_read)
    SmartShelfSort.ALPHABETICAL -> stringResource(MR.strings.meowmi_shelf_sort_alphabetical)
    SmartShelfSort.UNREAD_COUNT -> stringResource(MR.strings.meowmi_shelf_sort_unread)
    SmartShelfSort.TOTAL_CHAPTERS -> stringResource(MR.strings.meowmi_shelf_sort_total_chapters)
    SmartShelfSort.DATE_ADDED -> stringResource(MR.strings.meowmi_shelf_sort_date_added)
    SmartShelfSort.DOWNLOADED -> stringResource(MR.strings.meowmi_shelf_sort_downloaded)
}

@Composable
internal fun MeowmiShelfBar(shelf: SmartShelf, onOpen: () -> Unit, onClear: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = onOpen, modifier = Modifier.weight(1f)) {
            val label = if (shelf.name.isNotBlank()) "${shelf.name}: ${shelf.query}" else shelf.query
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (shelf.sort != SmartShelfSort.LIBRARY_DEFAULT) {
            AssistChip(
                onClick = onOpen,
                label = {
                    val arrow = if (shelf.sortAscending) "\u2191" else "\u2193"
                    Text("${smartShelfSortLabel(shelf.sort)} $arrow", maxLines = 1)
                },
            )
        }
        TextButton(onClick = onClear) {
            Text(stringResource(MR.strings.meowmi_shelf_tools_clear))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun MeowmiShelfTools(
    settings: SmartShelfSettings,
    searchQuery: String,
    activeShelf: SmartShelf?,
    reviewScoreProgress: ReviewScoreFetchProgress = ReviewScoreFetchProgress(),
    hasCachedReviewScores: Boolean = false,
    uncheckedReviewScoreCount: Int = reviewScoreProgress.uncheckedCount,
    unratedReviewScoreCount: Int = reviewScoreProgress.unratedCount,
    onFetchReviewScores: () -> Unit = {},
    onRetryUnratedScores: () -> Unit = onFetchReviewScores,
    onCancelReviewScoreFetch: () -> Unit = {},
    onChange: (SmartShelfSettings) -> Unit,
    onApply: (SmartShelf?) -> Unit,
    onUpdateActiveSort: (SmartShelfSort, Boolean) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
) {
    var editing by remember { mutableStateOf<SmartShelf?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun apply(shelf: SmartShelf?) {
        onApply(shelf)
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        val draft = editing
        if (draft != null) {
            ShelfEditor(
                draft = draft,
                settings = settings,
                onCancel = { editing = null },
                onSave = { newShelf ->
                    onChange(settings.replace(draft.takeIf { it.name.isNotEmpty() }, newShelf))
                    if (newShelf == null) editing = null else apply(newShelf)
                },
            )
            return@ModalBottomSheet
        }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(MR.strings.meowmi_shelf_tools_title), style = MaterialTheme.typography.titleLarge)
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = settings.autoOrganize,
                    role = Role.Switch,
                    onValueChange = { onChange(settings.copy(autoOrganize = it)) },
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(MR.strings.meowmi_shelf_tools_auto), modifier = Modifier.weight(1f))
                Switch(checked = settings.autoOrganize, onCheckedChange = null)
            }
            if (settings.autoOrganize) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        MR.strings.meowmi_shelf_tools_planned to "planned",
                        MR.strings.meowmi_shelf_tools_reading to "reading",
                        MR.strings.meowmi_shelf_tools_caughtup to "caughtup",
                        MR.strings.meowmi_shelf_tools_completed to "completed",
                    ).forEach { (label, progress) ->
                        val shelf = SmartShelf(stringResource(label), "progress:$progress", automatic = true)
                        val isSelected = activeShelf?.query == shelf.query && activeShelf.automatic
                        FilterChip(
                            selected = isSelected,
                            onClick = { apply(shelf.takeUnless { isSelected }) },
                            label = { Text(shelf.name) },
                            colors = meowmiFilterChipColors(),
                        )
                    }
                }
            }
            if (activeShelf != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ShelfSortSelector(
                    selectedSort = activeShelf.sort,
                    sortAscending = activeShelf.sortAscending,
                    onSelectSort = onUpdateActiveSort,
                )
            }
            if (settings.saved.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
            settings.saved.forEach { shelf ->
                val isSelected = activeShelf != null &&
                    !activeShelf.automatic &&
                    activeShelf.name == shelf.name &&
                    activeShelf.query == shelf.query
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        modifier = Modifier.weight(1f).clickable(role = Role.Button) { apply(shelf) }
                            .heightIn(min = 48.dp).padding(vertical = 4.dp),
                    ) {
                        Text(
                            shelf.name,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val detail = if (shelf.sort != SmartShelfSort.LIBRARY_DEFAULT) {
                            "${shelf.query} · ${smartShelfSortLabel(shelf.sort)}"
                        } else {
                            shelf.query
                        }
                        Text(
                            detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { editing = shelf }) { Text(stringResource(MR.strings.action_edit)) }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ReviewScoreFetchRow(
                progress = reviewScoreProgress,
                hasCachedScores = hasCachedReviewScores,
                uncheckedCount = uncheckedReviewScoreCount,
                unratedCount = unratedReviewScoreCount,
                onFetch = onFetchReviewScores,
                onRetryUnrated = onRetryUnratedScores,
                onCancel = onCancelReviewScoreFetch,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { editing = SmartShelf("", searchQuery) }) {
                    Text(stringResource(MR.strings.meowmi_shelf_tools_new))
                }
                if (activeShelf != null) {
                    TextButton(onClick = { apply(null) }) {
                        Text(stringResource(MR.strings.meowmi_shelf_tools_clear))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShelfSortSelector(
    selectedSort: SmartShelfSort,
    sortAscending: Boolean,
    onSelectSort: (SmartShelfSort, Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(MR.strings.meowmi_shelf_sort_by),
                style = MaterialTheme.typography.titleSmall,
            )
            if (selectedSort != SmartShelfSort.LIBRARY_DEFAULT) {
                FilterChip(
                    selected = true,
                    onClick = { onSelectSort(selectedSort, !sortAscending) },
                    label = {
                        Text(
                            stringResource(
                                if (sortAscending) {
                                    MR.strings.meowmi_shelf_sort_asc
                                } else {
                                    MR.strings.meowmi_shelf_sort_desc
                                },
                            ),
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (sortAscending) {
                                MaterialSymbols.Rounded.ArrowUpward
                            } else {
                                MaterialSymbols.Rounded.ArrowDownward
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    colors = meowmiFilterChipColors(),
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            (listOf(SmartShelfSort.LIBRARY_DEFAULT) + SmartShelfSort.PC_PARITY_ORDER).forEach { sort ->
                val isSelected = selectedSort == sort
                FilterChip(
                    selected = isSelected,
                    onClick = {
                        val nextAsc = if (isSelected) !sortAscending else sort.defaultAscending
                        onSelectSort(sort, nextAsc)
                    },
                    label = { Text(smartShelfSortLabel(sort), maxLines = 1) },
                    colors = meowmiFilterChipColors(),
                )
            }
        }
        if (selectedSort.isReviewSort) {
            Text(
                text = stringResource(MR.strings.meowmi_review_scores_missing_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReviewScoreFetchRow(
    progress: ReviewScoreFetchProgress,
    hasCachedScores: Boolean,
    uncheckedCount: Int,
    unratedCount: Int,
    onFetch: () -> Unit,
    onRetryUnrated: () -> Unit,
    onCancel: () -> Unit,
) {
    val showRetryUnrated = uncheckedCount == 0 && unratedCount > 0
    val buttonLabel = when {
        uncheckedCount > 0 -> MR.strings.meowmi_review_scores_fetch_missing
        showRetryUnrated -> MR.strings.meowmi_review_scores_retry_unrated
        else -> MR.strings.meowmi_review_scores_fetch
    }
    val buttonAction = if (showRetryUnrated) onRetryUnrated else onFetch
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (progress.isRunning) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.heightIn(min = 42.dp),
                ) {
                    Text(
                        text = stringResource(
                            MR.strings.meowmi_review_scores_fetching,
                            progress.completed,
                            progress.total,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = onCancel) {
                    Text(stringResource(MR.strings.meowmi_review_scores_cancel))
                }
            } else {
                OutlinedButton(
                    onClick = buttonAction,
                    modifier = Modifier.heightIn(min = 42.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(buttonLabel),
                        modifier = Modifier.padding(start = 6.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val lastCount = progress.lastUpdatedCount
                val scoredCount = progress.scoredCount
                when {
                    lastCount != null -> {
                        Text(
                            text = stringResource(MR.strings.meowmi_review_scores_done, lastCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    scoredCount > 0 || unratedCount > 0 -> {
                        Text(
                            text = stringResource(
                                MR.strings.meowmi_review_scores_status_summary,
                                scoredCount,
                                unratedCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    !hasCachedScores -> {
                        Text(
                            text = stringResource(MR.strings.meowmi_review_scores_missing_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (progress.isRunning && progress.total > 0) {
            val fraction = (progress.completed.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShelfEditor(
    draft: SmartShelf,
    settings: SmartShelfSettings,
    onCancel: () -> Unit,
    onSave: (SmartShelf?) -> Unit,
) {
    var name by remember { mutableStateOf(draft.name) }
    var query by remember { mutableStateOf(draft.query) }
    var selectedSort by remember { mutableStateOf(draft.sort) }
    var sortAscending by remember { mutableStateOf(draft.sortAscending) }
    var confirmDelete by remember { mutableStateOf(false) }
    val duplicate = settings.saved.any { it != draft && it.name.equals(name.trim(), ignoreCase = true) }
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val title = if (draft.name.isEmpty()) MR.strings.meowmi_shelf_tools_new else MR.strings.meowmi_shelf_tools_edit
        Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            singleLine = true,
            label = { Text(stringResource(MR.strings.meowmi_shelf_tools_name)) },
            isError = duplicate,
            supportingText = if (duplicate) {
                { Text(stringResource(MR.strings.meowmi_shelf_tools_duplicate)) }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(MR.strings.meowmi_shelf_tools_query)) },
            placeholder = { Text(stringResource(MR.strings.meowmi_shelf_tools_example)) },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("unread:>=10", "added:7d", "status:ongoing", "downloaded:true", "bookmarked:true").forEach { rule ->
                AssistChip(
                    onClick = { query = "${query.trim()} $rule".trim() },
                    label = { Text(rule) },
                )
            }
        }
        ShelfSortSelector(
            selectedSort = selectedSort,
            sortAscending = sortAscending,
            onSelectSort = { sort, asc ->
                selectedSort = sort
                sortAscending = asc
            },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = name.isNotBlank() && query.isNotBlank() && !duplicate,
                onClick = {
                    onSave(
                        SmartShelf(
                            name = name.trim(),
                            query = query.trim(),
                            automatic = false,
                            sort = selectedSort,
                            sortAscending = sortAscending,
                        ),
                    )
                },
            ) {
                Text(stringResource(MR.strings.meowmi_shelf_tools_save))
            }
            TextButton(onClick = onCancel) { Text(stringResource(MR.strings.action_cancel)) }
            if (draft.name.isNotEmpty()) {
                TextButton(onClick = { confirmDelete = true }) {
                    Text(stringResource(MR.strings.action_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(MR.strings.meowmi_shelf_tools_delete)) },
            text = { Text(draft.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(onClick = { onSave(null) }) { Text(stringResource(MR.strings.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(MR.strings.action_cancel)) }
            },
        )
    }
}
