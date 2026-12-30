package app.tachimeowmi.ui.discover

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.MeowmiGroupLabel
import eu.kanade.presentation.components.MeowmiGroupSegment
import eu.kanade.presentation.components.TabContent
import eu.kanade.presentation.components.meowmiFilterChipColors
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceScreen
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.util.system.openInBrowser
import kotlinx.coroutines.launch
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen

internal fun discoverTab() = TabContent(titleRes = MR.strings.meowmi_discover_title) { padding, _ ->
    DiscoverContent(null, padding)
}

internal class RelatedWorksScreen(private val mangaId: Long) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        Scaffold(
            topBar = {
                AppBar(title = stringResource(MR.strings.meowmi_discover_related), navigateUp = navigator::pop)
            },
        ) { DiscoverContent(mangaId, it) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiscoverContent(seedId: Long?, padding: PaddingValues) {
    val viewModel = assistedMetroViewModel<DiscoverViewModel, DiscoverViewModel.Factory> { create(seedId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val navigator = LocalNavigator.currentOrThrow
    val actions = rememberCoroutineScope()
    val context = LocalContext.current
    val scope = state.scope
    val unavailable = when {
        scope == null && state.failed -> MR.strings.meowmi_discover_failed
        scope == null -> null
        scope.incognito -> MR.strings.meowmi_discover_private
        seedId != null && scope.seed == null -> MR.strings.meowmi_discover_unavailable
        scope.sources.isEmpty() -> MR.strings.meowmi_discover_no_sources
        else -> null
    }
    if (unavailable != null) {
        EmptyScreen(unavailable, Modifier.padding(padding))
        return
    }
    if (scope == null) {
        LoadingScreen()
        return
    }
    var picking by remember { mutableStateOf(false) }
    var editing by remember(scope) { mutableStateOf<SavedSearch?>(null) }
    var saved by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val seed = scope.seed
    val request = state.request
    val page = state.page
    val selections = state.selected
    val searches = state.settings.searches
    val showSaved = seed == null && (saved || request == null)
    fun run(next: DiscoveryRequest) {
        saved = false
        actions.launch { listState.scrollToItem(0) }
        viewModel.run(next)
    }

    LazyColumn(modifier = Modifier.fillMaxSize(), state = listState, contentPadding = padding) {
        item {
            val names = selections.mapNotNull { scope.sources[it]?.name }.joinToString(" · ")
            MeowmiGroupLabel(seed?.title ?: names) {
                TextButton(onClick = { picking = true }) {
                    Text(stringResource(MR.strings.meowmi_discover_selected, selections.size))
                }
            }
            FlowRow(
                modifier = Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (seed == null) {
                    for (feed in listOf(Feed.LATEST, Feed.POPULAR, Feed.PERSONAL)) {
                        FilterChip(
                            selected = !saved && request?.feed == feed,
                            onClick = { run(DiscoveryRequest(feed, selections)) },
                            enabled = selections.isNotEmpty(),
                            label = { Text(feed.label()) },
                            colors = meowmiFilterChipColors(),
                        )
                    }
                    FilterChip(
                        selected = showSaved,
                        onClick = { saved = true },
                        label = { Text(stringResource(MR.strings.meowmi_discover_saved_short)) },
                        colors = meowmiFilterChipColors(),
                    )
                } else {
                    TextButton(onClick = viewModel::findRelations) {
                        Text(stringResource(MR.strings.meowmi_discover_anilist))
                    }
                    TextButton(
                        onClick = { run(DiscoveryRequest(Feed.PERSONAL, selections)) },
                        enabled = selections.isNotEmpty(),
                    ) { Text(stringResource(MR.strings.meowmi_discover_similar)) }
                }
            }
            if (state.loading && !showSaved) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (state.failed) Message(stringResource(MR.strings.meowmi_discover_failed))
        }
        if (showSaved) {
            item {
                MeowmiGroupLabel(stringResource(MR.strings.meowmi_discover_saved)) {
                    TextButton(onClick = { editing = SavedSearch("", "", selections) }) {
                        Text(stringResource(MR.strings.meowmi_discover_new))
                    }
                }
            }
            grouped(searches) { search ->
                val count = search.sources.count { it in scope.sources }
                val label = if (count == 0) {
                    stringResource(MR.strings.meowmi_discover_unavailable)
                } else {
                    stringResource(MR.strings.meowmi_discover_selected, count)
                }
                ResultRow(
                    title = search.name,
                    detail = listOf(search.query, label).joinToString(" · "),
                    onClick = {
                        if (count == 0) {
                            editing = search
                        } else {
                            run(DiscoveryRequest(Feed.SEARCH, search.sources, search.query))
                        }
                    },
                ) {
                    TextButton(onClick = { editing = search }) { Text(stringResource(MR.strings.action_edit)) }
                }
            }
            if (searches.isEmpty()) {
                item { EmptyScreen(MR.strings.meowmi_discover_no_saved, Modifier.fillParentMaxHeight(0.4f)) }
            }
        }
        if (!showSaved && request != null) {
            item {
                val heading = when {
                    request.query.isNotBlank() -> request.query
                    seed != null -> stringResource(MR.strings.meowmi_discover_similar)
                    else -> request.feed.label()
                }
                MeowmiGroupLabel(heading) {
                    TextButton(onClick = { run(request) }, enabled = !state.loading) {
                        Text(stringResource(MR.strings.action_webview_refresh))
                    }
                }
                if (page != null && (page.unavailable > 0 || page.partialDetails)) {
                    Message(stringResource(MR.strings.meowmi_discover_partial))
                }
                if (page != null && page.items.isEmpty()) {
                    val empty = when {
                        page.unavailable == request.sources.size -> MR.strings.meowmi_discover_unavailable
                        request.feed == Feed.PERSONAL -> MR.strings.meowmi_discover_no_matches
                        else -> MR.strings.no_results_found
                    }
                    Message(stringResource(empty))
                }
            }
            grouped(page?.items.orEmpty()) { match ->
                val source = scope.sources.getValue(match.manga.source)
                val listing = when (request.feed) {
                    Feed.SEARCH -> request.query
                    Feed.LATEST -> GetRemoteManga.QUERY_LATEST
                    Feed.POPULAR, Feed.PERSONAL -> GetRemoteManga.QUERY_POPULAR
                }
                ResultRow(
                    title = match.manga.title,
                    detail = match.reason,
                    cover = match,
                    onClick = {
                        actions.launch {
                            val id = viewModel.open(match.manga) ?: return@launch
                            navigator.push(MangaScreen(id, true))
                        }
                    },
                ) {
                    TextButton(
                        modifier = Modifier.widthIn(max = 116.dp),
                        onClick = { navigator.push(BrowseSourceScreen(source.id, listing)) },
                    ) { Text(source.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        val relations = state.relations
        if (relations != null) {
            item {
                MeowmiGroupLabel(stringResource(MR.strings.meowmi_discover_provider))
                if (relations.isEmpty()) Message(stringResource(MR.strings.meowmi_discover_no_relations))
            }
            grouped(relations) { relation ->
                val target = when {
                    relation.animeId != null -> MR.strings.meowmi_discover_anime
                    relation.localId != null -> MR.strings.label_library
                    else -> MR.strings.action_search
                }
                ResultRow(
                    title = relation.title,
                    detail = relation.label() + " · " + stringResource(target),
                    onClick = {
                        when {
                            relation.localId != null -> navigator.push(MangaScreen(relation.localId))
                            relation.animeId != null -> context.openInBrowser(
                                "https://anilist.co/anime/${relation.animeId}",
                            )
                            selections.isEmpty() -> picking = true
                            else -> run(DiscoveryRequest(Feed.SEARCH, selections, relation.title))
                        }
                    },
                )
            }
        }
        if (seed != null && state.similar.isEmpty() && request == null && relations == null && !state.loading) {
            item { Message(stringResource(MR.strings.meowmi_discover_no_local)) }
        }
        if (state.similar.isNotEmpty()) {
            item { MeowmiGroupLabel(stringResource(MR.strings.label_library)) }
            grouped(state.similar) { match ->
                ResultRow(
                    title = match.manga.title,
                    detail = match.reason,
                    cover = match,
                    onClick = { navigator.push(MangaScreen(match.manga.id)) },
                )
            }
        }
    }
    if (picking || editing != null) {
        val original = editing?.takeIf { it.name.isNotEmpty() }
        DiscoverEditor(
            scope = scope,
            initial = editing,
            selected = selections,
            searches = searches,
            onDismiss = {
                picking = false
                editing = null
            },
            onSelect = viewModel::select,
            onEdit = { viewModel.edit(original, it) },
        )
    }
}

private fun <T> LazyListScope.grouped(items: List<T>, row: @Composable (T) -> Unit) {
    itemsIndexed(items) { index, item ->
        MeowmiGroupSegment(index == 0, index == items.lastIndex, Modifier.padding(horizontal = 16.dp)) {
            row(item)
        }
    }
}

@Composable
private fun ResultRow(
    title: String,
    detail: String,
    onClick: () -> Unit,
    cover: Match? = null,
    action: @Composable () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 56.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (cover != null) MangaCover.Book(cover.manga.asMangaCover(), Modifier.width(56.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        action()
    }
}

@Composable
private fun Message(text: String) {
    Text(
        text,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun Feed.label() = stringResource(
    when (this) {
        Feed.LATEST -> MR.strings.latest
        Feed.POPULAR -> MR.strings.popular
        Feed.PERSONAL -> MR.strings.meowmi_discover_personal
        Feed.SEARCH -> MR.strings.action_search
    },
)

@Composable
private fun Relation.label() = stringResource(
    when (type) {
        "PREQUEL" -> MR.strings.meowmi_discover_prequel
        "SEQUEL" -> MR.strings.meowmi_discover_sequel
        "SIDE_STORY" -> MR.strings.meowmi_discover_side
        "ADAPTATION" -> MR.strings.meowmi_discover_adaptation
        "PARENT" -> MR.strings.meowmi_discover_parent
        "RECOMMENDATION" -> MR.strings.meowmi_discover_recommended
        else -> MR.strings.meowmi_discover_related
    },
)

@Composable
private fun DiscoverEditor(
    scope: CatalogScope,
    initial: SavedSearch?,
    selected: Set<Long>,
    searches: List<SavedSearch>,
    onDismiss: () -> Unit,
    onSelect: (Set<Long>) -> Unit,
    onEdit: (SavedSearch?) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var query by remember(initial) { mutableStateOf(initial?.query.orEmpty()) }
    var chosen by remember(initial, scope.sources) {
        mutableStateOf((initial?.sources ?: selected).intersect(scope.sources.keys))
    }
    var deleting by remember { mutableStateOf(false) }
    val existing = !initial?.name.isNullOrEmpty()
    val duplicate = searches.any { it != initial && it.name.equals(name.trim(), ignoreCase = true) }
    val valid = !duplicate && scope.library.allowsTitle(query) && scope.library.allowsTitle(name)
    val title = when {
        deleting -> MR.strings.meowmi_discover_delete
        initial == null -> MR.strings.label_sources
        existing -> MR.strings.meowmi_discover_edit
        else -> MR.strings.meowmi_discover_new
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            if (deleting) {
                Text(name)
            } else {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (initial != null) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it.take(60) },
                            singleLine = true,
                            label = { Text(stringResource(MR.strings.name)) },
                            isError = duplicate,
                        )
                        if (duplicate) Text(stringResource(MR.strings.meowmi_discover_duplicate))
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it.take(180) },
                            singleLine = true,
                            label = { Text(stringResource(MR.strings.action_search)) },
                        )
                    }
                    Text(stringResource(MR.strings.meowmi_discover_limit, chosen.size, MAX_SOURCES))
                    for ((id, source) in scope.sources) {
                        val checked = id in chosen
                        val enabled = checked || chosen.size < MAX_SOURCES
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                                value = checked,
                                role = Role.Checkbox,
                                enabled = enabled,
                                onValueChange = { chosen = if (it) chosen + id else chosen - id },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                            Text(source.toString())
                        }
                    }
                    if (existing) {
                        TextButton(onClick = { deleting = true }) {
                            Text(stringResource(MR.strings.action_delete), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = deleting || (chosen.isNotEmpty() && (initial == null || valid)),
                onClick = {
                    when {
                        deleting -> onEdit(null)
                        initial == null -> onSelect(chosen)
                        else -> onEdit(SavedSearch(name.trim(), query.trim(), chosen))
                    }
                    onDismiss()
                },
            ) { Text(stringResource(if (deleting) MR.strings.action_delete else MR.strings.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}
