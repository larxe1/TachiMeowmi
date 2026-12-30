package eu.kanade.tachiyomi.ui.library

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastFilter
import androidx.compose.ui.util.fastMap
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.chapters.MeowmiChapterFolder
import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.data.MeowmiReviewScoreFetcher
import app.tachimeowmi.data.MeowmiSampleDataManager
import app.tachimeowmi.data.MeowmiShelfRepository
import app.tachimeowmi.data.MeowmiTagFetcher
import app.tachimeowmi.data.MeowmiVaultController
import app.tachimeowmi.data.MeowmiVaultVisibility
import app.tachimeowmi.data.ReviewScoreFetchProgress
import app.tachimeowmi.data.ShelfCategoryMeta
import app.tachimeowmi.data.ShelfKind
import app.tachimeowmi.data.TrackerTagEntry
import app.tachimeowmi.sync.MeowmiCloudSyncManager
import app.tachimeowmi.sync.SyncPhase
import app.tachimeowmi.ui.home.ContinueReadingItem
import app.tachimeowmi.ui.home.QuickPreviewData
import app.tachimeowmi.ui.home.ShelfFilterItem
import app.tachimeowmi.ui.home.SmartShelf
import app.tachimeowmi.ui.home.SmartShelfPreferences
import app.tachimeowmi.ui.home.SmartShelfSettings
import app.tachimeowmi.ui.home.SmartShelfSort
import app.tachimeowmi.ui.home.TagCountItem
import app.tachimeowmi.ui.home.TagEnrichmentProgress
import app.tachimeowmi.ui.home.TagFilterMode
import app.tachimeowmi.ui.home.TagFilterState
import app.tachimeowmi.ui.home.VaultCategoryItem
import app.tachimeowmi.ui.home.aggregateTagCounts
import app.tachimeowmi.ui.home.matchesTagFilter
import app.tachimeowmi.ui.home.mergeTags
import app.tachimeowmi.ui.home.smartShelfPredicate
import app.tachimeowmi.ui.home.sortSmartShelfItems
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.core.preference.PreferenceMutableState
import eu.kanade.core.preference.asState
import eu.kanade.core.util.fastFilterNot
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.interactor.SetReadStatus
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.presentation.library.components.ContinueReadingBanner
import eu.kanade.presentation.library.components.LibraryToolbarTitle
import eu.kanade.presentation.library.components.formatReviewScoreBadge
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.chapter.getNextUnread
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mihon.core.common.utils.mutate
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.util.lang.SubscriberGate
import tachiyomi.core.common.util.lang.compareToWithCollator
import tachiyomi.core.common.util.lang.pausedWhileUnsubscribed
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetBookmarkedChaptersByMangaId
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.library.model.LibrarySort
import tachiyomi.domain.library.model.sort
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.model.applyFilter
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracksPerManga
import tachiyomi.domain.track.model.Track
import tachiyomi.source.local.isLocal
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class LibraryViewModel(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val getLibraryManga: GetLibraryManga,
    private val getCategories: GetCategories,
    private val getTracksPerManga: GetTracksPerManga,
    private val getHistory: GetHistory,
    private val getNextChapters: GetNextChapters,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getBookmarkedChaptersByMangaId: GetBookmarkedChaptersByMangaId,
    private val setReadStatus: SetReadStatus,
    private val updateManga: UpdateManga,
    private val setMangaCategories: SetMangaCategories,
    private val preferences: BasePreferences,
    private val libraryPreferences: LibraryPreferences,
    private val coverCache: CoverCache,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadCache: DownloadCache,
    private val trackerManager: TrackerManager,
    private val meowmiShelfRepository: MeowmiShelfRepository,
    private val meowmiVaultController: MeowmiVaultController,
    private val sampleDataManager: MeowmiSampleDataManager,
    private val chapterFolder: MeowmiChapterFolder,
    private val smartShelfPreferences: SmartShelfPreferences,
    private val tagFetcher: MeowmiTagFetcher,
    private val reviewScoreFetcher: MeowmiReviewScoreFetcher,
    private val cloudSyncManager: MeowmiCloudSyncManager,
) : ViewModel() {

    init {
        viewModelScope.launch {
            meowmiShelfRepository.ensureDefaultShelvesExist()
            sampleDataManager.seedIfEmptyAndNotDismissed()
        }
        viewModelScope.launch(Dispatchers.IO) {
            val saved = preferences.context
                .getSharedPreferences(CONTINUE_BANNER_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_DISMISSED_BANNER, null)
            dismissedBannerKey.value = saved
        }
    }

    private val subscriberGate = SubscriberGate()

    private val searchQuery = MutableStateFlow<String?>(null)
    private val activeShelf = MutableStateFlow<SmartShelf?>(null)
    private val tagFilterState = MutableStateFlow(TagFilterState())
    private val tagEnrichmentProgress = MutableStateFlow(TagEnrichmentProgress())
    private val reviewScoreFetchProgress = MutableStateFlow(ReviewScoreFetchProgress())
    private val quickPreviewState = MutableStateFlow<QuickPreviewData?>(null)
    private val dismissedBannerKey = MutableStateFlow<String?>(null)
    private val manualSyncInFlight = AtomicBoolean(false)
    private var tagFetchJob: Job? = null
    private var reviewScoreFetchJob: Job? = null
    private var quickPreviewJob: Job? = null
    val shelfSettings = smartShelfPreferences.state

    private val homeHoverPreviewFlow = libraryPreferences.homeHoverPreview().changes()

    private val isCloudSyncing: Flow<Boolean> = cloudSyncManager.state
        .map { it.phase == SyncPhase.SYNCING }
        .distinctUntilChanged()

    private val selection = MutableStateFlow(emptySet</* Manga */ Long>())

    private val dialog = MutableStateFlow<Dialog?>(null)

    private val activeCategoryIndex = MutableStateFlow(libraryPreferences.lastUsedCategory.get())

    private val displayPreferences = combine(
        libraryPreferences.categoryTabs.changes(),
        libraryPreferences.categoryNumberOfItems.changes(),
        libraryPreferences.showContinueReadingButton.changes(),
        ::DisplayPreferences,
    )

    private val hasActiveFilters = combine(
        getLibraryItemPreferencesFlow(),
        getTrackingFiltersFlow(),
    ) { prefs, trackFilters ->
        listOf(
            prefs.filterDownloaded,
            prefs.filterUnread,
            prefs.filterStarted,
            prefs.filterBookmarked,
            prefs.filterCompleted,
            prefs.filterIntervalCustom,
            *trackFilters.values.toTypedArray(),
        )
            .any { it != TriState.DISABLED }
    }
        .distinctUntilChanged()

    // Tracks are only used by tracker filters and the tracker score sort, and loading every track is slow on
    // large libraries
    private val tracks = combine(getCategories.subscribe(), getTrackingFiltersFlow()) { categories, trackingFilters ->
        trackingFilters.values.any { it != TriState.DISABLED } ||
            categories.any { it.sort.type == LibrarySort.Type.TrackerMean }
    }
        .distinctUntilChanged()
        .flatMapLatest { needsTracks -> if (needsTracks) getTracksPerManga.subscribe() else flowOf(emptyMap()) }

    private val auxInputs = combine(
        combine(tracks, getTrackingFiltersFlow(), ::Pair),
        getLibraryItemPreferencesFlow(),
        meowmiShelfRepository.shelfMetaFlow,
        meowmiVaultController.isUnlocked,
        combine(
            getHistory.subscribe(""),
            tagFetcher.observeAllTags(),
            tagFilterState,
            reviewScoreFetcher.scoresState,
        ) { history, trackerTags, tagFilter, reviewScores ->
            ExtraAuxInputs(history, trackerTags, tagFilter, reviewScores)
        },
    ) { tracksAndFilters, itemPreferences, shelfMeta, isVaultUnlocked, extra ->
        LibraryAuxInputs(
            tracksAndFilters = tracksAndFilters,
            itemPreferences = itemPreferences,
            shelfMeta = shelfMeta,
            isVaultUnlocked = isVaultUnlocked,
            history = extra.history,
            trackerTagsMap = extra.trackerTags,
            tagFilter = extra.tagFilter,
            reviewScoresMap = extra.reviewScores,
        )
    }

    // Shared separately so search, selection and dialog changes still reach [state] before the
    // first query result
    private val library = combine(
        searchQuery.debounce(0.25.seconds),
        getCategories.subscribe(),
        getFavoritesFlow(),
        auxInputs,
        activeShelf,
    ) { searchQuery, categories, favorites, aux, requestedShelf ->
        val (tracksMap, trackingFilters) = aux.tracksAndFilters
        val itemPreferences = aux.itemPreferences
        val allHiddenCategoryIds = MeowmiVaultVisibility.vaultCategoryIds(aux.shelfMeta.values)
        // Locked: Vault categories and their titles stay off Home. Unlocked: everything is shown together.
        val categoryIdsToHide = MeowmiVaultVisibility.categoryIdsToHide(allHiddenCategoryIds, aux.isVaultUnlocked)

        val visibleFavorites = MeowmiVaultVisibility.visibleItems(favorites, categoryIdsToHide) { item ->
            item.libraryManga.categories
        }
        val visibleCategories = MeowmiVaultVisibility.visibleItems(categories, categoryIdsToHide) { category ->
            listOf(category.id)
        }

        val showSystemCategory = visibleFavorites.any { it.libraryManga.categories.contains(0) }
        val shelf = requestedShelf.takeUnless { aux.isVaultUnlocked }
        val search = searchQuery?.takeIf { it.isNotBlank() }?.let { smartShelfPredicate(it) }
        val rule = shelf?.let { smartShelfPredicate(it.query) }
        val trackerTagsMap = aux.trackerTagsMap
        val tagFilter = aux.tagFilter
        val availableTags = aggregateTagCounts(visibleFavorites, trackerTagsMap)
        val visibleTagFetchTargets = visibleFavorites.map { item ->
            TagFetchTarget(
                mangaId = item.id,
                title = item.libraryManga.manga.title,
                categories = item.libraryManga.categories,
            )
        }
        val filteredFavorites = visibleFavorites.applyFilters(tracksMap, trackingFilters, itemPreferences)
            .let { items ->
                if (!tagFilter.isActive) {
                    items
                } else {
                    items.filter { item ->
                        matchesTagFilter(
                            sourceGenres = item.libraryManga.manga.genre,
                            trackerTags = trackerTagsMap[item.id]?.tags,
                            filter = tagFilter,
                        )
                    }
                }
            }
            .let { items ->
                if (search == null) {
                    items
                } else {
                    items.filter { item ->
                        search(item.withMergedGenres(trackerTagsMap[item.id]?.tags))
                    }
                }
            }
            .let { items ->
                if (rule == null) {
                    items
                } else {
                    items.filter { item ->
                        rule(item.withMergedGenres(trackerTagsMap[item.id]?.tags))
                    }
                }
            }

        val visibleFavoritesById = visibleFavorites.associateBy { it.id }
        val seenHistoryMangaIds = mutableSetOf<Long>()
        val continueReading = buildList {
            for (entry in aux.history) {
                if (size >= MAX_CONTINUE_READING_ITEMS) break
                if (!seenHistoryMangaIds.add(entry.mangaId)) continue
                val item = visibleFavoritesById[entry.mangaId] ?: continue
                val libManga = item.libraryManga
                val progressPercent = if (libManga.totalChapters > 0) {
                    ((libManga.readCount.toFloat() / libManga.totalChapters) * 100f)
                        .toInt()
                        .coerceIn(0, 100)
                } else {
                    0
                }
                add(
                    ContinueReadingItem(
                        mangaId = entry.mangaId,
                        chapterId = entry.chapterId,
                        title = entry.title,
                        chapterNumber = entry.chapterNumber,
                        progressPercent = progressPercent,
                        isDownloaded = item.downloadCount > 0 || item.isLocal,
                        coverData = entry.coverData,
                    ),
                )
            }
        }

        val bannerFromHistory = aux.history.firstOrNull { entry -> entry.mangaId in visibleFavoritesById }
        val bannerFromLibrary = visibleFavorites
            .filter { it.libraryManga.lastRead != null }
            .maxByOrNull { it.libraryManga.lastRead!!.toEpochMilliseconds() }
        val historyReadMs = bannerFromHistory?.readAt?.toEpochMilliseconds() ?: Long.MIN_VALUE
        val libraryReadMs = bannerFromLibrary?.libraryManga?.lastRead?.toEpochMilliseconds() ?: Long.MIN_VALUE
        val continueReadingBanner = when {
            bannerFromHistory != null && historyReadMs >= libraryReadMs -> {
                val chapter = withContext(Dispatchers.IO) {
                    try {
                        getChaptersByMangaId.await(bannerFromHistory.mangaId)
                            .firstOrNull { it.id == bannerFromHistory.chapterId }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                ContinueReadingBanner(
                    dismissKey = "${bannerFromHistory.mangaId}:${bannerFromHistory.chapterId}:$historyReadMs",
                    mangaId = bannerFromHistory.mangaId,
                    chapterId = bannerFromHistory.chapterId,
                    title = bannerFromHistory.title,
                    chapterNumber = bannerFromHistory.chapterNumber,
                    lastPageRead = chapter?.lastPageRead ?: 0,
                    coverData = bannerFromHistory.coverData,
                )
            }
            bannerFromLibrary != null -> {
                val libManga = bannerFromLibrary.libraryManga
                val chapters = withContext(Dispatchers.IO) {
                    try {
                        getChaptersByMangaId.await(libManga.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                val historyByChapter = withContext(Dispatchers.IO) {
                    try {
                        getHistory.await(libManga.id)
                            .associate { it.chapterId to (it.readAt?.toEpochMilliseconds() ?: Long.MIN_VALUE) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyMap()
                    }
                }
                val targetChapter = chapters
                    .filter { it.lastPageRead > 0 }
                    .maxWithOrNull(
                        compareBy<Chapter>(
                            { historyByChapter[it.id] ?: Long.MIN_VALUE },
                            { it.dateFetch.toEpochMilliseconds() },
                            { it.chapterNumber },
                        ),
                    )
                    ?: chapters.getNextUnread(libManga.manga, downloadManager)
                ContinueReadingBanner(
                    dismissKey = "${libManga.id}:${targetChapter?.id ?: -1L}:$libraryReadMs",
                    mangaId = libManga.id,
                    chapterId = targetChapter?.id,
                    title = libManga.manga.title,
                    chapterNumber = targetChapter?.chapterNumber,
                    lastPageRead = targetChapter?.lastPageRead ?: 0,
                    coverData = libManga.manga.asMangaCover(),
                )
            }
            else -> null
        }

        val allCategoryCounts = mutableMapOf<Long, Int>()
        favorites.forEach { item ->
            item.libraryManga.categories.forEach { catId ->
                allCategoryCounts[catId] = (allCategoryCounts[catId] ?: 0) + 1
            }
        }

        val visibleCategoryCounts = mutableMapOf<Long, Int>()
        visibleFavorites.forEach { item ->
            item.libraryManga.categories.forEach { catId ->
                visibleCategoryCounts[catId] = (visibleCategoryCounts[catId] ?: 0) + 1
            }
        }

        val vaultCategories = if (aux.isVaultUnlocked) {
            categories
                .filterNot { it.isSystemCategory }
                .map { cat ->
                    VaultCategoryItem(
                        categoryId = cat.id,
                        name = cat.name,
                        isHiddenVault = cat.id in allHiddenCategoryIds,
                        count = allCategoryCounts[cat.id] ?: 0,
                    )
                }
        } else {
            emptyList()
        }

        val scoredFavorites = filteredFavorites.map { item ->
            val badge = formatReviewScoreBadge(aux.reviewScoresMap[item.id], shelf?.sort)
            val label = badge?.first
            val description = badge?.second
            if (label == item.badges.reviewScoreBadge && description == item.badges.reviewScoreDescription) {
                item
            } else {
                item.copy(
                    badges = item.badges.copy(
                        reviewScoreBadge = label,
                        reviewScoreDescription = description,
                    ),
                )
            }
        }

        val hasSampleManga = favorites.any { MeowmiSampleDataManager.isSampleManga(it.libraryManga.manga) }

        LibraryData(
            isInitialized = true,
            appliedSearch = searchQuery,
            activeShelf = shelf,
            showSystemCategory = showSystemCategory,
            categories = visibleCategories,
            favorites = scoredFavorites,
            tracksMap = tracksMap,
            loggedInTrackerIds = trackingFilters.keys,
            shelfMeta = aux.shelfMeta,
            visibleCategoryCounts = visibleCategoryCounts,
            continueReading = continueReading,
            continueReadingBanner = continueReadingBanner,
            isVaultUnlocked = aux.isVaultUnlocked,
            vaultCategoryIds = allHiddenCategoryIds,
            vaultCategories = vaultCategories,
            hasSampleManga = hasSampleManga,
            availableTags = availableTags,
            visibleTagFetchTargets = visibleTagFetchTargets,
            reviewScoresMap = aux.reviewScoresMap,
        )
    }
        .distinctUntilChanged()
        .map { data ->
            val shelf = data.activeShelf
            val sortedData = if (shelf != null) {
                val sortedShelfFavorites = if (shelf.sort == SmartShelfSort.LIBRARY_DEFAULT) {
                    val activeCatSort = data.categories
                        .getOrNull(activeCategoryIndex.value.coerceIn(0, (data.categories.size - 1).coerceAtLeast(0)))
                        ?.sort
                        ?: libraryPreferences.sortingMode.get()
                    sortItemsByLibrarySort(
                        items = data.favorites,
                        sort = activeCatSort,
                        trackMap = data.tracksMap,
                        loggedInTrackerIds = data.loggedInTrackerIds,
                    )
                } else {
                    sortSmartShelfItems(
                        items = data.favorites,
                        sort = shelf.sort,
                        ascending = shelf.sortAscending,
                        scoresByMangaId = data.reviewScoresMap,
                    )
                }
                data.copy(favorites = sortedShelfFavorites)
            } else {
                data
            }
            Library(
                data = sortedData,
                groupedFavorites = sortedData.favorites
                    .applyGrouping(sortedData.categories, sortedData.showSystemCategory)
                    .applySort(sortedData.favoritesById, sortedData.tracksMap, sortedData.loggedInTrackerIds),
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope + subscriberGate, SharingStarted.Eagerly, null)

    val state: StateFlow<State> = combine(
        library,
        combine(searchQuery, selection, dialog, ::Triple),
        combine(activeCategoryIndex, displayPreferences, hasActiveFilters, ::Triple),
        combine(tagFilterState, tagEnrichmentProgress, dismissedBannerKey, ::Triple),
        combine(
            isCloudSyncing,
            reviewScoreFetchProgress,
            homeHoverPreviewFlow,
            quickPreviewState,
        ) { sync, scoreProgress, hoverPreview, quickPreview ->
            UiExtraState(sync, scoreProgress, hoverPreview, quickPreview)
        },
    ) {
            library,
            (searchQuery, selection, dialog),
            (activeCategoryIndex, display, hasActiveFilters),
            (tagFilter, tagProgress, dismissedKey),
            extras,
        ->
        val reviewScoreCounts = computeReviewScoreCounts(
            targets = library?.data?.visibleTagFetchTargets.orEmpty(),
            scoresMap = library?.data?.reviewScoresMap.orEmpty(),
            nowMs = System.currentTimeMillis(),
        )
        val mergedReviewScoreProgress = extras.reviewScoreProgress.copy(
            scoredCount = reviewScoreCounts.scored,
            uncheckedCount = reviewScoreCounts.unchecked,
            unratedCount = reviewScoreCounts.unrated,
        )
        State(
            isLoading = library == null,
            searchQuery = searchQuery,
            selection = selection,
            hasActiveFilters = hasActiveFilters,
            showCategoryTabs = display.showCategoryTabs,
            showMangaCount = display.showMangaCount,
            showMangaContinueButton = display.showMangaContinueButton,
            dialog = dialog,
            libraryData = library?.data ?: LibraryData(),
            activeCategoryIndex = activeCategoryIndex,
            groupedFavorites = library?.groupedFavorites.orEmpty(),
            tagFilter = tagFilter,
            tagEnrichmentProgress = tagProgress,
            dismissedBannerKey = dismissedKey,
            isCloudSyncing = extras.isCloudSyncing,
            reviewScoreProgress = mergedReviewScoreProgress,
            scoredReviewScoreCount = reviewScoreCounts.scored,
            uncheckedReviewScoreCount = reviewScoreCounts.unchecked,
            unratedReviewScoreCount = reviewScoreCounts.unrated,
            homeHoverPreview = extras.homeHoverPreview,
            quickPreview = extras.quickPreview,
        )
    }
        .stateIn(viewModelScope + subscriberGate, subscriberGate.whileSubscribed(5.seconds), State())

    private data class ExtraAuxInputs(
        val history: List<HistoryWithRelations>,
        val trackerTags: Map<Long, TrackerTagEntry>,
        val tagFilter: TagFilterState,
        val reviewScores: Map<Long, MangaReviewScores>,
    )

    private data class UiExtraState(
        val isCloudSyncing: Boolean,
        val reviewScoreProgress: ReviewScoreFetchProgress,
        val homeHoverPreview: Boolean,
        val quickPreview: QuickPreviewData?,
    )

    private data class LibraryAuxInputs(
        val tracksAndFilters: Pair<Map<Long, List<Track>>, Map<Long, TriState>>,
        val itemPreferences: ItemPreferences,
        val shelfMeta: Map<Long, ShelfCategoryMeta>,
        val isVaultUnlocked: Boolean,
        val history: List<HistoryWithRelations>,
        val trackerTagsMap: Map<Long, TrackerTagEntry>,
        val tagFilter: TagFilterState,
        val reviewScoresMap: Map<Long, MangaReviewScores>,
    )

    private data class DisplayPreferences(
        val showCategoryTabs: Boolean,
        val showMangaCount: Boolean,
        val showMangaContinueButton: Boolean,
    )

    private data class Library(
        val data: LibraryData,
        val groupedFavorites: Map<Category, List</* LibraryItem */ Long>>,
    )

    private fun List<LibraryItem>.applyFilters(
        trackMap: Map<Long, List<Track>>,
        trackingFilter: Map<Long, TriState>,
        preferences: ItemPreferences,
    ): List<LibraryItem> {
        val downloadedOnly = preferences.globalFilterDownloaded
        val skipOutsideReleasePeriod = preferences.skipOutsideReleasePeriod
        val filterDownloaded = if (downloadedOnly) TriState.ENABLED_IS else preferences.filterDownloaded
        val filterUnread = preferences.filterUnread
        val filterStarted = preferences.filterStarted
        val filterBookmarked = preferences.filterBookmarked
        val filterCompleted = preferences.filterCompleted
        val filterIntervalCustom = preferences.filterIntervalCustom

        val isNotLoggedInAnyTrack = trackingFilter.isEmpty()

        val excludedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_NOT) it.key else null }
        val includedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_IS) it.key else null }
        val trackFiltersIsIgnored = includedTracks.isEmpty() && excludedTracks.isEmpty()

        val filterFnDownloaded: (LibraryItem) -> Boolean = {
            applyFilter(filterDownloaded) { it.isLocal || it.downloadCount > 0 }
        }

        val filterFnUnread: (LibraryItem) -> Boolean = {
            applyFilter(filterUnread) { it.libraryManga.unreadCount > 0 }
        }

        val filterFnStarted: (LibraryItem) -> Boolean = {
            applyFilter(filterStarted) { it.libraryManga.hasStarted }
        }

        val filterFnBookmarked: (LibraryItem) -> Boolean = {
            applyFilter(filterBookmarked) { it.libraryManga.hasBookmarks }
        }

        val filterFnCompleted: (LibraryItem) -> Boolean = {
            applyFilter(filterCompleted) { it.libraryManga.manga.status.toInt() == SManga.COMPLETED }
        }

        val filterFnIntervalCustom: (LibraryItem) -> Boolean = {
            if (skipOutsideReleasePeriod) {
                applyFilter(filterIntervalCustom) { it.libraryManga.manga.fetchInterval < 0 }
            } else {
                true
            }
        }

        val filterFnTracking: (LibraryItem) -> Boolean = tracking@{ item ->
            if (isNotLoggedInAnyTrack || trackFiltersIsIgnored) return@tracking true

            val mangaTracks = trackMap[item.id].orEmpty().map { it.trackerId }

            val isExcluded = excludedTracks.isNotEmpty() && mangaTracks.fastAny { it in excludedTracks }
            val isIncluded = includedTracks.isEmpty() || mangaTracks.fastAny { it in includedTracks }

            !isExcluded && isIncluded
        }

        return fastFilter {
            filterFnDownloaded(it) &&
                filterFnUnread(it) &&
                filterFnStarted(it) &&
                filterFnBookmarked(it) &&
                filterFnCompleted(it) &&
                filterFnIntervalCustom(it) &&
                filterFnTracking(it)
        }
    }

    private fun List<LibraryItem>.applyGrouping(
        categories: List<Category>,
        showSystemCategory: Boolean,
    ): Map<Category, List</* LibraryItem */ Long>> {
        val groupCache = mutableMapOf</* Category */ Long, MutableList</* LibraryItem */ Long>>()
        forEach { item ->
            item.libraryManga.categories.forEach { categoryId ->
                groupCache.getOrPut(categoryId) { mutableListOf() }.add(item.id)
            }
        }
        return categories.filter { showSystemCategory || !it.isSystemCategory }
            .associateWith { groupCache[it.id]?.toList().orEmpty() }
    }

    private fun sortItemsByLibrarySort(
        items: List<LibraryItem>,
        sort: LibrarySort,
        trackMap: Map<Long, List<Track>>,
        loggedInTrackerIds: Set<Long>,
    ): List<LibraryItem> {
        if (sort.type == LibrarySort.Type.Random) {
            val seed = libraryPreferences.randomSortSeed.get()
            return items.shuffled(Random(seed))
        }
        val sortAlphabetically: (LibraryItem, LibraryItem) -> Int = { manga1, manga2 ->
            manga1.libraryManga.manga.title.compareToWithCollator(manga2.libraryManga.manga.title)
        }
        val defaultTrackerScoreSortValue = -1.0
        val trackerScores by lazy {
            val trackerMap = trackerManager.getAll(loggedInTrackerIds).associateBy { e -> e.id }
            trackMap.mapValues { entry ->
                when {
                    entry.value.isEmpty() -> null
                    else ->
                        entry.value
                            .mapNotNull { trackerMap[it.trackerId]?.get10PointScore(it) }
                            .average()
                }
            }
        }
        val comparator = Comparator<LibraryItem> { manga1, manga2 ->
            when (sort.type) {
                LibrarySort.Type.Alphabetical -> sortAlphabetically(manga1, manga2)
                LibrarySort.Type.LastRead -> compareValues(manga1.libraryManga.lastRead, manga2.libraryManga.lastRead)
                LibrarySort.Type.LastUpdate -> {
                    compareValues(manga1.libraryManga.manga.lastUpdate, manga2.libraryManga.manga.lastUpdate)
                }
                LibrarySort.Type.UnreadCount -> when {
                    manga1.libraryManga.unreadCount == manga2.libraryManga.unreadCount -> 0
                    manga1.libraryManga.unreadCount == 0L -> if (sort.isAscending) 1 else -1
                    manga2.libraryManga.unreadCount == 0L -> if (sort.isAscending) -1 else 1
                    else -> manga1.libraryManga.unreadCount.compareTo(manga2.libraryManga.unreadCount)
                }
                LibrarySort.Type.TotalChapters -> {
                    manga1.libraryManga.totalChapters.compareTo(manga2.libraryManga.totalChapters)
                }
                LibrarySort.Type.LatestChapter -> {
                    compareValues(manga1.libraryManga.latestUpload, manga2.libraryManga.latestUpload)
                }
                LibrarySort.Type.ChapterFetchDate -> {
                    compareValues(manga1.libraryManga.chapterFetchedAt, manga2.libraryManga.chapterFetchedAt)
                }
                LibrarySort.Type.DateAdded -> {
                    compareValues(manga1.libraryManga.manga.favoriteAt, manga2.libraryManga.manga.favoriteAt)
                }
                LibrarySort.Type.TrackerMean -> {
                    val item1Score = trackerScores[manga1.id] ?: defaultTrackerScoreSortValue
                    val item2Score = trackerScores[manga2.id] ?: defaultTrackerScoreSortValue
                    item1Score.compareTo(item2Score)
                }
                LibrarySort.Type.Random -> 0
            }
        }
            .let { if (sort.isAscending) it else it.reversed() }
            .thenComparator(sortAlphabetically)
        return items.sortedWith(comparator)
    }

    private fun Map<Category, List</* LibraryItem */ Long>>.applySort(
        favoritesById: Map<Long, LibraryItem>,
        trackMap: Map<Long, List<Track>>,
        loggedInTrackerIds: Set<Long>,
    ): Map<Category, List</* LibraryItem */ Long>> {
        return mapValues { (key, value) ->
            if (key.sort.type == LibrarySort.Type.Random) {
                return@mapValues value.shuffled(Random(libraryPreferences.randomSortSeed.get()))
            }
            val manga = value.mapNotNull { favoritesById[it] }
            sortItemsByLibrarySort(manga, key.sort, trackMap, loggedInTrackerIds).map { it.id }
        }
    }

    private fun getLibraryItemPreferencesFlow(): Flow<ItemPreferences> {
        return combine(
            libraryPreferences.downloadBadge.changes(),
            libraryPreferences.unreadBadge.changes(),
            libraryPreferences.localBadge.changes(),
            libraryPreferences.languageBadge.changes(),
            libraryPreferences.autoUpdateMangaRestrictions.changes(),

            preferences.downloadedOnly.changes(),
            libraryPreferences.filterDownloaded.changes(),
            libraryPreferences.filterUnread.changes(),
            libraryPreferences.filterStarted.changes(),
            libraryPreferences.filterBookmarked.changes(),
            libraryPreferences.filterCompleted.changes(),
            libraryPreferences.filterIntervalCustom.changes(),
        ) {
            ItemPreferences(
                downloadBadge = it[0] as Boolean,
                unreadBadge = it[1] as Boolean,
                localBadge = it[2] as Boolean,
                languageBadge = it[3] as Boolean,
                skipOutsideReleasePeriod = LibraryPreferences.MANGA_OUTSIDE_RELEASE_PERIOD in (it[4] as Set<*>),
                globalFilterDownloaded = it[5] as Boolean,
                filterDownloaded = it[6] as TriState,
                filterUnread = it[7] as TriState,
                filterStarted = it[8] as TriState,
                filterBookmarked = it[9] as TriState,
                filterCompleted = it[10] as TriState,
                filterIntervalCustom = it[11] as TriState,
            )
        }
    }

    private fun getFavoritesFlow(): Flow<List<LibraryItem>> {
        return combine(
            getLibraryManga.subscribe(),
            getLibraryItemPreferencesFlow(),
            downloadCache.changes.pausedWhileUnsubscribed(),
        ) { libraryManga, preferences, _ ->
            val sources = libraryManga
                .mapTo(mutableSetOf()) { it.manga.source }
                .associateWith { sourceManager.getOrStub(it) }
            val downloadCounts = downloadManager.getDownloadCounts(libraryManga.map { it.manga })
            libraryManga.map { manga ->
                val source = sources.getValue(manga.manga.source)
                val downloadCount = downloadCounts.getValue(manga.id)
                LibraryItem(
                    libraryManga = manga,
                    downloadCount = downloadCount,
                    unreadCount = manga.unreadCount,
                    isLocal = manga.manga.isLocal(),
                    sourceName = source.name.lowercase(),
                    sourceLanguage = source.lang,
                    badges = LibraryItem.Badges(
                        downloadCount = if (preferences.downloadBadge) {
                            downloadCount
                        } else {
                            0
                        },
                        unreadCount = if (preferences.unreadBadge) {
                            manga.unreadCount
                        } else {
                            0
                        },
                        isLocal = if (preferences.localBadge) {
                            manga.manga.isLocal()
                        } else {
                            false
                        },
                        sourceLanguage = if (preferences.languageBadge) {
                            source.lang
                        } else {
                            ""
                        },
                        latestChapterNumber = if (preferences.unreadBadge) {
                            manga.latestChapterNumber
                        } else {
                            null
                        },
                        totalChapters = if (preferences.unreadBadge) {
                            manga.totalChapters
                        } else {
                            0L
                        },
                    ),
                )
            }
        }
    }

    /**
     * Flow of tracking filter preferences
     *
     * @return map of track id with the filter value
     */
    private fun getTrackingFiltersFlow(): Flow<Map<Long, TriState>> {
        return trackerManager.loggedInTrackersFlow().flatMapLatest { loggedInTrackers ->
            if (loggedInTrackers.isEmpty()) {
                flowOf(emptyMap())
            } else {
                val filterFlows = loggedInTrackers.map { tracker ->
                    libraryPreferences.filterTracking(tracker.id.toInt()).changes().map { tracker.id to it }
                }
                combine(filterFlows) { it.toMap() }
            }
        }
    }

    private suspend fun getCategoryIds(manga: Manga): Set<Long> {
        return state.value.libraryData.favoritesById[manga.id]
            ?.libraryManga
            ?.categories
            // The library reports no category as 0
            ?.filterTo(mutableSetOf()) { it != 0L }
            ?: getCategories.await(manga.id).mapTo(mutableSetOf()) { it.id }
    }

    suspend fun getNextUnreadChapter(manga: Manga): Chapter? {
        // Several translation groups' uploads of one chapter are one chapter to continue with
        val chapters = chapterFolder.shown(manga, getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true))
        return withContext(Dispatchers.Default) { chapters.getNextUnread(manga, downloadManager) }
    }

    suspend fun getContinueChapter(mangaId: Long): Chapter? = withContext(Dispatchers.IO) {
        val libManga = state.value.libraryData.favoritesById[mangaId]?.libraryManga ?: return@withContext null
        val chapters = chapterFolder.shown(
            libManga.manga,
            getChaptersByMangaId.await(mangaId, applyScanlatorFilter = true),
        )
        val historyByChapter = getHistory.await(mangaId)
            .associate { it.chapterId to (it.readAt?.toEpochMilliseconds() ?: Long.MIN_VALUE) }
        chapters
            .filter { it.lastPageRead > 0 }
            .maxWithOrNull(
                compareBy<Chapter>(
                    { historyByChapter[it.id] ?: Long.MIN_VALUE },
                    { it.dateFetch.toEpochMilliseconds() },
                    { it.chapterNumber },
                ),
            )
            ?: chapters.getNextUnread(libManga.manga, downloadManager)
    }

    fun dismissContinueReadingBanner(dismissKey: String) {
        dismissedBannerKey.value = dismissKey
        viewModelScope.launch(Dispatchers.IO) {
            preferences.context
                .getSharedPreferences(CONTINUE_BANNER_PREFS, Context.MODE_PRIVATE)
                .edit { putString(KEY_DISMISSED_BANNER, dismissKey) }
        }
    }

    /**
     * Queues the amount specified of unread chapters from the list of selected manga
     */
    fun performDownloadAction(action: DownloadAction) {
        when (action) {
            DownloadAction.NEXT_1_CHAPTER -> downloadNextChapters(1)
            DownloadAction.NEXT_5_CHAPTERS -> downloadNextChapters(5)
            DownloadAction.NEXT_10_CHAPTERS -> downloadNextChapters(10)
            DownloadAction.NEXT_25_CHAPTERS -> downloadNextChapters(25)
            DownloadAction.UNREAD_CHAPTERS -> downloadNextChapters(null)
            DownloadAction.BOOKMARKED_CHAPTERS -> downloadBookmarkedChapters()
        }
        clearSelection()
    }

    private fun downloadNextChapters(amount: Int?) {
        val mangas = selectedManga
        appScope.launch {
            mangas.forEach { manga ->
                val chapters = getNextChapters.await(manga.id)
                    // One download per chapter where several translation groups upload it
                    .let { chapterFolder.shown(manga, it) }
                    .filterNotQueuedOrDownloaded(manga)
                    .let { if (amount != null) it.take(amount) else it }

                downloadManager.downloadChapters(manga, chapters)
            }
        }
    }

    private fun downloadBookmarkedChapters() {
        val mangas = selectedManga
        appScope.launch {
            mangas.forEach { manga ->
                val chapters = getBookmarkedChaptersByMangaId.await(manga.id)
                    .filterNotQueuedOrDownloaded(manga)
                downloadManager.downloadChapters(manga, chapters)
            }
        }
    }

    private fun List<Chapter>.filterNotQueuedOrDownloaded(manga: Manga): List<Chapter> {
        val queuedDownloads = downloadManager.getQueuedDownloadsByChapterId()
        val downloadedChapterIds = downloadManager.getDownloadedChapterIds(this, manga)
        return fastFilterNot { it.id in queuedDownloads || it.id in downloadedChapterIds }
    }

    /**
     * Marks mangas' chapters read status.
     */
    fun markReadSelection(read: Boolean) {
        val selection = selectedManga
        appScope.launch {
            selection.forEach { manga ->
                setReadStatus.await(
                    manga = manga,
                    read = read,
                )
            }
        }
        clearSelection()
    }

    /**
     * Remove the selected manga.
     *
     * @param mangas the list of manga to delete.
     * @param deleteFromLibrary whether to delete manga from library.
     * @param deleteChapters whether to delete downloaded chapters.
     */
    fun removeMangas(mangas: List<Manga>, deleteFromLibrary: Boolean, deleteChapters: Boolean) {
        appScope.launch {
            if (deleteFromLibrary) {
                val toDelete = mangas.map {
                    it.removeCovers(coverCache)
                    MangaUpdate(it.id) {
                        favoriteAt = null
                    }
                }
                updateManga.awaitAll(toDelete)
            }

            if (deleteChapters) {
                mangas.forEach { manga ->
                    val source = sourceManager.get(manga.source) as? HttpSource
                    if (source != null) {
                        downloadManager.deleteManga(manga, source)
                    }
                }
            }
        }
    }

    /**
     * Bulk update categories of manga using old and new common categories.
     *
     * @param mangaList the list of manga to move.
     * @param addCategories the categories to add for all mangas.
     * @param removeCategories the categories to remove in all mangas.
     */
    fun setMangaCategories(mangaList: List<Manga>, addCategories: List<Long>, removeCategories: List<Long>) {
        val validAdd = addCategories.filter { it > 0L }
        appScope.launch {
            mangaList.forEach { manga ->
                val categoryIds = getCategoryIds(manga)
                    .subtract(removeCategories.toSet())
                    .plus(validAdd)
                    .filter { it > 0L }
                    .distinct()
                if (categoryIds.isEmpty()) return@forEach

                setMangaCategories.await(manga.id, categoryIds)
            }
        }
    }

    fun getDisplayMode(): PreferenceMutableState<LibraryDisplayMode> {
        return libraryPreferences.displayMode.asState(viewModelScope)
    }

    fun getColumnsForOrientation(isLandscape: Boolean): PreferenceMutableState<Int> {
        return (if (isLandscape) libraryPreferences.landscapeColumns else libraryPreferences.portraitColumns)
            .asState(viewModelScope)
    }

    suspend fun getRandomLibraryItemForCurrentCategory(): LibraryItem? {
        // Wait briefly for any active search debounce, but never suspend indefinitely.
        val current = withTimeoutOrNull(750.milliseconds) {
            state.first {
                !it.isLoading && it.libraryData.appliedSearch == searchQuery.value &&
                    it.libraryData.activeShelf == activeShelf.value &&
                    it.isVaultUnlocked == meowmiVaultController.isUnlocked.value
            }
        } ?: state.value.takeIf {
            !it.isLoading && it.isVaultUnlocked == meowmiVaultController.isUnlocked.value
        } ?: return null
        val items = if (current.libraryData.activeShelf != null || current.activeCategory == null) {
            current.libraryData.favorites
        } else {
            current.getItemsForCategoryId(current.activeCategory?.id)
        }
        return MeowmiVaultVisibility.visibleItems(items, meowmiVaultController.effectiveHiddenCategoryIds()) {
            it.libraryManga.categories
        }.randomOrNull()
    }

    fun applySmartShelf(shelf: SmartShelf?) {
        if (shelf != null && meowmiVaultController.isUnlocked.value) return
        clearSelection()
        searchQuery.value = null
        activeShelf.value = shelf
    }

    fun updateActiveShelfSort(sort: SmartShelfSort, ascending: Boolean) {
        if (meowmiVaultController.isUnlocked.value) return
        val current = activeShelf.value ?: return
        val updated = current.copy(sort = sort, sortAscending = ascending)
        activeShelf.value = updated
        if (!current.automatic) {
            val settings = smartShelfPreferences.state.value ?: return
            if (current in settings.saved) {
                smartShelfPreferences.save(settings.replace(current, updated))
            }
        }
    }

    private data class ReviewScoreCounts(
        val scored: Int = 0,
        val unchecked: Int = 0,
        val unrated: Int = 0,
    )

    private fun computeReviewScoreCounts(
        targets: List<TagFetchTarget>,
        scoresMap: Map<Long, MangaReviewScores>,
        nowMs: Long,
    ): ReviewScoreCounts {
        var scored = 0
        var unchecked = 0
        var unrated = 0
        val seen = HashSet<Long>(targets.size)
        for (target in targets) {
            if (target.title.isBlank() || !seen.add(target.mangaId)) continue
            val cached = scoresMap[target.mangaId]?.takeIf { MeowmiReviewScoreFetcher.isCacheValid(it, nowMs) }
            when {
                cached == null -> unchecked++
                cached.averageScore != null -> scored++
                else -> unrated++
            }
        }
        return ReviewScoreCounts(scored = scored, unchecked = unchecked, unrated = unrated)
    }

    fun fetchReviewScoresForVisibleLibrary(retryUnrated: Boolean = false) {
        if (reviewScoreFetchJob?.isActive == true) return
        val vaultUnlocked = meowmiVaultController.isUnlocked.value
        reviewScoreFetchJob = appScope.launch(Dispatchers.IO) {
            val hiddenCategoryIds = meowmiVaultController.effectiveHiddenCategoryIds()
            val targets = MeowmiVaultVisibility.visibleItems(
                state.value.libraryData.visibleTagFetchTargets,
                hiddenCategoryIds,
            ) { it.categories }.map { it.mangaId to it.title }
            val uniqueTargets = targets.distinctBy { it.first }.filter { it.second.isNotBlank() }
            val queueSize = uniqueTargets.count { (id, _) ->
                val cached = reviewScoreFetcher.getCachedScores(id)
                if (retryUnrated) {
                    cached != null && cached.averageScore == null
                } else {
                    cached == null
                }
            }
            if (queueSize == 0) {
                reviewScoreFetchProgress.value = ReviewScoreFetchProgress(lastUpdatedCount = 0)
                return@launch
            }
            reviewScoreFetchProgress.value = ReviewScoreFetchProgress(
                isRunning = true,
                completed = 0,
                total = queueSize,
            )
            try {
                val updated = reviewScoreFetcher.fetchScoresForLibrary(
                    targets = targets,
                    onlyMissing = !retryUnrated,
                    retryUnrated = retryUnrated,
                    isVaultUnlocked = vaultUnlocked,
                    onProgress = { completed, total ->
                        reviewScoreFetchProgress.value = ReviewScoreFetchProgress(
                            isRunning = true,
                            completed = completed,
                            total = total,
                        )
                    },
                )
                reviewScoreFetchProgress.value = ReviewScoreFetchProgress(
                    isRunning = false,
                    completed = queueSize,
                    total = queueSize,
                    lastUpdatedCount = updated,
                )
            } catch (e: CancellationException) {
                reviewScoreFetchProgress.value = ReviewScoreFetchProgress()
                throw e
            } catch (_: Exception) {
                reviewScoreFetchProgress.value = ReviewScoreFetchProgress(
                    isRunning = false,
                    lastUpdatedCount = 0,
                )
            }
        }
    }

    fun cancelReviewScoreFetch() {
        reviewScoreFetchJob?.cancel()
        reviewScoreFetchJob = null
        reviewScoreFetchProgress.value = ReviewScoreFetchProgress()
    }

    fun openQuickPreview(mangaId: Long) {
        if (!libraryPreferences.homeHoverPreview().get()) return
        val item = state.value.libraryData.favoritesById[mangaId] ?: return
        val hiddenIds = meowmiVaultController.effectiveHiddenCategoryIds()
        if (hiddenIds.isNotEmpty() && item.libraryManga.categories.any { it in hiddenIds }) return
        val libManga = item.libraryManga
        val cached = reviewScoreFetcher.getCachedScores(mangaId)
        val needsReviewFetch = cached == null || !cached.reviewFetched
        val preview = QuickPreviewData(
            mangaId = mangaId,
            title = libManga.manga.title,
            coverData = libManga.manga.asMangaCover(),
            status = libManga.manga.status,
            author = libManga.manga.author,
            synopsis = libManga.manga.description,
            latestChapterNumber = libManga.latestChapterNumber,
            latestUploadEpochMs = libManga.latestUpload?.toEpochMilliseconds(),
            totalChapters = libManga.totalChapters,
            unreadCount = libManga.unreadCount,
            reviewScores = cached,
            isLoadingScores = needsReviewFetch,
        )
        quickPreviewJob?.cancel()
        quickPreviewState.value = preview
        if (!needsReviewFetch) return
        val isVaultUnlocked = meowmiVaultController.isUnlocked.value
        quickPreviewJob = viewModelScope.launch(Dispatchers.IO) {
            val fetched = reviewScoreFetcher.fetchScores(
                mangaId = mangaId,
                title = libManga.manga.title,
                includeReview = true,
                isVaultUnlocked = isVaultUnlocked,
            )
            quickPreviewState.update { current ->
                if (current?.mangaId == mangaId) {
                    current.copy(reviewScores = fetched, isLoadingScores = false)
                } else {
                    current
                }
            }
        }
    }

    fun dismissQuickPreview() {
        quickPreviewJob?.cancel()
        quickPreviewJob = null
        quickPreviewState.value = null
    }

    fun changeSmartShelves(settings: SmartShelfSettings) {
        if (meowmiVaultController.isUnlocked.value) return
        smartShelfPreferences.save(settings)
        val current = activeShelf.value ?: return
        val retained = if (current.automatic) settings.autoOrganize else current in settings.saved
        if (!retained) applySmartShelf(null)
    }

    fun showSettingsDialog() {
        dialog.update { Dialog.SettingsSheet }
    }

    private data class LastSelection(val categoryId: Long, val mangaId: Long)

    private var lastSelection: LastSelection? = null

    init {
        // The Vault also locks by itself when the app leaves the screen. Titles picked or enriched while it
        // was open are hidden again at that point, so clear selection, tag filters, and active tag fetches.
        viewModelScope.launch {
            var wasUnlocked = false
            meowmiVaultController.isUnlocked.collect { unlocked ->
                if (!unlocked) {
                    tagFetchJob?.cancel()
                    tagFetchJob = null
                    tagEnrichmentProgress.value = TagEnrichmentProgress()
                    reviewScoreFetchJob?.cancel()
                    reviewScoreFetchJob = null
                    reviewScoreFetchProgress.value = ReviewScoreFetchProgress()
                    dismissQuickPreview()
                    tagFilterState.update { it.clear() }
                }
                if (unlocked || wasUnlocked) applySmartShelf(null) else clearSelection()
                if (!unlocked) clearSelection()
                wasUnlocked = unlocked
            }
        }
    }

    /**
     * Reads from [selection] rather than [state], which is derived asynchronously and can still
     * hold the previous selection immediately after a toggle.
     */
    private val selectedManga: List<Manga>
        get() {
            val favoritesById = state.value.libraryData.favoritesById
            return selection.value.mapNotNull { favoritesById[it]?.libraryManga?.manga }
        }

    fun clearSelection() {
        lastSelection = null
        selection.update { setOf() }
    }

    fun toggleSelection(category: Category, manga: LibraryManga) {
        selection.update { selection ->
            val newSelection = selection.mutate { set ->
                if (!set.remove(manga.id)) set.add(manga.id)
            }
            lastSelection = LastSelection(category.id, manga.id).takeIf { manga.id in newSelection }
            newSelection
        }
    }

    /**
     * Selects all mangas between and including the given manga and the last pressed manga from the
     * same category as the given manga
     */
    fun toggleRangeSelection(category: Category, manga: LibraryManga) {
        val state = state.value
        selection.update { selection ->
            val newSelection = selection.mutate { list ->
                val items = state.getItemsForCategoryId(category.id).fastMap { it.id }
                val lastMangaIndex = lastSelection
                    ?.takeIf { it.categoryId == category.id && it.mangaId in list }
                    ?.let { items.indexOf(it.mangaId) }
                    ?: -1
                val curMangaIndex = items.indexOf(manga.id)
                if (lastMangaIndex == -1 || curMangaIndex == -1) {
                    list.add(manga.id)
                    return@mutate
                }

                val selectionRange = when {
                    lastMangaIndex < curMangaIndex -> lastMangaIndex..curMangaIndex
                    else -> curMangaIndex..lastMangaIndex
                }
                list.addAll(items.subList(selectionRange.first, selectionRange.last + 1))
            }
            lastSelection = LastSelection(category.id, manga.id)
            newSelection
        }
    }

    fun selectFirstVisible() {
        val state = state.value
        val category = state.activeCategory ?: return
        val first = state.getItemsForCategory(category).firstOrNull() ?: return
        selection.update { selection ->
            selection.mutate { set -> set.add(first.id) }
        }
        lastSelection = LastSelection(category.id, first.id)
    }

    fun toggleTagFilter(tag: String) {
        tagFilterState.update { it.toggle(tag) }
    }

    fun setTagFilterMode(mode: TagFilterMode) {
        tagFilterState.update { it.copy(mode = mode) }
    }

    fun clearTagFilters() {
        tagFilterState.update { it.clear() }
    }

    fun fetchTagsForVisibleLibrary(onlyMissing: Boolean = true) {
        if (tagFetchJob?.isActive == true) return
        tagFetchJob = appScope.launch(Dispatchers.IO) {
            val hiddenCategoryIds = meowmiVaultController.effectiveHiddenCategoryIds()
            val targets = MeowmiVaultVisibility.visibleItems(
                state.value.libraryData.visibleTagFetchTargets,
                hiddenCategoryIds,
            ) { it.categories }.map { it.mangaId to it.title }
            if (targets.isEmpty()) {
                tagEnrichmentProgress.value = TagEnrichmentProgress(lastUpdatedCount = 0)
                return@launch
            }
            tagEnrichmentProgress.value = TagEnrichmentProgress(
                isRunning = true,
                completed = 0,
                total = targets.size,
            )
            try {
                val updated = tagFetcher.fetchAndSaveTagsForLibrary(
                    mangas = targets,
                    onlyMissing = onlyMissing,
                    onProgress = { completed, total ->
                        tagEnrichmentProgress.value = TagEnrichmentProgress(
                            isRunning = true,
                            completed = completed,
                            total = total,
                        )
                    },
                )
                tagEnrichmentProgress.value = TagEnrichmentProgress(
                    isRunning = false,
                    completed = targets.size,
                    total = targets.size,
                    lastUpdatedCount = updated,
                )
            } catch (e: CancellationException) {
                tagEnrichmentProgress.value = TagEnrichmentProgress()
                throw e
            } catch (_: Exception) {
                tagEnrichmentProgress.value = TagEnrichmentProgress(
                    isRunning = false,
                    lastUpdatedCount = 0,
                )
            }
        }
    }

    private fun LibraryItem.withMergedGenres(trackerTags: List<String>?): LibraryItem {
        if (trackerTags.isNullOrEmpty()) return this
        val existing = libraryManga.manga.genre
        val merged = mergeTags(existing, trackerTags)
        if (merged.size == (existing?.size ?: 0)) return this
        return copy(libraryManga = libraryManga.copy(manga = libraryManga.manga.copy(genre = merged)))
    }

    fun selectAll() {
        lastSelection = null
        val state = state.value
        selection.update { selection ->
            selection.mutate { list ->
                state.getItemsForCategoryId(state.activeCategory?.id).map { it.id }.let(list::addAll)
            }
        }
    }

    fun invertSelection() {
        lastSelection = null
        val state = state.value
        selection.update { selection ->
            selection.mutate { list ->
                val itemIds = state.getItemsForCategoryId(state.activeCategory?.id).fastMap { it.id }
                val (toRemove, toAdd) = itemIds.partition { it in list }
                list.removeAll(toRemove)
                list.addAll(toAdd)
            }
        }
    }

    fun search(query: String?) {
        searchQuery.update { query }
    }

    fun updateActiveCategoryIndex(index: Int) {
        activeCategoryIndex.update { index }
        // Coerce here rather than reading it back off [state], which is derived asynchronously
        // and would still hold the previous index at this point.
        val lastIndex = state.value.displayedCategories.lastIndex.coerceAtLeast(0)
        libraryPreferences.lastUsedCategory.set(index.coerceIn(0, lastIndex))
    }

    fun openChangeCategoryDialog() {
        viewModelScope.launch {
            // Create a copy of selected manga
            val mangaList = selectedManga

            // Hide the default category because it has a different behavior than the ones from db.
            val categories = state.value.displayedCategories.filter { it.id != 0L }

            val mangaCategoryIds = mangaList.map { getCategoryIds(it) }
            val common = mangaCategoryIds.reduceOrNull { set1, set2 -> set1 intersect set2 }.orEmpty()
            val mix = mangaCategoryIds.flatten().toSet() - common
            val preselected = categories
                .map {
                    when (it.id) {
                        in common -> CheckboxState.State.Checked(it)
                        in mix -> CheckboxState.TriState.Exclude(it)
                        else -> CheckboxState.State.None(it)
                    }
                }

            dialog.update { Dialog.ChangeCategory(mangaList, preselected) }
        }
    }

    fun openDeleteMangaDialog() {
        dialog.update { Dialog.DeleteManga(selectedManga) }
    }

    fun closeDialog() {
        dialog.update { null }
    }

    fun toggleCategoryHiddenVault(categoryId: Long, hidden: Boolean) {
        viewModelScope.launch {
            meowmiShelfRepository.setCategoryHiddenVault(categoryId, hidden)
        }
    }

    fun unlockVault() {
        meowmiVaultController.unlock()
    }

    fun lockVault() {
        meowmiVaultController.lock()
    }

    fun setViewingVaultSurface(active: Boolean) {
        meowmiVaultController.setViewingVaultSurface(active)
    }

    fun loadSampleManga() {
        appScope.launch {
            sampleDataManager.seedSampleManga()
        }
    }

    fun clearSampleManga() {
        appScope.launch {
            sampleDataManager.clearSampleManga()
        }
    }

    fun syncCloudNow(onResult: (ok: Boolean, message: String) -> Unit) {
        if (cloudSyncManager.state.value.phase == SyncPhase.SYNCING) return
        if (!manualSyncInFlight.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (cloudSyncManager.state.value.phase == SyncPhase.SYNCING) return@launch
                if (!cloudSyncManager.state.value.isSignedIn) {
                    withContext(Dispatchers.Main) {
                        onResult(false, "Sign in to Google Drive Sync under More first.")
                    }
                    return@launch
                }
                val result = cloudSyncManager.syncNow(reason = "manual")
                withContext(Dispatchers.Main) {
                    result.fold(
                        onSuccess = {
                            onResult(true, "Synced with Google Drive.")
                        },
                        onFailure = { err ->
                            onResult(
                                false,
                                err.message?.takeIf { it.isNotBlank() } ?: "Could not sync with Google Drive.",
                            )
                        },
                    )
                }
            } finally {
                manualSyncInFlight.set(false)
            }
        }
    }

    sealed interface Dialog {
        data object SettingsSheet : Dialog
        data class ChangeCategory(
            val manga: List<Manga>,
            val initialSelection: List<CheckboxState<Category>>,
        ) : Dialog

        data class DeleteManga(val manga: List<Manga>) : Dialog
    }

    @Immutable
    private data class ItemPreferences(
        val downloadBadge: Boolean,
        val unreadBadge: Boolean,
        val localBadge: Boolean,
        val languageBadge: Boolean,
        val skipOutsideReleasePeriod: Boolean,

        val globalFilterDownloaded: Boolean,
        val filterDownloaded: TriState,
        val filterUnread: TriState,
        val filterStarted: TriState,
        val filterBookmarked: TriState,
        val filterCompleted: TriState,
        val filterIntervalCustom: TriState,
    )

    @Immutable
    data class TagFetchTarget(
        val mangaId: Long,
        val title: String,
        val categories: List<Long>,
    )

    @Immutable
    data class LibraryData(
        val isInitialized: Boolean = false,
        val appliedSearch: String? = null,
        val activeShelf: SmartShelf? = null,
        val showSystemCategory: Boolean = false,
        val categories: List<Category> = emptyList(),
        val favorites: List<LibraryItem> = emptyList(),
        val tracksMap: Map</* Manga */ Long, List<Track>> = emptyMap(),
        val loggedInTrackerIds: Set<Long> = emptySet(),
        val shelfMeta: Map<Long, ShelfCategoryMeta> = emptyMap(),
        val visibleCategoryCounts: Map<Long, Int> = emptyMap(),
        val continueReading: List<ContinueReadingItem> = emptyList(),
        val continueReadingBanner: ContinueReadingBanner? = null,
        val isVaultUnlocked: Boolean = false,
        val vaultCategoryIds: Set<Long> = emptySet(),
        val vaultCategories: List<VaultCategoryItem> = emptyList(),
        val hasSampleManga: Boolean = false,
        val availableTags: List<TagCountItem> = emptyList(),
        val visibleTagFetchTargets: List<TagFetchTarget> = emptyList(),
        val reviewScoresMap: Map<Long, MangaReviewScores> = emptyMap(),
    ) {
        val favoritesById by lazy { favorites.associateBy { it.id } }
    }

    @Immutable
    data class State(
        val isInitialized: Boolean = false,
        val isLoading: Boolean = true,
        val searchQuery: String? = null,
        val selection: Set</* Manga */ Long> = setOf(),
        val hasActiveFilters: Boolean = false,
        val showCategoryTabs: Boolean = false,
        val showMangaCount: Boolean = false,
        val showMangaContinueButton: Boolean = false,
        val dialog: Dialog? = null,
        val libraryData: LibraryData = LibraryData(),
        private val activeCategoryIndex: Int = 0,
        private val groupedFavorites: Map<Category, List</* LibraryItem */ Long>> = emptyMap(),
        val tagFilter: TagFilterState = TagFilterState(),
        val tagEnrichmentProgress: TagEnrichmentProgress = TagEnrichmentProgress(),
        val dismissedBannerKey: String? = null,
        val isCloudSyncing: Boolean = false,
        val reviewScoreProgress: ReviewScoreFetchProgress = ReviewScoreFetchProgress(),
        val scoredReviewScoreCount: Int = 0,
        val uncheckedReviewScoreCount: Int = 0,
        val unratedReviewScoreCount: Int = 0,
        val homeHoverPreview: Boolean = true,
        val quickPreview: QuickPreviewData? = null,
    ) {
        val displayedCategories: List<Category> = groupedFavorites.keys.toList()

        val coercedActiveCategoryIndex = activeCategoryIndex.coerceIn(
            minimumValue = 0,
            maximumValue = displayedCategories.lastIndex.coerceAtLeast(0),
        )

        val activeCategory: Category? = displayedCategories.getOrNull(coercedActiveCategoryIndex)

        val isLibraryEmpty = libraryData.favorites.isEmpty()

        val selectionMode = selection.isNotEmpty()

        val selectedManga by lazy { selection.mapNotNull { libraryData.favoritesById[it]?.libraryManga?.manga } }

        val continueReading: List<ContinueReadingItem> = libraryData.continueReading

        val continueReadingBanner: ContinueReadingBanner? = libraryData.continueReadingBanner
            ?.takeUnless { it.dismissKey == dismissedBannerKey }

        val isVaultUnlocked: Boolean = libraryData.isVaultUnlocked

        /** Categories marked as hidden. They are only on Home while the Vault is unlocked. */
        val vaultCategoryIds: Set<Long> = libraryData.vaultCategoryIds

        val vaultCategories: List<VaultCategoryItem> = libraryData.vaultCategories

        val hasSampleManga: Boolean = libraryData.hasSampleManga

        val statusShelves: List<ShelfFilterItem> by lazy {
            val pageIndexById = displayedCategories.withIndex().associate { (index, cat) -> cat.id to index }
            displayedCategories
                .filterNot { it.isSystemCategory }
                .mapNotNull { cat ->
                    val kind = libraryData.shelfMeta[cat.id]?.shelfKind
                        ?: MeowmiShelfRepository.defaultShelfKindForName(cat.name)
                    if (kind == ShelfKind.COLLECTION) {
                        null
                    } else {
                        ShelfFilterItem(
                            categoryId = cat.id,
                            name = cat.name,
                            shelfKind = kind,
                            count = libraryData.visibleCategoryCounts[cat.id] ?: 0,
                            pageIndex = pageIndexById[cat.id] ?: -1,
                            isVault = cat.id in vaultCategoryIds,
                        )
                    }
                }
                .sortedBy { STATUS_SHELF_ORDER.indexOf(it.shelfKind) }
        }

        fun getCustomCollections(defaultCategoryTitle: String): List<ShelfFilterItem> {
            val pageIndexById = displayedCategories.withIndex().associate { (index, cat) -> cat.id to index }
            return displayedCategories.mapNotNull { cat ->
                val kind = if (cat.isSystemCategory) {
                    ShelfKind.COLLECTION
                } else {
                    libraryData.shelfMeta[cat.id]?.shelfKind
                        ?: MeowmiShelfRepository.defaultShelfKindForName(cat.name)
                }
                if (kind != ShelfKind.COLLECTION) {
                    null
                } else {
                    ShelfFilterItem(
                        categoryId = cat.id,
                        name = if (cat.isSystemCategory) defaultCategoryTitle else cat.name,
                        shelfKind = ShelfKind.COLLECTION,
                        count = libraryData.visibleCategoryCounts[cat.id] ?: 0,
                        pageIndex = pageIndexById[cat.id] ?: -1,
                        isVault = cat.id in vaultCategoryIds,
                    )
                }
            }
        }

        fun getItemsForCategoryId(categoryId: Long?): List<LibraryItem> {
            if (categoryId == null) return emptyList()
            val category = displayedCategories.find { it.id == categoryId } ?: return emptyList()
            return getItemsForCategory(category)
        }

        fun getItemsForCategory(category: Category): List<LibraryItem> {
            // A smart shelf is one cross-category page. Keep actual category ids for edits and selection.
            if (libraryData.activeShelf != null) return libraryData.favorites
            return groupedFavorites[category].orEmpty().mapNotNull { libraryData.favoritesById[it] }
        }

        fun getItemCountForCategory(category: Category): Int? {
            return if (showMangaCount || !searchQuery.isNullOrEmpty()) groupedFavorites[category]?.size else null
        }

        fun getToolbarTitle(
            defaultTitle: String,
            defaultCategoryTitle: String,
            page: Int,
        ): LibraryToolbarTitle {
            libraryData.activeShelf?.let {
                return LibraryToolbarTitle(it.name, libraryData.favorites.size.takeIf { showMangaCount })
            }
            val category = displayedCategories.getOrNull(page) ?: return LibraryToolbarTitle(defaultTitle)
            val categoryName = category.let {
                if (it.isSystemCategory) defaultCategoryTitle else it.name
            }
            val title = if (showCategoryTabs) defaultTitle else categoryName
            val count = when {
                !showMangaCount -> null
                !showCategoryTabs -> getItemCountForCategory(category)
                // Whole library count
                else -> libraryData.favorites.size
            }
            return LibraryToolbarTitle(title, count)
        }
    }

    companion object {
        private const val CONTINUE_BANNER_PREFS = "meowmi_continue_banner"
        private const val KEY_DISMISSED_BANNER = "dismissed_banner_key"
        private const val MAX_CONTINUE_READING_ITEMS = 8
        private val STATUS_SHELF_ORDER = listOf(
            ShelfKind.READING,
            ShelfKind.PLAN_TO_READ,
            ShelfKind.COMPLETED,
            ShelfKind.ON_HOLD,
        )
    }
}
