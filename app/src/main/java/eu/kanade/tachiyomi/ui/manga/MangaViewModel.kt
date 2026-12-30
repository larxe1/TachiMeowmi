package eu.kanade.tachiyomi.ui.manga

import android.content.Context
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastFilter
import androidx.compose.ui.util.fastMap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.chapters.DecimalChapterFilter
import app.tachimeowmi.chapters.MeowmiChapterFolder
import app.tachimeowmi.chapters.MeowmiChapterGroups
import app.tachimeowmi.chapters.toGroupUpload
import app.tachimeowmi.data.ChapterVariant
import app.tachimeowmi.data.DownloadMode
import app.tachimeowmi.data.MeowmiDownloadOrchestrator
import app.tachimeowmi.data.MeowmiMultiSourceRepository
import app.tachimeowmi.data.MeowmiReviewScoreFetcher
import app.tachimeowmi.data.MeowmiShelfRepository
import app.tachimeowmi.data.MeowmiSimilarWorksFetcher
import app.tachimeowmi.data.MeowmiSourceHealthTracker
import app.tachimeowmi.data.MeowmiSynopsisFetcher
import app.tachimeowmi.data.MeowmiVaultController
import app.tachimeowmi.data.SimilarWorkItem
import app.tachimeowmi.data.SourceHealthRecord
import app.tachimeowmi.data.SynopsisFetchResult
import app.tachimeowmi.data.UnifiedChapter
import app.tachimeowmi.data.UnifiedWork
import app.tachimeowmi.data.WorkSourceLink
import app.tachimeowmi.sync.MeowmiChapterOrder
import app.tachimeowmi.ui.manga.LinkCandidateUi
import app.tachimeowmi.ui.manga.LinkSearchState
import app.tachimeowmi.ui.manga.LinkedSourceUi
import app.tachimeowmi.ui.manga.matchSimilarWorkToLibraryId
import app.tachimeowmi.ui.manga.normalizeSimilarMatchTitle
import app.tachimeowmi.ui.manga.selectLastReadChapter
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.core.preference.asState
import eu.kanade.core.util.addOrRemove
import eu.kanade.core.util.insertSeparators
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.interactor.GetAvailableScanlators
import eu.kanade.domain.chapter.interactor.SetReadStatus
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.SetExcludedScanlators
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.chaptersFiltered
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.presentation.manga.DownloadAction
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.chapter.getNextUnread
import eu.kanade.tachiyomi.util.removeCovers
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.manga.model.toDomainManga
import mihon.domain.source.interactor.UpdateMangaFromRemote
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.SubscriberGate
import tachiyomi.core.common.util.lang.pausedWhileUnsubscribed
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.chapter.service.calculateChapterGap
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.chapter.service.missingChaptersCount
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.model.applyFilter
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.i18n.MR
import tachiyomi.source.local.isLocal
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.time.Duration.Companion.seconds

/** Titles whose scrambled chapter positions were already sent for repair in this app session. */
private val chapterOrderRepairTried: MutableSet<Long> = ConcurrentHashMap.newKeySet()

/** Linked sources that arrived through sync without chapters and were already read in this app session. */
private val linkedChapterFetchTried: MutableSet<Long> = ConcurrentHashMap.newKeySet()

@AssistedInject
class MangaViewModel(
    @Assisted private val mangaId: Long,
    @Assisted private val isFromSource: Boolean,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val basePreferences: BasePreferences,
    private val libraryPreferences: LibraryPreferences,
    trackPreferences: TrackPreferences,
    readerPreferences: ReaderPreferences,
    private val trackerManager: TrackerManager,
    private val trackChapter: TrackChapter,
    private val downloadManager: DownloadManager,
    private val downloadCache: DownloadCache,
    private val getMangaAndChapters: GetMangaWithChapters,
    private val getDuplicateLibraryManga: GetDuplicateLibraryManga,
    private val getAvailableScanlators: GetAvailableScanlators,
    private val getExcludedScanlators: GetExcludedScanlators,
    private val setExcludedScanlators: SetExcludedScanlators,
    private val setMangaChapterFlags: SetMangaChapterFlags,
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags,
    private val setReadStatus: SetReadStatus,
    private val updateChapter: UpdateChapter,
    private val updateManga: UpdateManga,
    private val getCategories: GetCategories,
    private val createCategoryWithName: CreateCategoryWithName,
    private val getHistory: GetHistory,
    private val getLibraryManga: GetLibraryManga,
    private val getTracks: GetTracks,
    private val addTracks: AddTracks,
    private val setMangaCategories: SetMangaCategories,
    private val filterChaptersForDownload: FilterChaptersForDownload,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val sourceManager: SourceManager,
    private val refreshTracks: RefreshTracks,
    private val coverCache: CoverCache,
    private val meowmiMultiSourceRepository: MeowmiMultiSourceRepository,
    private val meowmiSourceHealthTracker: MeowmiSourceHealthTracker,
    private val meowmiDownloadOrchestrator: MeowmiDownloadOrchestrator,
    private val meowmiSynopsisFetcher: MeowmiSynopsisFetcher,
    private val meowmiReviewScoreFetcher: MeowmiReviewScoreFetcher,
    private val meowmiShelfRepository: MeowmiShelfRepository,
    private val meowmiVaultController: MeowmiVaultController,
    private val meowmiSimilarWorksFetcher: MeowmiSimilarWorksFetcher,
    private val getManga: GetManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val networkToLocalManga: NetworkToLocalManga,
    private val chapterFolder: MeowmiChapterFolder,
) : ViewModel() {

    private val subscriberGate = SubscriberGate()

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(mangaId: Long, isFromSource: Boolean): MangaViewModel
    }

    val snackbarHostState: SnackbarHostState = SnackbarHostState()

    private val successState: State.Success?
        get() = state.value as? State.Success

    val manga: Manga?
        get() = successState?.manga

    val source: Source?
        get() = successState?.source

    private val isFavorited: Boolean
        get() = manga?.favorite ?: false

    private val allChapters: List<ChapterList.Item>?
        get() = successState?.chapters

    private val filteredChapters: List<ChapterList.Item>?
        get() = successState?.processedChapters

    val chapterSwipeStartAction = libraryPreferences.swipeToEndAction.get()
    val chapterSwipeEndAction = libraryPreferences.swipeToStartAction.get()
    var autoTrackState = trackPreferences.autoUpdateTrackOnMarkRead.get()

    private val skipFiltered by readerPreferences.skipFiltered.asState(viewModelScope)

    val isUpdateIntervalEnabled =
        LibraryPreferences.MANGA_OUTSIDE_RELEASE_PERIOD in libraryPreferences.autoUpdateMangaRestrictions.get()

    private val selectedPositions: Array<Int> = arrayOf(-1, -1) // first and last selected index in list
    private val selectedChapterIds = MutableStateFlow(emptySet<Long>())

    private val dialog = MutableStateFlow<Dialog?>(null)

    private val isRefreshingData = MutableStateFlow(false)

    private val isFetchingSynopsis = MutableStateFlow(false)

    private val similarWorks = MutableStateFlow<List<SimilarWorkItem>>(emptyList())

    private val isLoadingSimilarWorks = MutableStateFlow(false)

    private var similarWorksJob: Job? = null

    private val downloadStates = MutableStateFlow(emptyMap<Long, Download.State>())

    // Progress ticks often, so only the download indicators that read it recompose instead of every tick rebuilding
    // the chapter list
    private val downloadProgress = mutableStateMapOf<Long, Int>()

    // A finished chapter leaves the queue, and its last status change can be lost with it, so its state is left to
    // the queried item once it's no longer queued
    private val queuedDownloadStates = combine(downloadStates, downloadManager.queueState) { states, queue ->
        val queuedChapterIds = queue.mapTo(HashSet()) { it.chapter.id }
        states.filterKeys { it in queuedChapterIds }
    }

    private val hideMissingChapters = libraryPreferences.hideMissingChapters.get()

    private var hasPromptedToAddBefore = false

    private val trackedMangaIds = MutableStateFlow(setOf(mangaId))

    /** Counts up when the chapters of a linked source change behind the flows this screen follows. */
    private val linkedSourcesRefresh = MutableStateFlow(0)

    private val _linkSearchState = MutableStateFlow(LinkSearchState())
    val linkSearchState: StateFlow<LinkSearchState> = _linkSearchState.asStateFlow()

    private val _primaryPromotionEvents = MutableSharedFlow<Long>(extraBufferCapacity = 1)
    val primaryPromotionEvents: SharedFlow<Long> = _primaryPromotionEvents.asSharedFlow()

    private var linkSearchJob: Job? = null

    private val defaultChapterFlagsJob = viewModelScope.launch {
        val manga = getMangaAndChapters.awaitManga(mangaId)
        if (!manga.favorite) {
            setMangaDefaultChapterFlags.await(manga)
        }
    }

    private val mangaAndChapters = combine(
        flow {
            // So an entry outside the library isn't shown with its old chapter settings first
            defaultChapterFlagsJob.join()
            emitAll(getMangaAndChapters.subscribe(mangaId, applyScanlatorFilter = true))
        }
            .distinctUntilChanged(),
        downloadCache.changes.pausedWhileUnsubscribed(),
        downloadManager.queueState.pausedWhileUnsubscribed(),
    ) { (manga, chapters), _, _ ->
        MangaAndChapters(
            manga = manga,
            source = sourceManager.getOrStub(manga.source),
            chapters = chapters.toChapterListItems(manga),
        )
    }

    private val multiSourceData = combine(
        mangaAndChapters,
        meowmiMultiSourceRepository.worksFlow,
        meowmiSourceHealthTracker.healthFlow,
        linkedSourcesRefresh,
    ) { primary, works, healthMap, _ ->
        buildMultiSourceUiData(primary, works, healthMap)
    }
        .onEach { data ->
            trackedMangaIds.value = data.linkedSources.mapTo(HashSet()) { it.mangaId }.ifEmpty { setOf(mangaId) }
        }
        .flowOn(Dispatchers.IO)

    private val chapterGroupChoice = chapterFolder.choiceAsFlow(mangaId).distinctUntilChanged()

    private val hideDecimalChapters = libraryPreferences.hideDecimalChaptersMangaIds
        .changes()
        .map { mangaId.toString() in it }
        .distinctUntilChanged()

    private val scanlators = combine(
        getAvailableScanlators.subscribe(mangaId).distinctUntilChanged(),
        getExcludedScanlators.subscribe(mangaId).distinctUntilChanged(),
        combine(chapterGroupChoice, hideDecimalChapters, ::Pair),
        ::Triple,
    )

    private val trackers = flow { emit(sourceManager.getOrStub(getMangaAndChapters.awaitManga(mangaId).source)) }
        .flatMapLatest { source ->
            combine(
                getTracks.subscribe(mangaId).catch { logcat(LogPriority.ERROR, it) },
                trackerManager.loggedInTrackersFlow(),
            ) { mangaTracks, loggedInTrackers ->
                // Show only if the service supports this manga's source
                val supportedTrackers = loggedInTrackers.filter { (it as? EnhancedTracker)?.accept(source) ?: true }
                val supportedTrackerIds = supportedTrackers.map { it.id }.toHashSet()
                val supportedTrackerTracks = mangaTracks.filter { it.trackerId in supportedTrackerIds }
                supportedTrackerTracks.size to supportedTrackers.isNotEmpty()
            }
        }
        .distinctUntilChanged()
        .onStart { emit(0 to false) }

    private val historyReadAtByChapterId = mangaAndChapters
        .flowOn(Dispatchers.IO)
        .combine(linkedSourcesRefresh) { _, _ ->
            try {
                getHistory.await(mangaId)
                    .associate { it.chapterId to (it.readAt?.toEpochMilliseconds() ?: Long.MIN_VALUE) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
        }
        .flowOn(Dispatchers.IO)

    private val similarWorksState = combine(
        similarWorks,
        isLoadingSimilarWorks,
        basePreferences.incognitoMode.changes(),
    ) { items, loading, incognito ->
        if (incognito) {
            emptyList<SimilarWorkItem>() to false
        } else {
            items to loading
        }
    }

    val state: StateFlow<State> = combine(
        combine(mangaAndChapters, multiSourceData, historyReadAtByChapterId, ::Triple),
        scanlators,
        trackers,
        combine(selectedChapterIds, queuedDownloadStates.pausedWhileUnsubscribed(), similarWorksState, ::Triple),
        combine(dialog, isRefreshingData, isFetchingSynopsis, ::Triple),
    ) {
            (mangaAndChapters, multiSource, historyByChapterId),
            (availableScanlators, excludedScanlators, chapterDisplayPrefs),
            (trackingCount, hasLoggedInTrackers),
            (selectedIds, downloads, similarState),
            (dialog, isRefreshingData, isFetchingSynopsis),
        ->
        val (groupChoice, hideDecimals) = chapterDisplayPrefs
        var chapterUploads = emptyMap<Long, List<ChapterList.Item>>()
        var chapterGroups = emptyList<MeowmiChapterGroups.GroupInfo>()
        var uploadCount = 0
        var hasGroupDuplicates = false
        val effectiveChapters = if (multiSource.linkedSources.size > 1) {
            val activeExcluded = excludedScanlators.intersect(availableScanlators)
            multiSource.unifiedChapters
                .filter { unified ->
                    activeExcluded.isEmpty() || unified.displayChapter.scanlator !in activeExcluded
                }
                .map { unified ->
                    val activeDownload = unified.variants.firstNotNullOfOrNull { downloads[it.chapter.id] }
                    val baseDownloadState = when {
                        activeDownload != null -> activeDownload
                        unified.isDownloadedAnywhere -> Download.State.DOWNLOADED
                        else -> Download.State.NOT_DOWNLOADED
                    }
                    ChapterList.Item(
                        chapter = unified.displayChapter,
                        downloadState = baseDownloadState,
                        selected = unified.displayChapter.id in selectedIds,
                    )
                }
        } else {
            val uploads = mangaAndChapters.chapters.map { item ->
                val downloadState = downloads[item.id]
                val selected = item.id in selectedIds
                if (downloadState == null && !selected) return@map item
                item.copy(
                    downloadState = downloadState ?: item.downloadState,
                    selected = selected,
                )
            }
            // Several translation groups uploading the same chapter are folded into one row per chapter
            val arrangement = MeowmiChapterGroups.arrange(uploads.map { it.toGroupUpload() }, groupChoice)
            chapterGroups = arrangement.groups
            uploadCount = arrangement.uploadCount
            hasGroupDuplicates = arrangement.hasGroupDuplicates
            if (arrangement.folded) {
                val uploadsById = uploads.associateBy { it.id }
                chapterUploads = arrangement.uploadsByShownId.mapValues { (_, ids) -> ids.mapNotNull(uploadsById::get) }
                arrangement.shownIds.mapNotNull(uploadsById::get)
            } else {
                uploads
            }
        }
        val lastReadChapter = selectLastReadChapter(
            chapters = effectiveChapters.map { it.chapter },
            historyReadAtByChapterId = historyByChapterId,
        )
        State.Success(
            manga = mangaAndChapters.manga,
            source = mangaAndChapters.source,
            isFromSource = isFromSource,
            chapters = effectiveChapters,
            lastReadChapter = lastReadChapter,
            availableScanlators = availableScanlators,
            excludedScanlators = excludedScanlators,
            chapterGroupChoice = groupChoice,
            chapterGroups = chapterGroups,
            uploadCount = uploadCount,
            hasGroupDuplicates = hasGroupDuplicates,
            chapterUploadsByChapterId = chapterUploads,
            trackingCount = trackingCount,
            hasLoggedInTrackers = hasLoggedInTrackers,
            isRefreshingData = isRefreshingData,
            isFetchingSynopsis = isFetchingSynopsis,
            similarWorks = similarState.first,
            isLoadingSimilarWorks = similarState.second,
            dialog = dialog,
            hideMissingChapters = hideMissingChapters,
            hideDecimalChapters = hideDecimals,
            unifiedWork = multiSource.unifiedWork,
            linkedSources = multiSource.linkedSources,
            unifiedChapters = multiSource.unifiedChapters,
            downloadMode = multiSource.downloadMode,
            checkAllSources = multiSource.checkAllSources,
            sourceNamesById = multiSource.sourceNamesById,
        )
    }
        // Composition would otherwise build these on first read, on the main thread, for every new state
        .onEach {
            it.processedChapters
            it.chapterListItems
            it.isAnySelected
            it.selectedChapters
            it.hasUnreadChapters
            it.hasReadChapters
            it.missingChapterCount
            it.unifiedChaptersByChapterId
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope + subscriberGate, subscriberGate.whileSubscribed(5.seconds), State.Loading)

    init {
        viewModelScope.launch(Dispatchers.Default) {
            downloadManager.statusFlow()
                .filter { it.manga.id in trackedMangaIds.value }
                .catch { logcat(LogPriority.ERROR, it) }
                .collect(::updateDownloadState)
        }
        viewModelScope.launch(Dispatchers.Default) {
            downloadManager.progressFlow()
                .filter { it.manga.id in trackedMangaIds.value }
                .catch { logcat(LogPriority.ERROR, it) }
                .collect { downloadProgress[it.chapter.id] = it.progress }
        }

        viewModelScope.launch(Dispatchers.Default) {
            var wasUnlocked = meowmiVaultController.isUnlocked.value
            meowmiVaultController.isUnlocked.drop(1).collect { unlocked ->
                if (wasUnlocked && !unlocked) {
                    similarWorksJob?.cancel()
                    similarWorks.value = emptyList()
                    isLoadingSimilarWorks.value = false
                }
                wasUnlocked = unlocked
            }
        }

        viewModelScope.launch(Dispatchers.Default) {
            basePreferences.incognitoMode.changes().collect { incognito ->
                if (incognito) {
                    similarWorksJob?.cancel()
                    similarWorks.value = emptyList()
                    isLoadingSimilarWorks.value = false
                }
            }
        }

        viewModelScope.launch {
            // The state loads the entry and its chapters anyway, so they aren't queried separately
            val loadedState = state.filterIsInstance<State.Success>().first()
            val manga = loadedState.manga
            loadSimilarWorks(manga)
            val needRefreshInfo = !manga.initialized
            // A title whose chapter positions were mixed by an earlier sync repairs itself here: reading
            // the list from the source again rewrites every position. Tried once per app session. Every
            // chapter of this title counts, including hidden groups, and none from a linked source.
            val chapterPositions = getChaptersByMangaId.await(manga.id).map { it.sourceOrder }
            val needOrderRepair = MeowmiChapterOrder.needsRepair(chapterPositions) &&
                chapterOrderRepairTried.add(manga.id)
            val needRefreshChapter = loadedState.chapters.isEmpty() || needOrderRepair

            markOtherUploadsOfReadChapters(loadedState)

            // Fetch info-chapters when needed
            if (needRefreshInfo || needRefreshChapter) {
                isRefreshingData.value = true
                fetchAllFromSource(
                    manga = manga,
                    manualFetch = false,
                    fetchDetails = needRefreshInfo,
                    fetchChapters = needRefreshChapter,
                )
                isRefreshingData.value = false
            } else if (manga.description.isNullOrBlank()) {
                triggerAutoSynopsisFetch(manga)
            }

            fetchChaptersOfEmptyLinkedSources(loadedState)
        }
    }

    /**
     * A source linked on another device arrives through sync as a bare entry with no chapters, so the
     * merged list would show nothing from it. Its chapters are read here when the title is opened, once
     * per app session; a source that cannot be reached is tried again after the app restarts.
     */
    private suspend fun fetchChaptersOfEmptyLinkedSources(state: State.Success) {
        val emptySources = state.linkedSources.filter { it.mangaId != mangaId && it.chapterCount == 0 }
        var fetchedAny = false
        for (linked in emptySources) {
            if (!linkedChapterFetchTried.add(linked.mangaId)) continue
            val linkedManga = getManga.await(linked.mangaId) ?: continue
            val update = updateMangaFromRemote(
                source = sourceManager.getOrStub(linkedManga.source),
                manga = linkedManga,
                fetchDetails = !linkedManga.initialized,
                fetchChapters = true,
                manualFetch = false,
            )
            val failure = update.exceptionOrNull()
            if (failure is CancellationException) throw failure
            if (failure != null) continue

            // Chapters already read on the title count as read on the source that just got its list.
            meowmiMultiSourceRepository.mirrorProgressWithPrimary(linked.mangaId)
            fetchedAny = true
        }
        if (fetchedAny) {
            linkedSourcesRefresh.update { it + 1 }
        }
    }

    private fun loadSimilarWorks(manga: Manga) {
        if (basePreferences.incognitoMode.get()) {
            similarWorks.value = emptyList()
            isLoadingSimilarWorks.value = false
            return
        }
        similarWorksJob?.cancel()
        similarWorksJob = viewModelScope.launch(Dispatchers.IO) {
            val vaultCategoryIds = meowmiShelfRepository.hiddenCategoryIds()
            val mangaCategoryIds = getCategories.await(manga.id).map { it.id }
            if (mangaCategoryIds.any { it in vaultCategoryIds }) {
                similarWorks.value = emptyList()
                isLoadingSimilarWorks.value = false
                return@launch
            }
            if (basePreferences.incognitoMode.get()) {
                similarWorks.value = emptyList()
                isLoadingSimilarWorks.value = false
                return@launch
            }

            isLoadingSimilarWorks.value = true
            try {
                val anilistId = getTracks.await(manga.id)
                    .firstOrNull { it.trackerId == trackerManager.aniList.id && it.remoteId > 0L }
                    ?.remoteId
                    ?.toInt()
                val rawItems = meowmiSimilarWorksFetcher.fetchSimilarWorks(
                    mangaId = manga.id,
                    title = manga.title,
                    anilistId = anilistId,
                )
                if (basePreferences.incognitoMode.get()) {
                    similarWorks.value = emptyList()
                    return@launch
                }
                val currentVaultIds = meowmiShelfRepository.hiddenCategoryIds()
                val nonVaultLibrary = getLibraryManga.await().filter { entry ->
                    entry.categories.none { it in currentVaultIds }
                }
                val visibleIds = nonVaultLibrary.mapTo(HashSet()) { it.id }
                val titleToId = HashMap<String, Long>(nonVaultLibrary.size)
                for (entry in nonVaultLibrary) {
                    val key = normalizeSimilarMatchTitle(entry.manga.title)
                    if (key.isNotEmpty() && key !in titleToId) {
                        titleToId[key] = entry.id
                    }
                }
                similarWorks.value = rawItems.map { item ->
                    item.copy(
                        libraryMangaId = matchSimilarWorkToLibraryId(
                            item = item,
                            visibleLibraryIds = visibleIds,
                            visibleTitleToMangaId = titleToId,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed loading similar works for manga=${manga.id}" }
                similarWorks.value = emptyList()
            } finally {
                isLoadingSimilarWorks.value = false
            }
        }
    }

    private fun triggerAutoSynopsisFetch(manga: Manga) {
        if (!manga.description.isNullOrBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            meowmiSynopsisFetcher.fetchAndApplyIfMissing(manga)
        }
    }

    fun fetchSynopsisFromTrackers() {
        if (isFetchingSynopsis.value) return
        val targetManga = successState?.manga ?: return
        viewModelScope.launch(Dispatchers.IO) {
            isFetchingSynopsis.value = true
            try {
                val result = meowmiSynopsisFetcher.fetchAndApplyManual(targetManga)
                val message = when (result) {
                    is SynopsisFetchResult.Updated -> {
                        context.stringResource(MR.strings.meowmi_synopsis_updated, result.source)
                    }
                    SynopsisFetchResult.NotFound -> {
                        context.stringResource(MR.strings.meowmi_synopsis_not_found)
                    }
                    is SynopsisFetchResult.Error -> {
                        context.stringResource(MR.strings.meowmi_synopsis_error, result.message)
                    }
                    SynopsisFetchResult.Skipped -> null
                }
                if (message != null) {
                    viewModelScope.launch {
                        snackbarHostState.showSnackbar(message = message)
                    }
                }
            } finally {
                isFetchingSynopsis.value = false
            }
        }
    }

    fun fetchAllFromSource(manualFetch: Boolean = true) {
        viewModelScope.launch {
            isRefreshingData.value = true
            fetchAllFromSource(
                manga = getMangaAndChapters.awaitManga(mangaId),
                manualFetch = manualFetch,
                fetchDetails = true,
                fetchChapters = true,
            )
            isRefreshingData.value = false
        }
    }

    private suspend fun fetchAllFromSource(
        manga: Manga,
        manualFetch: Boolean,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ) {
        try {
            val update = updateMangaFromRemote(
                source = sourceManager.getOrStub(manga.source),
                manga = manga,
                fetchDetails = fetchDetails,
                fetchChapters = fetchChapters,
                manualFetch = manualFetch,
            )
                .getOrThrow()

            if (manualFetch) {
                downloadNewChapters(update.newChapters)
            }
            val latestManga = getMangaAndChapters.awaitManga(manga.id)
            if (latestManga.description.isNullOrBlank()) {
                triggerAutoSynopsisFetch(latestManga)
            }
        } catch (_: CancellationException) {
            // ignore
        } catch (e: Exception) {
            val message = if (e is NoChaptersException) {
                context.stringResource(MR.strings.no_chapters_error)
            } else {
                logcat(LogPriority.ERROR, e)
                with(context) { e.formattedMessage }
            }

            viewModelScope.launch {
                snackbarHostState.showSnackbar(message = message)
            }
        }
    }

    // Manga info - start

    fun toggleFavorite() {
        toggleFavorite(
            onRemoved = {
                viewModelScope.launch {
                    if (!hasDownloads()) return@launch
                    val result = snackbarHostState.showSnackbar(
                        message = context.stringResource(MR.strings.delete_downloads_for_manga),
                        actionLabel = context.stringResource(MR.strings.action_delete),
                        withDismissAction = true,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        deleteDownloads()
                    }
                }
            },
        )
    }

    /**
     * Update favorite status of manga, (removes / adds) manga (to / from) library.
     */
    fun toggleFavorite(
        onRemoved: () -> Unit,
        checkDuplicate: Boolean = true,
    ) {
        val state = successState ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val manga = state.manga

            if (isFavorited) {
                // Remove from library
                if (updateManga.awaitUpdateFavorite(manga.id, false)) {
                    manga.removeCovers(coverCache)
                    onRemoved()
                }
            } else {
                // Add to library
                // First, check if duplicate exists if callback is provided
                if (checkDuplicate) {
                    val duplicates = getDuplicateLibraryManga(manga)

                    if (duplicates.isNotEmpty()) {
                        dialog.value = Dialog.DuplicateManga(manga, duplicates)
                        return@launch
                    }
                }

                // Now check if user previously set a non-Default category
                val categories = getCategories()
                val defaultCategoryId = libraryPreferences.defaultCategory.get().toLong()
                val defaultCategory = categories.find { it.id == defaultCategoryId && it.id != 0L }
                when {
                    // Explicit non-Default category configured
                    defaultCategory != null -> {
                        val result = updateManga.awaitUpdateFavorite(manga.id, true)
                        if (!result) return@launch
                        setMangaCategories.await(manga.id, listOf(defaultCategory.id))
                        triggerAutoReviewScoreFetch(manga, targetCategoryIds = listOf(defaultCategory.id))
                        // Finally match with enhanced tracking when available
                        appScope.launch { addTracks.bindEnhancedTrackers(manga, state.source) }
                    }

                    // Never silently add to Default (0L) or when no custom categories exist
                    else -> showChangeCategoryDialog()
                }
            }
        }
    }

    fun showRemoveFromLibraryDialog() {
        if (successState?.manga?.favorite == true) dialog.value = Dialog.RemoveFromLibrary
    }

    fun showChangeCategoryDialog() {
        val manga = successState?.manga ?: return
        viewModelScope.launch {
            val categories = getCategories()
            val selection = getMangaCategoryIds(manga)
            dialog.value = Dialog.ChangeCategory(
                manga = manga,
                initialSelection = categories.mapAsCheckboxState { it.id in selection },
            )
        }
    }

    fun showSetFetchIntervalDialog() {
        val manga = successState?.manga ?: return
        dialog.value = Dialog.SetFetchInterval(manga)
    }

    fun setFetchInterval(manga: Manga, interval: Int) {
        viewModelScope.launch {
            updateManga.awaitUpdateFetchInterval(
                // Custom intervals are negative
                manga.copy(fetchInterval = -interval),
            )
        }
    }

    /**
     * Returns true if the manga has any downloads.
     */
    private fun hasDownloads(): Boolean {
        val manga = successState?.manga ?: return false
        return downloadManager.getDownloadCount(manga) > 0
    }

    /**
     * Deletes all the downloads for the manga.
     */
    private fun deleteDownloads() {
        val state = successState ?: return
        appScope.launch { downloadManager.deleteManga(state.manga, state.source) }
    }

    /**
     * Get user categories.
     *
     * @return List of categories, not including the default category
     */
    suspend fun getCategories(): List<Category> {
        return getCategories.await().filterNot { it.isSystemCategory }
    }

    /**
     * Gets the category id's the manga is in, if the manga is not in a category, returns the default id.
     *
     * @param manga the manga to get categories from.
     * @return Array of category ids the manga is in, if none returns default id
     */
    private suspend fun getMangaCategoryIds(manga: Manga): List<Long> {
        return getCategories.await(manga.id)
            .map { it.id }
    }

    fun moveMangaToCategoriesAndAddToLibrary(manga: Manga, categories: List<Long>) {
        val validCategoryIds = categories.filter { it > 0L }.distinct()
        if (validCategoryIds.isEmpty()) {
            showChangeCategoryDialog()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            setMangaCategories.await(manga.id, validCategoryIds)
            if (manga.favorite) return@launch
            val added = updateManga.awaitUpdateFavorite(manga.id, true)
            if (added) {
                triggerAutoReviewScoreFetch(manga, targetCategoryIds = validCategoryIds)
                val currentSource = successState?.source ?: sourceManager.getOrStub(manga.source)
                appScope.launch { addTracks.bindEnhancedTrackers(manga, currentSource) }
            }
        }
    }

    private fun triggerAutoReviewScoreFetch(manga: Manga, targetCategoryIds: List<Long>) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val hiddenCategoryIds = meowmiShelfRepository.hiddenCategoryIds()
                if (hiddenCategoryIds.isNotEmpty()) {
                    val inHiddenTarget = targetCategoryIds.any { it in hiddenCategoryIds }
                    val inHiddenSaved = getCategories.await(manga.id).any { it.id in hiddenCategoryIds }
                    if (inHiddenTarget || inHiddenSaved) return@launch
                }
                meowmiReviewScoreFetcher.fetchScores(manga, includeReview = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Keep Add to Library non-blocking and silent on score fetch errors.
            }
        }
    }

    fun createCategory(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val existingMatch = getCategories().firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
            val createdCategory = if (existingMatch != null) {
                existingMatch
            } else {
                when (createCategoryWithName.await(trimmed)) {
                    is CreateCategoryWithName.Result.Success -> {
                        getCategories().firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
                    }
                    is CreateCategoryWithName.Result.InternalError -> {
                        snackbarHostState.showSnackbar(context.stringResource(MR.strings.internal_error))
                        return@launch
                    }
                }
            }
            val currentDialog = dialog.value
            if (currentDialog is Dialog.ChangeCategory) {
                val refreshedCategories = getCategories()
                val selectedIds = currentDialog.initialSelection
                    .filter { it is CheckboxState.State.Checked || it is CheckboxState.TriState.Include }
                    .mapTo(mutableSetOf()) { it.value.id }
                if (createdCategory != null) {
                    selectedIds.add(createdCategory.id)
                }
                dialog.value = currentDialog.copy(
                    initialSelection = refreshedCategories.mapAsCheckboxState { it.id in selectedIds },
                )
            }
        }
    }

    /**
     * Move the given manga to categories.
     *
     * @param categories the selected categories.
     */
    private fun moveMangaToCategories(categories: List<Category>) {
        val categoryIds = categories.map { it.id }
        moveMangaToCategory(categoryIds)
    }

    private fun moveMangaToCategory(categoryIds: List<Long>) {
        viewModelScope.launch {
            setMangaCategories.await(mangaId, categoryIds)
        }
    }

    /**
     * Move the given manga to the category.
     *
     * @param category the selected category, or null for default category.
     */
    private fun moveMangaToCategory(category: Category?) {
        moveMangaToCategories(listOfNotNull(category))
    }

    // Manga info - end

    // Chapters list - start

    private fun updateDownloadState(download: Download) {
        val chapterId = download.chapter.id
        downloadStates.update {
            // Terminal states are derived by the queried item itself, so drop the override instead
            // of letting it outlive reality, e.g. showing a since deleted chapter as downloaded.
            if (download.status == Download.State.NOT_DOWNLOADED || download.status == Download.State.DOWNLOADED) {
                it - chapterId
            } else {
                it + (chapterId to download.status)
            }
        }
        if (download.status == Download.State.DOWNLOADING) {
            downloadProgress[chapterId] = download.progress
        } else {
            downloadProgress.remove(chapterId)
        }
    }

    fun getDownloadProgress(chapterId: Long): Int {
        downloadProgress[chapterId]?.let { return it }
        val unified = successState?.unifiedChaptersByChapterId?.get(chapterId) ?: return 0
        return unified.variants.firstNotNullOfOrNull { downloadProgress[it.chapter.id] } ?: 0
    }

    private fun List<Chapter>.toChapterListItems(manga: Manga): List<ChapterList.Item> {
        val isLocal = manga.isLocal()
        val queuedDownloads = if (isLocal) emptyMap() else downloadManager.getQueuedDownloadsByChapterId()
        val downloadedChapterIds = if (isLocal) emptySet() else downloadManager.getDownloadedChapterIds(this, manga)
        return map { chapter ->
            val activeDownload = queuedDownloads[chapter.id]
            val downloaded = isLocal || chapter.id in downloadedChapterIds
            val downloadState = when {
                activeDownload != null -> activeDownload.status
                downloaded -> Download.State.DOWNLOADED
                else -> Download.State.NOT_DOWNLOADED
            }

            ChapterList.Item(
                chapter = chapter,
                downloadState = downloadState,
            )
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.ChapterSwipeAction.Disabled]
     */
    fun chapterSwipe(chapterItem: ChapterList.Item, swipeAction: LibraryPreferences.ChapterSwipeAction) {
        viewModelScope.launch {
            executeChapterSwipeAction(chapterItem, swipeAction)
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.ChapterSwipeAction.Disabled]
     */
    private fun executeChapterSwipeAction(
        chapterItem: ChapterList.Item,
        swipeAction: LibraryPreferences.ChapterSwipeAction,
    ) {
        val chapter = chapterItem.chapter
        when (swipeAction) {
            LibraryPreferences.ChapterSwipeAction.ToggleRead -> {
                markChaptersRead(listOf(chapter), !chapter.read)
            }
            LibraryPreferences.ChapterSwipeAction.ToggleBookmark -> {
                bookmarkChapters(listOf(chapter), !chapter.bookmark)
            }
            LibraryPreferences.ChapterSwipeAction.Download -> {
                val downloadAction: ChapterDownloadAction = when (chapterItem.downloadState) {
                    Download.State.ERROR,
                    Download.State.NOT_DOWNLOADED,
                    -> ChapterDownloadAction.START_NOW
                    Download.State.QUEUE,
                    Download.State.DOWNLOADING,
                    -> ChapterDownloadAction.CANCEL
                    Download.State.DOWNLOADED -> ChapterDownloadAction.DELETE
                }
                runChapterDownloadActions(
                    items = listOf(chapterItem),
                    action = downloadAction,
                )
            }
            LibraryPreferences.ChapterSwipeAction.Disabled -> throw IllegalStateException()
        }
    }

    /**
     * A chapter read in one group's upload is finished, so the other groups' uploads of it are marked
     * read too. Otherwise the uploads folded away keep counting as unread and come up as the next chapter.
     */
    private fun markOtherUploadsOfReadChapters(state: State.Success) {
        val uploads = state.chapterUploadsByChapterId.values.flatten()
        if (uploads.isEmpty()) return
        val unreadIds = MeowmiChapterGroups.unreadUploadsOfReadChapters(uploads.map { it.toGroupUpload() }).toSet()
        if (unreadIds.isEmpty()) return
        val chapters = uploads.filter { it.id in unreadIds }.map { it.chapter }
        appScope.launch {
            setReadStatus.await(read = true, chapters = chapters.toTypedArray())
        }
    }

    fun setChapterGroupChoice(choice: String) {
        appScope.launch { chapterFolder.setChoice(mangaId, choice) }
    }

    /**
     * Returns the next unread chapter or null if everything is read.
     */
    fun getNextUnreadChapter(): Chapter? {
        val successState = successState ?: return null
        val sourceChapters = if (successState.hideDecimalChapters) {
            successState.chapters.filterNot {
                DecimalChapterFilter.isDecimalChapter(it.chapter.chapterNumber, it.chapter.name)
            }
        } else {
            successState.chapters
        }
        return sourceChapters.getNextUnread(successState.manga)
    }

    private fun getUnreadChapters(): List<Chapter> {
        val chapterItems = if (skipFiltered) filteredChapters.orEmpty() else allChapters.orEmpty()
        return chapterItems
            .filter { (chapter, dlStatus) -> !chapter.read && dlStatus == Download.State.NOT_DOWNLOADED }
            .map { it.chapter }
    }

    private fun getUnreadChaptersSorted(): List<Chapter> {
        val manga = successState?.manga ?: return emptyList()
        val chaptersSorted = getUnreadChapters().sortedWith(getChapterSort(manga))
        return if (manga.sortDescending()) chaptersSorted.reversed() else chaptersSorted
    }

    private fun getBookmarkedChapters(): List<Chapter> {
        val chapterItems = if (skipFiltered) filteredChapters.orEmpty() else allChapters.orEmpty()
        return chapterItems
            .filter { (chapter, dlStatus) -> chapter.bookmark && dlStatus == Download.State.NOT_DOWNLOADED }
            .map { it.chapter }
    }

    private fun startDownload(
        chapters: List<Chapter>,
        startNow: Boolean,
    ) {
        if (successState == null) return
        val startNowId = if (startNow) chapters.singleOrNull()?.id ?: return else null

        viewModelScope.launch {
            // The queueing outlives the screen, the add to library prompt doesn't
            appScope.launch {
                if (startNowId != null) {
                    downloadManager.startDownloadNow(startNowId)
                } else {
                    downloadChapters(chapters)
                }
            }.join()
            if (startNowId == null) toggleAllSelection(false)

            if (!isFavorited && !hasPromptedToAddBefore) {
                hasPromptedToAddBefore = true
                val result = snackbarHostState.showSnackbar(
                    message = context.stringResource(MR.strings.snack_add_to_library),
                    actionLabel = context.stringResource(MR.strings.action_add),
                    withDismissAction = true,
                )
                if (result == SnackbarResult.ActionPerformed && !isFavorited) {
                    toggleFavorite()
                }
            }
        }
    }

    fun runChapterDownloadActions(
        items: List<ChapterList.Item>,
        action: ChapterDownloadAction,
    ) {
        when (action) {
            ChapterDownloadAction.START -> {
                startDownload(items.map { it.chapter }, false)
                if (items.any { it.downloadState == Download.State.ERROR }) {
                    downloadManager.startDownloads()
                }
            }
            ChapterDownloadAction.START_NOW -> {
                val chapter = items.singleOrNull()?.chapter ?: return
                startDownload(listOf(chapter), true)
            }
            ChapterDownloadAction.CANCEL -> {
                val chapterId = items.singleOrNull()?.id ?: return
                cancelDownload(chapterId)
            }
            ChapterDownloadAction.DELETE -> {
                deleteChapters(items.map { it.chapter })
            }
        }
    }

    fun runDownloadAction(action: DownloadAction) {
        val chaptersToDownload = when (action) {
            DownloadAction.NEXT_1_CHAPTER -> getUnreadChaptersSorted().take(1)
            DownloadAction.NEXT_5_CHAPTERS -> getUnreadChaptersSorted().take(5)
            DownloadAction.NEXT_10_CHAPTERS -> getUnreadChaptersSorted().take(10)
            DownloadAction.NEXT_25_CHAPTERS -> getUnreadChaptersSorted().take(25)
            DownloadAction.UNREAD_CHAPTERS -> getUnreadChapters()
            DownloadAction.BOOKMARKED_CHAPTERS -> getBookmarkedChapters()
        }
        if (chaptersToDownload.isNotEmpty()) {
            startDownload(chaptersToDownload, false)
        }
    }

    private fun cancelDownload(chapterId: Long) {
        val unified = successState?.unifiedChaptersByChapterId?.get(chapterId)
        val activeDownload = downloadManager.getQueuedDownloadOrNull(chapterId)
            ?: unified?.variants?.firstNotNullOfOrNull { downloadManager.getQueuedDownloadOrNull(it.chapter.id) }
            ?: return
        viewModelScope.launch {
            downloadManager.cancelQueuedDownloads(listOf(activeDownload))
            updateDownloadState(activeDownload.apply { status = Download.State.NOT_DOWNLOADED })
        }
    }

    fun markPreviousChapterRead(pointer: Chapter) {
        val manga = successState?.manga ?: return
        val chapters = filteredChapters.orEmpty().map { it.chapter }
        val prevChapters = if (manga.sortDescending()) chapters.asReversed() else chapters
        val pointerPos = prevChapters.indexOf(pointer)
        if (pointerPos != -1) markChaptersRead(prevChapters.take(pointerPos), true)
    }

    /**
     * Mark the selected chapter list as read/unread.
     * @param rows the list of selected chapters.
     * @param read whether to mark chapters as read or unread.
     */
    fun markChaptersRead(rows: List<Chapter>, read: Boolean) {
        toggleAllSelection(false)
        if (rows.isEmpty()) return
        // A row standing for several groups' uploads of one chapter marks all of them
        val chapters = successState?.withOtherUploads(rows) ?: rows
        viewModelScope.launch {
            // The read state is written even if the screen closes, the tracking prompt isn't
            appScope.launch {
                setReadStatus.await(
                    read = read,
                    chapters = chapters.toTypedArray(),
                )
                if (successState?.isMultiSourceMode == true) {
                    for (chapter in chapters) {
                        if (chapter.isRecognizedNumber) {
                            meowmiMultiSourceRepository.syncReadProgressAcrossWork(
                                sourceMangaId = chapter.mangaId,
                                chapterNumber = chapter.chapterNumber,
                                read = read,
                                lastPageRead = if (read) chapter.lastPageRead.toLong() else 0L,
                            )
                        }
                    }
                }
            }.join()

            if (!read || successState?.hasLoggedInTrackers == false || autoTrackState == AutoTrackState.NEVER) {
                return@launch
            }

            refreshTrackers()

            val tracks = getTracks.await(mangaId)
            val maxChapterNumber = chapters.maxOf { it.chapterNumber }
            val shouldPromptTrackingUpdate = tracks.any { track -> maxChapterNumber > track.lastChapterRead }

            if (!shouldPromptTrackingUpdate) return@launch
            if (autoTrackState == AutoTrackState.ALWAYS) {
                trackChapter.await(context, mangaId, maxChapterNumber)
                context.toast(context.stringResource(MR.strings.trackers_updated_summary, maxChapterNumber.toInt()))
                return@launch
            }

            val result = snackbarHostState.showSnackbar(
                message = context.stringResource(MR.strings.confirm_tracker_update, maxChapterNumber.toInt()),
                actionLabel = context.stringResource(MR.strings.action_ok),
                duration = SnackbarDuration.Short,
                withDismissAction = true,
            )

            if (result == SnackbarResult.ActionPerformed) {
                trackChapter.await(context, mangaId, maxChapterNumber)
            }
        }
    }

    private suspend fun refreshTrackers() {
        refreshTracks.await(mangaId)
            .filter { it.first != null }
            .forEach { (track, e) ->
                logcat(LogPriority.ERROR, e) {
                    "Failed to refresh track data mangaId=$mangaId for service ${track!!.id}"
                }
                withContext(Dispatchers.Main) {
                    context.toast(
                        context.stringResource(
                            MR.strings.track_error,
                            track!!.name,
                            e.message ?: "",
                        ),
                    )
                }
            }
    }

    /**
     * Downloads the given list of chapters with the manager.
     * @param chapters the list of chapters to download.
     */
    private suspend fun downloadChapters(chapters: List<Chapter>) {
        val state = successState ?: return
        if (state.isMultiSourceMode) {
            val unifiedById = state.unifiedChaptersByChapterId
            val unifiedTargets = chapters.mapNotNull { unifiedById[it.id] }
            val unmatched = chapters.filter { it.id !in unifiedById }
            if (unifiedTargets.isNotEmpty()) {
                meowmiDownloadOrchestrator.downloadUnifiedChapters(
                    primaryManga = state.manga,
                    chapters = unifiedTargets,
                    mode = state.downloadMode,
                )
            }
            if (unmatched.isNotEmpty()) {
                downloadManager.downloadChapters(state.manga, unmatched)
            }
        } else {
            downloadManager.downloadChapters(state.manga, chapters)
        }
    }

    /**
     * Bookmarks the given list of chapters.
     * @param chapters the list of chapters to bookmark.
     */
    fun bookmarkChapters(chapters: List<Chapter>, bookmarked: Boolean) {
        viewModelScope.launch {
            chapters
                .filterNot { it.bookmark == bookmarked }
                .map { ChapterUpdate(it.id) { bookmark = bookmarked } }
                .let { updateChapter.awaitAll(it) }
            if (successState?.isMultiSourceMode == true) {
                for (chapter in chapters) {
                    if (chapter.isRecognizedNumber) {
                        meowmiMultiSourceRepository.syncReadProgressAcrossWork(
                            sourceMangaId = chapter.mangaId,
                            chapterNumber = chapter.chapterNumber,
                            read = chapter.read,
                            lastPageRead = chapter.lastPageRead.toLong(),
                            bookmark = bookmarked,
                        )
                    }
                }
            }
        }
        toggleAllSelection(false)
    }

    /**
     * Deletes the given list of chapter.
     *
     * @param chapters the list of chapters to delete.
     */
    fun deleteChapters(chapters: List<Chapter>) {
        val state = successState ?: return
        // Outlives the screen, which the delete dialog usually closes along with
        appScope.launch {
            try {
                if (state.isMultiSourceMode) {
                    val unifiedById = state.unifiedChaptersByChapterId
                    val grouped = chapters
                        .flatMap { ch ->
                            val unified = unifiedById[ch.id]
                            val downloadedVariants = unified?.variants?.filter { it.isDownloaded }.orEmpty()
                            if (downloadedVariants.isNotEmpty()) {
                                downloadedVariants.map { it.mangaId to it.chapter }
                            } else {
                                listOf(ch.mangaId to ch)
                            }
                        }
                        .groupBy({ it.first }, { it.second })

                    for ((targetMangaId, targetChapters) in grouped) {
                        val targetManga = if (targetMangaId == state.manga.id) {
                            state.manga
                        } else {
                            getManga.await(targetMangaId) ?: continue
                        }
                        val targetSource = sourceManager.getOrStub(targetManga.source)
                        downloadManager.deleteChapters(targetChapters, targetManga, targetSource)
                    }
                } else {
                    downloadManager.deleteChapters(chapters, state.manga, state.source)
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    // Multi-source actions - start

    private suspend fun buildMultiSourceUiData(
        primary: MangaAndChapters,
        works: Map<Long, UnifiedWork>,
        healthMap: Map<Long, SourceHealthRecord>,
    ): MultiSourceUiData {
        val work = works.values.firstOrNull { candidate ->
            candidate.primaryMangaId == mangaId || candidate.sources.any { it.mangaId == mangaId }
        }
        val orderedLinks = if (work != null && work.sources.size > 1) {
            work.sources.sortedBy { it.priority }
        } else {
            listOf(
                WorkSourceLink(
                    workId = work?.workId ?: 0L,
                    mangaId = mangaId,
                    sourceId = primary.manga.source,
                    priority = 0,
                ),
            )
        }

        val chaptersByMangaId = HashMap<Long, List<Chapter>>(orderedLinks.size)
        val downloadedIdsByMangaId = HashMap<Long, Set<Long>>(orderedLinks.size)
        val sourceNamesById = HashMap<Long, String>(orderedLinks.size)
        val linkedSources = ArrayList<LinkedSourceUi>(orderedLinks.size)

        for ((idx, link) in orderedLinks.withIndex()) {
            val linkSource = sourceManager.getOrStub(link.sourceId)
            val sourceName = linkSource.getNameForMangaInfo()
                .ifBlank { linkSource.name.ifBlank { link.sourceId.toString() } }
            sourceNamesById[link.sourceId] = sourceName

            val (linkManga, linkChapters) = if (link.mangaId == mangaId) {
                primary.manga to primary.chapters.map { it.chapter }
            } else {
                val secManga = getManga.await(link.mangaId)
                val secChapters = if (secManga != null) getChaptersByMangaId.await(link.mangaId) else emptyList()
                secManga to secChapters
            }

            val downloadedIds = if (linkManga != null && !linkManga.isLocal()) {
                downloadManager.getDownloadedChapterIds(linkChapters, linkManga)
            } else {
                emptySet()
            }

            chaptersByMangaId[link.mangaId] = linkChapters
            downloadedIdsByMangaId[link.mangaId] = downloadedIds

            linkedSources.add(
                LinkedSourceUi(
                    mangaId = link.mangaId,
                    sourceId = link.sourceId,
                    sourceName = sourceName,
                    priority = idx,
                    health = healthMap[link.sourceId],
                    chapterCount = linkChapters.size,
                    downloadedCount = downloadedIds.size,
                ),
            )
        }

        val unifiedChapters = if (orderedLinks.size > 1) {
            MeowmiMultiSourceRepository.mergeChapters(
                orderedLinks = orderedLinks,
                chaptersByMangaId = chaptersByMangaId,
                downloadedChapterIdsByMangaId = downloadedIdsByMangaId,
            )
        } else {
            emptyList()
        }

        return MultiSourceUiData(
            unifiedWork = work,
            linkedSources = linkedSources,
            unifiedChapters = unifiedChapters,
            downloadMode = work?.downloadMode ?: DownloadMode.WATERFALL_FAILOVER,
            checkAllSources = work?.checkAllSources ?: false,
            sourceNamesById = sourceNamesById,
        )
    }

    fun searchSourcesToLink(query: String) {
        val trimmed = query.trim()
        linkSearchJob?.cancel()
        if (trimmed.isBlank()) {
            _linkSearchState.value = LinkSearchState(query = "")
            return
        }

        linkSearchJob = viewModelScope.launch(Dispatchers.IO) {
            _linkSearchState.value = LinkSearchState(
                query = trimmed,
                isSearching = true,
                hasSearched = true,
            )

            try {
                val linkedSourceIds = successState?.linkedSources?.mapTo(HashSet()) { it.sourceId }
                    ?: setOfNotNull(successState?.manga?.source)
                val candidates = sourceManager.getOnlineSources()
                    .filter { it.id !in linkedSourceIds }

                if (candidates.isEmpty()) {
                    _linkSearchState.update {
                        it.copy(isSearching = false, results = emptyList())
                    }
                    return@launch
                }

                val semaphore = Semaphore(LINK_SEARCH_CONCURRENCY)
                val matches = coroutineScope {
                    candidates.map { onlineSource ->
                        async {
                            semaphore.withPermit {
                                try {
                                    val page = withTimeout(LINK_SEARCH_TIMEOUT_MS) {
                                        onlineSource.getSearchManga(1, trimmed, onlineSource.getFilterList())
                                    }
                                    meowmiSourceHealthTracker.recordSuccess(onlineSource.id)
                                    val sourceLabel = onlineSource.getNameForMangaInfo()
                                        .ifBlank { onlineSource.name.ifBlank { onlineSource.id.toString() } }
                                    page.mangas
                                        .distinctBy { it.url }
                                        .take(MAX_RESULTS_PER_SOURCE)
                                        .map { sManga ->
                                            LinkCandidateUi(
                                                sourceId = onlineSource.id,
                                                sourceName = sourceLabel,
                                                sManga = sManga,
                                            )
                                        }
                                } catch (e: TimeoutCancellationException) {
                                    meowmiSourceHealthTracker.recordFailure(onlineSource.id, e)
                                    emptyList()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    meowmiSourceHealthTracker.recordFailure(onlineSource.id, e)
                                    emptyList()
                                }
                            }
                        }
                    }.awaitAll().flatten()
                }

                val normalizedQuery = trimmed.lowercase()
                val sortedMatches = matches.sortedByDescending { candidate ->
                    val title = candidate.sManga.title.lowercase()
                    when {
                        title == normalizedQuery -> 3
                        title.startsWith(normalizedQuery) -> 2
                        title.contains(normalizedQuery) -> 1
                        else -> 0
                    }
                }

                _linkSearchState.update {
                    it.copy(
                        isSearching = false,
                        hasSearched = true,
                        results = sortedMatches,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed searching sources to link" }
                _linkSearchState.update {
                    it.copy(
                        isSearching = false,
                        hasSearched = true,
                        error = context.getString(R.string.meowmi_manga_search_failed),
                    )
                }
            }
        }
    }

    fun linkCandidateSource(sourceId: Long, sManga: SManga) {
        val candidateKey = "$sourceId:${sManga.url}"
        if (_linkSearchState.value.linkingKey != null) return

        viewModelScope.launch(Dispatchers.IO) {
            _linkSearchState.update { it.copy(linkingKey = candidateKey, error = null) }
            try {
                val persisted = networkToLocalManga(sManga.toDomainManga(sourceId))
                val targetSource = sourceManager.getOrStub(sourceId)
                try {
                    updateMangaFromRemote(
                        source = targetSource,
                        manga = persisted,
                        fetchDetails = true,
                        fetchChapters = true,
                        manualFetch = true,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Chapter sync failed while linking sourceId=$sourceId" }
                }

                meowmiMultiSourceRepository.linkSource(
                    primaryMangaId = mangaId,
                    secondaryMangaId = persisted.id,
                    secondarySourceId = sourceId,
                )

                val sourceLabel = targetSource.getNameForMangaInfo()
                    .ifBlank { targetSource.name.ifBlank { sourceId.toString() } }
                _linkSearchState.update { state ->
                    state.copy(
                        linkingKey = null,
                        results = state.results.filterNot { it.sourceId == sourceId },
                    )
                }
                snackbarHostState.showSnackbar(
                    message = context.getString(R.string.meowmi_manga_link_success, sourceLabel),
                )
            } catch (e: CancellationException) {
                _linkSearchState.update { it.copy(linkingKey = null) }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to link candidate sourceId=$sourceId" }
                _linkSearchState.update {
                    it.copy(
                        linkingKey = null,
                        error = context.getString(R.string.meowmi_manga_link_failed),
                    )
                }
            }
        }
    }

    fun moveLinkedSource(index: Int, delta: Int) {
        val state = successState ?: return
        val work = state.unifiedWork ?: return
        val current = state.linkedSources
        val targetIndex = index + delta
        if (index !in current.indices || targetIndex !in current.indices) return

        val reordered = current.toMutableList()
        val moved = reordered.removeAt(index)
        reordered.add(targetIndex, moved)
        val reorderedIds = reordered.map { it.mangaId }

        viewModelScope.launch(Dispatchers.IO) {
            val updated = meowmiMultiSourceRepository.reorderSources(work.workId, reorderedIds) ?: return@launch
            if (updated.primaryMangaId != mangaId) {
                val newPrimaryName = reordered
                    .firstOrNull { it.mangaId == updated.primaryMangaId }
                    ?.sourceName
                    .orEmpty()
                if (newPrimaryName.isNotBlank()) {
                    withContext(Dispatchers.Main) {
                        context.toast(context.getString(R.string.meowmi_manga_promoted_primary, newPrimaryName))
                    }
                }
                _primaryPromotionEvents.tryEmit(updated.primaryMangaId)
            }
        }
    }

    fun unlinkLinkedSource(targetMangaId: Long) {
        val state = successState ?: return
        val work = state.unifiedWork ?: return
        val removedName = state.linkedSources.firstOrNull { it.mangaId == targetMangaId }?.sourceName.orEmpty()
        val remainingFirstId = state.linkedSources.firstOrNull { it.mangaId != targetMangaId }?.mangaId

        viewModelScope.launch(Dispatchers.IO) {
            meowmiMultiSourceRepository.unlinkSource(work.workId, targetMangaId)
            if (removedName.isNotBlank()) {
                withContext(Dispatchers.Main) {
                    context.toast(context.getString(R.string.meowmi_manga_unlink_success, removedName))
                }
            }
            if (targetMangaId == mangaId && remainingFirstId != null) {
                _primaryPromotionEvents.tryEmit(remainingFirstId)
            }
        }
    }

    fun setDownloadMode(mode: DownloadMode) {
        val work = successState?.unifiedWork ?: return
        viewModelScope.launch(Dispatchers.IO) {
            meowmiMultiSourceRepository.setDownloadMode(work.workId, mode)
        }
    }

    fun setCheckAllSources(enabled: Boolean) {
        val work = successState?.unifiedWork ?: return
        viewModelScope.launch(Dispatchers.IO) {
            meowmiMultiSourceRepository.setCheckAllSources(work.workId, enabled)
        }
    }

    fun openUnifiedChapter(
        context: Context,
        unifiedChapter: UnifiedChapter,
        preferredVariant: ChapterVariant? = null,
    ) {
        val dlMangaId = unifiedChapter.downloadedMangaId
        val dlChapterId = unifiedChapter.downloadedChapterId
        val targetMangaId: Long
        val targetChapterId: Long
        when {
            preferredVariant != null -> {
                targetMangaId = preferredVariant.mangaId
                targetChapterId = preferredVariant.chapter.id
            }
            unifiedChapter.isDownloadedAnywhere && dlMangaId != null && dlChapterId != null -> {
                targetMangaId = dlMangaId
                targetChapterId = dlChapterId
            }
            else -> {
                targetMangaId = unifiedChapter.activeMangaId
                targetChapterId = unifiedChapter.displayChapter.id
            }
        }
        context.startActivity(
            ReaderActivity.newIntent(context, targetMangaId, targetChapterId, fromMangaScreen = true),
        )
    }

    fun downloadUnifiedVariant(variant: ChapterVariant) {
        appScope.launch(Dispatchers.IO) {
            val targetManga = getManga.await(variant.mangaId) ?: return@launch
            downloadManager.downloadChapters(targetManga, listOf(variant.chapter), autoStart = true)
        }
    }

    // Multi-source actions - end

    private fun downloadNewChapters(chapters: List<Chapter>) {
        appScope.launch {
            val manga = successState?.manga ?: return@launch
            val chaptersToDownload = filterChaptersForDownload.await(manga, chapters)

            if (chaptersToDownload.isNotEmpty()) {
                downloadChapters(chaptersToDownload)
            }
        }
    }

    /**
     * Sets the read filter and requests an UI update.
     * @param state whether to display only unread chapters or all chapters.
     */
    fun setUnreadFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_UNREAD
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_READ
        }
        appScope.launch {
            setMangaChapterFlags.awaitSetUnreadFilter(manga, flag)
        }
    }

    /**
     * Sets the download filter and requests an UI update.
     * @param state whether to display only downloaded chapters or all chapters.
     */
    fun setDownloadedFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_DOWNLOADED
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_NOT_DOWNLOADED
        }

        appScope.launch {
            setMangaChapterFlags.awaitSetDownloadedFilter(manga, flag)
        }
    }

    /**
     * Sets the bookmark filter and requests an UI update.
     * @param state whether to display only bookmarked chapters or all chapters.
     */
    fun setBookmarkedFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_BOOKMARKED
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_NOT_BOOKMARKED
        }

        appScope.launch {
            setMangaChapterFlags.awaitSetBookmarkFilter(manga, flag)
        }
    }

    fun setHideDecimalChapters(enabled: Boolean) {
        val key = mangaId.toString()
        libraryPreferences.hideDecimalChaptersMangaIds.getAndSet { current ->
            if (enabled) current + key else current - key
        }
    }

    /**
     * Sets the active display mode.
     * @param mode the mode to set.
     */
    fun setDisplayMode(mode: Long) {
        val manga = successState?.manga ?: return

        appScope.launch {
            setMangaChapterFlags.awaitSetDisplayMode(manga, mode)
        }
    }

    /**
     * Sets the sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSorting(sort: Long) {
        val manga = successState?.manga ?: return

        appScope.launch {
            setMangaChapterFlags.awaitSetSortingModeOrFlipOrder(manga, sort)
        }
    }

    fun setCurrentSettingsAsDefault(applyToExisting: Boolean) {
        val manga = successState?.manga ?: return
        viewModelScope.launch {
            appScope.launch {
                libraryPreferences.setChapterSettingsDefault(manga)
                if (applyToExisting) {
                    setMangaDefaultChapterFlags.awaitAll()
                }
            }.join()
            snackbarHostState.showSnackbar(message = context.stringResource(MR.strings.chapter_settings_updated))
        }
    }

    fun resetToDefaultSettings() {
        val manga = successState?.manga ?: return
        val key = mangaId.toString()
        libraryPreferences.hideDecimalChaptersMangaIds.getAndSet { it - key }
        viewModelScope.launch {
            setMangaDefaultChapterFlags.await(manga)
        }
    }

    fun toggleSelection(
        item: ChapterList.Item,
        selected: Boolean,
        fromLongPress: Boolean = false,
    ) {
        val chapters = successState?.processedChapters ?: return
        val selectedIndex = chapters.indexOfFirst { it.id == item.chapter.id }
        if (selectedIndex < 0) return

        // Read from the ids, as the state catches up with a selection only after it's been made
        val selectedIds = HashSet(selectedChapterIds.value)
        if ((item.id in selectedIds) == selected) return

        val firstSelection = chapters.none { it.id in selectedIds }
        selectedIds.addOrRemove(item.id, selected)

        if (selected && fromLongPress) {
            if (firstSelection) {
                selectedPositions[0] = selectedIndex
                selectedPositions[1] = selectedIndex
            } else {
                // Try to select the items in-between when possible
                val range: IntRange
                if (selectedIndex < selectedPositions[0]) {
                    range = selectedIndex + 1..<selectedPositions[0]
                    selectedPositions[0] = selectedIndex
                } else if (selectedIndex > selectedPositions[1]) {
                    range = (selectedPositions[1] + 1)..<selectedIndex
                    selectedPositions[1] = selectedIndex
                } else {
                    // Just select itself
                    range = IntRange.EMPTY
                }

                range.forEach { selectedIds.add(chapters[it].id) }
            }
        } else if (!fromLongPress) {
            if (!selected) {
                if (selectedIndex == selectedPositions[0]) {
                    selectedPositions[0] = chapters.indexOfFirst { it.id in selectedIds }
                } else if (selectedIndex == selectedPositions[1]) {
                    selectedPositions[1] = chapters.indexOfLast { it.id in selectedIds }
                }
            } else {
                if (selectedIndex < selectedPositions[0]) {
                    selectedPositions[0] = selectedIndex
                } else if (selectedIndex > selectedPositions[1]) {
                    selectedPositions[1] = selectedIndex
                }
            }
        }
        selectedChapterIds.value = selectedIds
    }

    fun toggleAllSelection(selected: Boolean) {
        selectedChapterIds.value = if (selected) allChapters.orEmpty().mapTo(HashSet()) { it.id } else emptySet()
        selectedPositions[0] = -1
        selectedPositions[1] = -1
    }

    fun invertSelection() {
        val selectedIds = selectedChapterIds.value
        selectedChapterIds.value = allChapters.orEmpty().filterNot { it.id in selectedIds }.mapTo(HashSet()) { it.id }
        selectedPositions[0] = -1
        selectedPositions[1] = -1
    }

    // Chapters list - end

    sealed interface Dialog {
        data class ChangeCategory(
            val manga: Manga,
            val initialSelection: List<CheckboxState<Category>>,
        ) : Dialog
        data class DeleteChapters(val chapters: List<Chapter>) : Dialog
        data class DuplicateManga(val manga: Manga, val duplicates: List<MangaWithChapterCount>) : Dialog
        data class Migrate(val target: Manga, val current: Manga) : Dialog
        data class SetFetchInterval(val manga: Manga) : Dialog
        data object RemoveFromLibrary : Dialog
        data object SettingsSheet : Dialog
        data object TrackSheet : Dialog
        data object FullCover : Dialog
    }

    fun dismissDialog() {
        dialog.value = null
    }

    fun showDeleteChapterDialog(chapters: List<Chapter>) {
        dialog.value = Dialog.DeleteChapters(chapters)
    }

    fun showSettingsDialog() {
        dialog.value = Dialog.SettingsSheet
    }

    fun showTrackDialog() {
        dialog.value = Dialog.TrackSheet
    }

    fun showCoverDialog() {
        dialog.value = Dialog.FullCover
    }

    fun showMigrateDialog(duplicate: Manga) {
        val manga = successState?.manga ?: return
        dialog.value = Dialog.Migrate(target = manga, current = duplicate)
    }

    fun setExcludedScanlators(excludedScanlators: Set<String>) {
        viewModelScope.launch {
            setExcludedScanlators.await(mangaId, excludedScanlators)
        }
    }

    private data class MangaAndChapters(val manga: Manga, val source: Source, val chapters: List<ChapterList.Item>)

    private data class MultiSourceUiData(
        val unifiedWork: UnifiedWork?,
        val linkedSources: List<LinkedSourceUi>,
        val unifiedChapters: List<UnifiedChapter>,
        val downloadMode: DownloadMode,
        val checkAllSources: Boolean,
        val sourceNamesById: Map<Long, String>,
    )

    companion object {
        private const val LINK_SEARCH_CONCURRENCY = 3
        private const val LINK_SEARCH_TIMEOUT_MS = 10_000L
        private const val MAX_RESULTS_PER_SOURCE = 3
    }

    sealed interface State {
        @Immutable
        data object Loading : State

        @Immutable
        data class Success(
            val manga: Manga,
            val source: Source,
            val isFromSource: Boolean,
            val chapters: List<ChapterList.Item>,
            val lastReadChapter: Chapter? = null,
            val availableScanlators: Set<String>,
            val excludedScanlators: Set<String>,
            val chapterGroupChoice: String = MeowmiChapterGroups.BEST_AVAILABLE,
            val chapterGroups: List<MeowmiChapterGroups.GroupInfo> = emptyList(),
            val uploadCount: Int = 0,
            val hasGroupDuplicates: Boolean = false,
            val chapterUploadsByChapterId: Map<Long, List<ChapterList.Item>> = emptyMap(),
            val trackingCount: Int = 0,
            val hasLoggedInTrackers: Boolean = false,
            val isRefreshingData: Boolean = false,
            val isFetchingSynopsis: Boolean = false,
            val similarWorks: List<SimilarWorkItem> = emptyList(),
            val isLoadingSimilarWorks: Boolean = false,
            val dialog: Dialog? = null,
            val hideMissingChapters: Boolean = false,
            val hideDecimalChapters: Boolean = false,
            val unifiedWork: UnifiedWork? = null,
            val linkedSources: List<LinkedSourceUi> = emptyList(),
            val unifiedChapters: List<UnifiedChapter> = emptyList(),
            val downloadMode: DownloadMode = DownloadMode.WATERFALL_FAILOVER,
            val checkAllSources: Boolean = false,
            val sourceNamesById: Map<Long, String> = emptyMap(),
        ) : State {
            val isMultiSourceMode: Boolean
                get() = linkedSources.size > 1

            val unifiedChaptersByChapterId: Map<Long, UnifiedChapter> by lazy {
                unifiedChapters.associateBy { it.displayChapter.id }
            }

            /** [chapters] plus, for each row that stands for several groups' uploads, the other uploads. */
            fun withOtherUploads(chapters: List<Chapter>): List<Chapter> {
                if (chapterUploadsByChapterId.isEmpty()) return chapters
                return chapters
                    .flatMap { chapter ->
                        chapterUploadsByChapterId[chapter.id]?.map { it.chapter } ?: listOf(chapter)
                    }
                    .distinctBy { it.id }
            }

            val processedChapters by lazy {
                chapters.applyFilters(manga).toList()
            }

            val isAnySelected by lazy {
                chapters.fastAny { it.selected }
            }

            val selectedChapters by lazy {
                processedChapters.fastFilter { it.selected }
            }

            val hasUnreadChapters by lazy {
                processedChapters.fastAny { !it.chapter.read }
            }

            val hasReadChapters by lazy {
                chapters.fastAny { it.chapter.read }
            }

            val nextUnreadChapter by lazy {
                val sourceChapters = if (hideDecimalChapters) {
                    chapters.filterNot {
                        DecimalChapterFilter.isDecimalChapter(it.chapter.chapterNumber, it.chapter.name)
                    }
                } else {
                    chapters
                }
                sourceChapters.getNextUnread(manga)
            }

            val missingChapterCount by lazy {
                if (hideMissingChapters) return@lazy 0
                processedChapters.fastMap { it.chapter.chapterNumber }.missingChaptersCount()
            }

            val chapterListItems by lazy {
                if (hideMissingChapters) {
                    return@lazy processedChapters
                }

                processedChapters.insertSeparators { before, after ->
                    val (lowerChapter, higherChapter) = if (manga.sortDescending()) {
                        after to before
                    } else {
                        before to after
                    }
                    if (higherChapter == null) return@insertSeparators null

                    if (lowerChapter == null) {
                        floor(higherChapter.chapter.chapterNumber)
                            .toInt()
                            .minus(1)
                            .coerceAtLeast(0)
                    } else {
                        calculateChapterGap(higherChapter.chapter, lowerChapter.chapter)
                    }
                        .takeIf { it > 0 }
                        ?.let { missingCount ->
                            ChapterList.MissingCount(
                                id = "${lowerChapter?.id}-${higherChapter.id}",
                                count = missingCount,
                            )
                        }
                }
            }

            val scanlatorFilterActive: Boolean
                get() = excludedScanlators.intersect(availableScanlators).isNotEmpty()

            val filterActive: Boolean
                get() = scanlatorFilterActive || hideDecimalChapters || manga.chaptersFiltered()

            /**
             * Applies the view filters to the list of chapters obtained from the database.
             * @return an observable of the list of chapters filtered and sorted.
             */
            private fun List<ChapterList.Item>.applyFilters(manga: Manga): Sequence<ChapterList.Item> {
                val isLocalManga = manga.isLocal()
                val unreadFilter = manga.unreadFilter
                val downloadedFilter = manga.downloadedFilter
                val bookmarkedFilter = manga.bookmarkedFilter
                // Positions from different linked sources cannot be compared, so a combined list in
                // source order is sorted by chapter number instead. Unnumbered chapters keep their place.
                val chapterSort: (Chapter, Chapter) -> Int =
                    if (isMultiSourceMode && manga.sorting == Manga.CHAPTER_SORTING_SOURCE) {
                        val descending = manga.sortDescending()
                        val sort: (Chapter, Chapter) -> Int = { c1, c2 ->
                            when {
                                !c1.isRecognizedNumber || !c2.isRecognizedNumber ->
                                    c2.isRecognizedNumber.compareTo(c1.isRecognizedNumber)
                                descending -> c2.chapterNumber.compareTo(c1.chapterNumber)
                                else -> c1.chapterNumber.compareTo(c2.chapterNumber)
                            }
                        }
                        sort
                    } else {
                        getChapterSort(manga)
                    }
                return asSequence()
                    .filterNot { (chapter) ->
                        hideDecimalChapters && DecimalChapterFilter.isDecimalChapter(
                            chapter.chapterNumber,
                            chapter.name,
                        )
                    }
                    .filter { (chapter) -> applyFilter(unreadFilter) { !chapter.read } }
                    .filter { (chapter) -> applyFilter(bookmarkedFilter) { chapter.bookmark } }
                    .filter { applyFilter(downloadedFilter) { it.isDownloaded || isLocalManga } }
                    .sortedWith { (chapter1), (chapter2) -> chapterSort(chapter1, chapter2) }
            }
        }
    }
}

@Immutable
sealed class ChapterList {
    @Immutable
    data class MissingCount(
        val id: String,
        val count: Int,
    ) : ChapterList()

    @Immutable
    data class Item(
        val chapter: Chapter,
        val downloadState: Download.State,
        val selected: Boolean = false,
    ) : ChapterList() {
        val id = chapter.id
        val isDownloaded = downloadState == Download.State.DOWNLOADED

        fun toGroupUpload() = chapter.toGroupUpload(downloaded = isDownloaded)
    }
}
