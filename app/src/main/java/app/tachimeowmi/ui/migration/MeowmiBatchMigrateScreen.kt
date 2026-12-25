package app.tachimeowmi.ui.migration

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.data.MeowmiMultiSourceRepository
import app.tachimeowmi.data.MeowmiSourceHealthTracker
import app.tachimeowmi.data.SourceHealthStatus
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import mihon.domain.manga.model.toDomainManga
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import mihon.icons.materialsymbols.rounded.Search
import mihon.icons.materialsymbols.rounded.SkipNext
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class MeowmiBatchMigrateScreen(val sourceId: Long) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = assistedMetroViewModel<MeowmiBatchMigrateViewModel, MeowmiBatchMigrateViewModel.Factory> {
            create(sourceId = sourceId)
        }
        val state by viewModel.state.collectAsStateWithLifecycle()

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(R.string.meowmi_browse_batch_migrate_title),
                    subtitle = if (!state.isLoading && state.entries.isNotEmpty()) {
                        stringResource(
                            R.string.meowmi_browse_batch_migrate_source_summary,
                            state.sourceName,
                            state.entries.size,
                        )
                    } else {
                        null
                    },
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
            bottomBar = {
                if (state.completedResult == null && state.entries.isNotEmpty()) {
                    MigrateBottomBar(
                        selectedCount = state.selectedCount,
                        isMigrating = state.isMigrating,
                        migrateProgress = state.migrateProgress,
                        isSearching = state.isSearching,
                        onClickMigrate = viewModel::migrateSelected,
                    )
                }
            },
        ) { contentPadding ->
            when {
                state.isLoading -> LoadingScreen(Modifier.padding(contentPadding))
                state.completedResult != null -> {
                    val result = state.completedResult!!
                    MigrationCompleteState(
                        migratedCount = result.migrated,
                        totalAttempted = result.attempted,
                        onClickDone = navigator::pop,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(contentPadding),
                    )
                }
                state.entries.isEmpty() -> {
                    EmptyScreen(
                        message = stringResource(R.string.meowmi_browse_batch_migrate_empty),
                        modifier = Modifier.padding(contentPadding),
                    )
                }
                else -> {
                    BatchMigrateContent(
                        state = state,
                        contentPadding = contentPadding,
                        onClickSearch = viewModel::autoSearch,
                        onToggleEntry = viewModel::toggleEntry,
                        onCycleMatch = viewModel::cycleMatch,
                    )
                }
            }
        }
    }
}

@Composable
private fun BatchMigrateContent(
    state: MeowmiBatchMigrateViewModel.State,
    contentPadding: PaddingValues,
    onClickSearch: () -> Unit,
    onToggleEntry: (Long) -> Unit,
    onCycleMatch: (Long) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header-controls") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(
                                    R.string.meowmi_browse_batch_migrate_matched_summary,
                                    state.matchedCount,
                                    state.selectedCount,
                                ),
                                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (state.healthySourceCount == 0) {
                                Text(
                                    text = stringResource(R.string.meowmi_browse_batch_migrate_no_sources),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MeowmiHealthColors.dead(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        FilledTonalButton(
                            onClick = onClickSearch,
                            enabled = !state.isSearching && !state.isMigrating && state.healthySourceCount > 0,
                        ) {
                            if (state.isSearching) {
                                CircularProgressIndicator(
                                    modifier = Modifier
                                        .padding(end = 6.dp)
                                        .size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                                val (done, total) = state.searchProgress ?: (0 to state.entries.size)
                                Text(
                                    text = stringResource(R.string.meowmi_browse_batch_migrate_searching, done, total),
                                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                                    maxLines = 1,
                                )
                            } else {
                                Icon(
                                    imageVector = MaterialSymbols.Rounded.Search,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(end = 6.dp)
                                        .size(18.dp),
                                )
                                Text(
                                    text = stringResource(
                                        if (state.hasSearched) {
                                            R.string.meowmi_browse_batch_migrate_retry
                                        } else {
                                            R.string.meowmi_browse_batch_migrate_auto_search
                                        },
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    if (state.isSearching) {
                        val (done, total) = state.searchProgress ?: (0 to 1)
                        val fraction = if (total > 0) done.toFloat() / total.toFloat() else 0f
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        items(
            items = state.entries,
            key = { it.manga.id },
        ) { entry ->
            BatchMigrateEntryCard(
                entry = entry,
                enabled = !state.isMigrating,
                onToggleSelected = { onToggleEntry(entry.manga.id) },
                onCycleMatch = { onCycleMatch(entry.manga.id) },
            )
        }
    }
}

@Composable
private fun BatchMigrateEntryCard(
    entry: MeowmiBatchMigrateViewModel.Entry,
    enabled: Boolean,
    onToggleSelected: () -> Unit,
    onCycleMatch: () -> Unit,
) {
    val activeMatch = entry.selectedMatch
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = entry.isSelected && activeMatch != null,
                    enabled = enabled && activeMatch != null,
                    onCheckedChange = { onToggleSelected() },
                )

                // Old source title
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MangaCover.Book(
                        data = entry.manga,
                        modifier = Modifier.width(42.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = entry.manga.title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(
                                R.string.meowmi_browse_batch_migrate_chapters,
                                entry.oldChapterCount,
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Icon(
                    imageVector = MaterialSymbols.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )

                // Candidate match
                Box(modifier = Modifier.weight(1f)) {
                    when {
                        entry.isSearching -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            }
                        }
                        activeMatch == null -> {
                            Text(
                                text = stringResource(R.string.meowmi_browse_batch_migrate_no_match),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        else -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                MangaCover.Book(
                                    data = activeMatch.sManga.thumbnail_url,
                                    modifier = Modifier.width(42.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = activeMatch.sManga.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = activeMatch.sourceName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val countLabel = if (activeMatch.chapterCount != null) {
                                        stringResource(
                                            R.string.meowmi_browse_batch_migrate_chapters_compare,
                                            activeMatch.chapterCount,
                                            entry.oldChapterCount,
                                        )
                                    } else {
                                        null
                                    }
                                    if (countLabel != null) {
                                        Text(
                                            text = countLabel,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFeatureSettings = "tnum",
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (entry.matches.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onCycleMatch,
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.meowmi_browse_batch_migrate_match_index,
                                entry.selectedMatchIndex + 1,
                                entry.matches.size,
                            ),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = MaterialSymbols.Rounded.SkipNext,
                            contentDescription = stringResource(R.string.meowmi_browse_batch_migrate_next_match),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MigrateBottomBar(
    selectedCount: Int,
    isMigrating: Boolean,
    migrateProgress: Pair<Int, Int>?,
    isSearching: Boolean,
    onClickMigrate: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Button(
                    onClick = onClickMigrate,
                    enabled = selectedCount > 0 && !isMigrating && !isSearching,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isMigrating) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        val (done, total) = migrateProgress ?: (0 to selectedCount)
                        Text(
                            text = stringResource(R.string.meowmi_browse_batch_migrate_migrating, done, total),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.meowmi_browse_batch_migrate_selected, selectedCount),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MigrationCompleteState(
    migratedCount: Int,
    totalAttempted: Int,
    onClickDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .background(
                    color = MeowmiHealthColors.healthy().copy(alpha = 0.14f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Check,
                contentDescription = null,
                tint = MeowmiHealthColors.healthy(),
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.meowmi_browse_batch_migrate_done_title),
            style = MaterialTheme.typography.headlineSmall,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(
                R.string.meowmi_browse_batch_migrate_done_count,
                migratedCount,
                totalAttempted,
            ),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = onClickDone) {
            Text(text = stringResource(R.string.meowmi_browse_batch_migrate_done_action))
        }
    }
}

@AssistedInject
class MeowmiBatchMigrateViewModel(
    @Assisted val sourceId: Long,
    private val getFavorites: GetFavorites,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val networkToLocalManga: NetworkToLocalManga,
    private val sourceManager: SourceManager,
    private val healthTracker: MeowmiSourceHealthTracker,
    private val multiSourceRepository: MeowmiMultiSourceRepository,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(sourceId: Long): MeowmiBatchMigrateViewModel
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            loadInitial()
        }
    }

    private suspend fun loadInitial() {
        val oldSource = sourceManager.getOrStub(sourceId)
        val favorites = getFavorites.subscribe(sourceId).first()
        val entries = favorites.map { manga ->
            val count = getChaptersByMangaId.await(manga.id).size
            Entry(
                manga = manga,
                oldChapterCount = count,
            )
        }
        val healthySources = getHealthyTargetSources(oldSource.lang)
        _state.update {
            it.copy(
                isLoading = false,
                sourceName = oldSource.name,
                entries = entries,
                healthySourceCount = healthySources.size,
            )
        }
    }

    private suspend fun getHealthyTargetSources(preferredLang: String): List<HttpSource> {
        val allOnline = sourceManager.getOnlineSources().filter { source ->
            source.id != sourceId && healthTracker.getHealth(source.id)?.status != SourceHealthStatus.DEAD
        }
        return allOnline
            .sortedWith(
                compareBy<HttpSource>(
                    {
                        when (healthTracker.getHealth(it.id)?.status) {
                            SourceHealthStatus.HEALTHY -> 0
                            null -> 1
                            SourceHealthStatus.THROTTLED -> 2
                            SourceHealthStatus.CLOUDFLARE -> 3
                            SourceHealthStatus.DEAD -> 4
                        }
                    },
                    { if (preferredLang.isNotEmpty() && it.lang == preferredLang) 0 else 1 },
                    { if (it.lang == "en") 0 else 1 },
                    { it.name.lowercase(Locale.ROOT) },
                ),
            )
            .take(MAX_TARGET_SOURCES)
    }

    fun autoSearch() {
        val current = _state.value
        if (current.isSearching || current.isMigrating || current.entries.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            val oldSource = sourceManager.getOrStub(sourceId)
            val targetSources = getHealthyTargetSources(oldSource.lang)
            val total = current.entries.size
            if (targetSources.isEmpty()) {
                _state.update { it.copy(healthySourceCount = 0) }
                return@launch
            }

            _state.update {
                it.copy(
                    isSearching = true,
                    hasSearched = true,
                    healthySourceCount = targetSources.size,
                    searchProgress = 0 to total,
                    entries = it.entries.map { entry -> entry.copy(isSearching = true) },
                )
            }

            val semaphore = Semaphore(SEARCH_MAX_CONCURRENCY)
            val completed = AtomicInteger(0)

            try {
                coroutineScope {
                    current.entries.map { entry ->
                        async {
                            val matches = searchMatchesForManga(entry.manga, targetSources, semaphore)
                            val done = completed.incrementAndGet()
                            _state.update { s ->
                                s.copy(
                                    searchProgress = done to total,
                                    entries = s.entries.map { existing ->
                                        if (existing.manga.id == entry.manga.id) {
                                            existing.copy(
                                                matches = matches,
                                                selectedMatchIndex = 0,
                                                isSelected = matches.isNotEmpty(),
                                                isSearching = false,
                                            )
                                        } else {
                                            existing
                                        }
                                    },
                                )
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                _state.update {
                    it.copy(
                        isSearching = false,
                        searchProgress = null,
                        entries = it.entries.map { entry -> entry.copy(isSearching = false) },
                    )
                }
            }
        }
    }

    private suspend fun searchMatchesForManga(
        manga: Manga,
        targetSources: List<HttpSource>,
        semaphore: Semaphore,
    ): List<MatchCandidate> = coroutineScope {
        val rawCandidates = targetSources.map { source ->
            async {
                semaphore.withPermit {
                    try {
                        val page = withTimeout(SOURCE_SEARCH_TIMEOUT_MS) {
                            source.getSearchManga(1, manga.title, source.getFilterList())
                        }
                        val best = page.mangas
                            .map { it to scoreTitleMatch(manga.title, it.title) }
                            .filter { (_, score) -> score > 0 }
                            .maxByOrNull { (_, score) -> score }
                            ?: return@withPermit null

                        val (sManga, score) = best
                        val chapterCount = try {
                            withTimeout(SOURCE_SEARCH_TIMEOUT_MS) {
                                source.getMangaUpdate(
                                    manga = sManga,
                                    chapters = emptyList(),
                                    fetchDetails = false,
                                    fetchChapters = true,
                                ).chapters.size
                            }
                        } catch (e: CancellationException) {
                            if (e is TimeoutCancellationException) null else throw e
                        } catch (_: Throwable) {
                            null
                        }

                        MatchCandidate(
                            sourceId = source.id,
                            sourceName = source.name,
                            sManga = sManga,
                            chapterCount = chapterCount,
                            matchScore = score,
                        )
                    } catch (e: CancellationException) {
                        if (e is TimeoutCancellationException) null else throw e
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull()

        rawCandidates.sortedWith(
            compareByDescending<MatchCandidate> { it.matchScore }
                .thenByDescending { it.chapterCount ?: -1 },
        )
    }

    fun toggleEntry(mangaId: Long) {
        _state.update { s ->
            s.copy(
                entries = s.entries.map { entry ->
                    if (entry.manga.id == mangaId && entry.selectedMatch != null) {
                        entry.copy(isSelected = !entry.isSelected)
                    } else {
                        entry
                    }
                },
            )
        }
    }

    fun cycleMatch(mangaId: Long) {
        _state.update { s ->
            s.copy(
                entries = s.entries.map { entry ->
                    if (entry.manga.id == mangaId && entry.matches.size > 1) {
                        entry.copy(selectedMatchIndex = (entry.selectedMatchIndex + 1) % entry.matches.size)
                    } else {
                        entry
                    }
                },
            )
        }
    }

    fun migrateSelected() {
        val current = _state.value
        if (current.isMigrating || current.isSearching) return
        val targets = current.entries.filter { it.isSelected && it.selectedMatch != null }
        if (targets.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(
                    isMigrating = true,
                    migrateProgress = 0 to targets.size,
                )
            }
            var migrated = 0
            try {
                targets.forEachIndexed { index, entry ->
                    val candidate = entry.selectedMatch ?: return@forEachIndexed
                    try {
                        val newLocal = networkToLocalManga(candidate.sManga.toDomainManga(candidate.sourceId))
                        if (newLocal.id != entry.manga.id) {
                            val work = multiSourceRepository.linkSource(
                                primaryMangaId = entry.manga.id,
                                secondaryMangaId = newLocal.id,
                                secondarySourceId = candidate.sourceId,
                            )
                            val newOrder = listOf(newLocal.id) + work.sources
                                .sortedBy { it.priority }
                                .map { it.mangaId }
                                .filterNot { it == newLocal.id }
                            multiSourceRepository.reorderSources(work.workId, newOrder)
                            migrated++
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Continue migrating remaining entries
                    } finally {
                        _state.update { it.copy(migrateProgress = (index + 1) to targets.size) }
                    }
                }
            } finally {
                _state.update {
                    it.copy(
                        isMigrating = false,
                        migrateProgress = null,
                        completedResult = CompletedResult(
                            migrated = migrated,
                            attempted = targets.size,
                        ),
                    )
                }
            }
        }
    }

    data class MatchCandidate(
        val sourceId: Long,
        val sourceName: String,
        val sManga: SManga,
        val chapterCount: Int?,
        val matchScore: Int,
    )

    @Immutable
    data class Entry(
        val manga: Manga,
        val oldChapterCount: Int,
        val matches: List<MatchCandidate> = emptyList(),
        val selectedMatchIndex: Int = 0,
        val isSelected: Boolean = false,
        val isSearching: Boolean = false,
    ) {
        val selectedMatch: MatchCandidate?
            get() = matches.getOrNull(selectedMatchIndex)
    }

    data class CompletedResult(
        val migrated: Int,
        val attempted: Int,
    )

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val sourceName: String = "",
        val entries: List<Entry> = emptyList(),
        val healthySourceCount: Int = 0,
        val isSearching: Boolean = false,
        val hasSearched: Boolean = false,
        val searchProgress: Pair<Int, Int>? = null,
        val isMigrating: Boolean = false,
        val migrateProgress: Pair<Int, Int>? = null,
        val completedResult: CompletedResult? = null,
    ) {
        val matchedCount: Int = entries.count { it.matches.isNotEmpty() }
        val selectedCount: Int = entries.count { it.isSelected && it.selectedMatch != null }
    }

    companion object {
        private const val SEARCH_MAX_CONCURRENCY = 3
        private const val SOURCE_SEARCH_TIMEOUT_MS = 10_000L
        private const val MAX_TARGET_SOURCES = 8

        private fun normalizeTitle(raw: String): String {
            return raw.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        private fun scoreTitleMatch(query: String, candidate: String): Int {
            val q = normalizeTitle(query)
            val c = normalizeTitle(candidate)
            if (q.isEmpty() || c.isEmpty()) return 0
            if (q == c) return 100
            if (c.startsWith(q) || q.startsWith(c)) return 80
            if (c.contains(q) || q.contains(c)) return 65

            val qWords = q.split(" ").filter { it.length > 1 }.toSet()
            val cWords = c.split(" ").filter { it.length > 1 }.toSet()
            if (qWords.isEmpty() || cWords.isEmpty()) return 0
            val overlap = qWords.intersect(cWords).size
            val ratio = overlap.toDouble() / qWords.size.toDouble()
            return if (ratio >= 0.5) (ratio * 50).toInt() else 0
        }
    }
}
