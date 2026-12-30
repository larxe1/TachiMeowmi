package eu.kanade.presentation.browse

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import eu.kanade.presentation.browse.components.GlobalSearchCardRow
import eu.kanade.presentation.browse.components.GlobalSearchOtherSourcesDrawer
import eu.kanade.presentation.browse.components.GlobalSearchProgressRow
import eu.kanade.presentation.browse.components.GlobalSearchResultItem
import eu.kanade.presentation.browse.components.GlobalSearchToolbar
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.SearchItemResult
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.SearchViewModel
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.SourceFilter
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.partitionGlobalSearchItems
import eu.kanade.tachiyomi.util.system.LocaleHelper
import tachiyomi.domain.manga.model.Manga
import tachiyomi.presentation.core.components.material.Scaffold

@Composable
fun GlobalSearchScreen(
    state: SearchViewModel.State,
    navigateUp: () -> Unit,
    onChangeSearchQuery: (String?) -> Unit,
    onSearch: (String) -> Unit,
    onChangeSearchFilter: (SourceFilter) -> Unit,
    onToggleResults: () -> Unit,
    getManga: @Composable (Manga) -> State<Manga>,
    onClickSource: (Source) -> Unit,
    onClickItem: (Manga) -> Unit,
    onLongClickItem: (Manga) -> Unit,
) {
    Scaffold(
        topBar = { scrollBehavior ->
            GlobalSearchToolbar(
                searchQuery = state.searchQuery,
                progress = state.progress,
                total = state.total,
                navigateUp = navigateUp,
                onChangeSearchQuery = onChangeSearchQuery,
                onSearch = onSearch,
                hideSourceFilter = false,
                sourceFilter = state.sourceFilter,
                onChangeSearchFilter = onChangeSearchFilter,
                onlyShowHasResults = state.onlyShowHasResults,
                onToggleResults = onToggleResults,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        GlobalSearchContent(
            items = state.items,
            contentPadding = paddingValues,
            getManga = getManga,
            onClickSource = onClickSource,
            onClickItem = onClickItem,
            onLongClickItem = onLongClickItem,
            onlyShowHasResults = state.onlyShowHasResults,
            searchQuery = state.searchQuery,
        )
    }
}

@Composable
internal fun GlobalSearchContent(
    items: Map<Source, SearchItemResult>,
    contentPadding: PaddingValues,
    getManga: @Composable (Manga) -> State<Manga>,
    onClickSource: (Source) -> Unit,
    onClickItem: (Manga) -> Unit,
    onLongClickItem: (Manga) -> Unit,
    fromSourceId: Long? = null,
    onlyShowHasResults: Boolean = false,
    searchQuery: String? = null,
) {
    val partition = remember(items) { partitionGlobalSearchItems(items) }
    var userExpandedOverride by remember(searchQuery) { mutableStateOf<Boolean?>(null) }
    val drawerExpanded = userExpandedOverride ?: partition.shouldAutoExpandOtherDrawer

    LazyColumn(
        contentPadding = contentPadding,
    ) {
        partition.matched.forEach { (source, result) ->
            item(key = source.id) {
                GlobalSearchResultItem(
                    title = fromSourceId?.let {
                        "▶ ${source.name}".takeIf { source.id == fromSourceId }
                    } ?: source.name,
                    subtitle = "${LocaleHelper.getLocalizedDisplayName(source.lang)} · ${result.result.size}",
                    onClick = { onClickSource(source) },
                    modifier = Modifier.animateItem(),
                ) {
                    GlobalSearchCardRow(
                        titles = result.result,
                        getManga = getManga,
                        onClick = onClickItem,
                        onLongClick = onLongClickItem,
                    )
                }
            }
        }

        if (partition.loadingCount > 0) {
            item(key = "global_search_progress") {
                GlobalSearchProgressRow(
                    completed = partition.completedCount,
                    total = partition.totalCount,
                    modifier = Modifier.animateItem(),
                )
            }
        }

        if (!onlyShowHasResults && partition.otherSourcesCount > 0) {
            item(key = "global_search_other_sources") {
                GlobalSearchOtherSourcesDrawer(
                    errors = partition.errors,
                    empty = partition.empty,
                    expanded = drawerExpanded,
                    onToggleExpanded = {
                        userExpandedOverride = !drawerExpanded
                    },
                    onClickSource = onClickSource,
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}
