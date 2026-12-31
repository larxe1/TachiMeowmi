package eu.kanade.tachiyomi.ui.reader

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.IntRange
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import app.tachimeowmi.chapters.DecimalChapterFilter
import app.tachimeowmi.chapters.MeowmiChapterFolder
import app.tachimeowmi.data.MeowmiMultiSourceRepository
import app.tachimeowmi.data.MeowmiPanelBookmarkRepository
import app.tachimeowmi.data.MeowmiShelfRepository
import app.tachimeowmi.data.MeowmiVaultController
import app.tachimeowmi.data.PanelBookmarkRecord
import app.tachimeowmi.sync.MeowmiCloudSyncManager
import app.tachimeowmi.sync.MeowmiReadingActivity
import app.tachimeowmi.sync.MeowmiReadingAnchor
import app.tachimeowmi.sync.MeowmiSyncCodec
import app.tachimeowmi.ui.reader.MeowmiReadCompletion
import app.tachimeowmi.ui.reader.MeowmiReaderTools
import app.tachimeowmi.ui.reader.ReaderPosition
import app.tachimeowmi.ui.stats.ReadingSession
import app.tachimeowmi.ui.stats.ReadingTotals
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import eu.kanade.tachiyomi.util.chapter.filterDownloaded
import eu.kanade.tachiyomi.util.chapter.removeDuplicates
import eu.kanade.tachiyomi.util.editCover
import eu.kanade.tachiyomi.util.lang.byteSize
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.system.activeNetworkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.preference.toggle
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.isLocal
import java.time.LocalDate
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Presenter used by the activity to perform background operations.
 */
@AssistedInject
class ReaderViewModel(
    @Assisted private val savedState: SavedStateHandle,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val imageSaver: ImageSaver,
    val readerPreferences: ReaderPreferences,
    private val basePreferences: BasePreferences,
    private val downloadPreferences: DownloadPreferences,
    private val trackPreferences: TrackPreferences,
    private val trackChapter: TrackChapter,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getNextChapters: GetNextChapters,
    private val upsertHistory: UpsertHistory,
    private val updateChapter: UpdateChapter,
    private val setMangaViewerFlags: SetMangaViewerFlags,
    private val getIncognitoState: GetIncognitoState,
    private val libraryPreferences: LibraryPreferences,
    private val coverManager: LocalCoverManager,
    private val updateManga: UpdateManga,
    private val coverCache: CoverCache,
    private val chapterCache: ChapterCache,
    private val downloadCache: DownloadCache,
    private val getCategories: GetCategories,
    private val meowmiMultiSourceRepository: MeowmiMultiSourceRepository,
    private val meowmiPanelBookmarkRepository: MeowmiPanelBookmarkRepository,
    private val meowmiShelfRepository: MeowmiShelfRepository,
    private val meowmiVaultController: MeowmiVaultController,
    private val chapterFolder: MeowmiChapterFolder,
    private val meowmiCloudSyncManager: MeowmiCloudSyncManager,
) : ViewModel() {

    @AssistedFactory
    @ViewModelAssistedFactoryKey(ReaderViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): ReaderViewModel {
            return create(extras.createSavedStateHandle())
        }

        fun create(@Assisted savedState: SavedStateHandle): ReaderViewModel
    }

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    /**
     * Ids of the manga and chapter the reader was launched with, taken from the activity intent.
     */
    val mangaId = savedState.get<Long>("manga") ?: -1L
    private val initialChapterId = savedState.get<Long>("chapter") ?: -1L

    val hasValidArgs = mangaId != -1L && initialChapterId != -1L

    private val eventChannel = Channel<Event>()
    val eventFlow = eventChannel.receiveAsFlow()

    /**
     * The manga loaded in the reader. It can be null when instantiated for a short time.
     */
    val manga: Manga?
        get() = state.value.manga

    /**
     * The source of the manga loaded in the reader. Null until it has been resolved.
     */
    val source: Source?
        get() = state.value.source

    /**
     * The chapter id of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterId = savedState.get<Long>("chapter_id") ?: -1L
        set(value) {
            savedState["chapter_id"] = value
            field = value
        }

    /**
     * The visible page index of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterPageIndex = savedState.get<Int>("page_index") ?: -1
        set(value) {
            savedState["page_index"] = value
            field = value
        }

    /**
     * The chapter loader for the loaded manga. It'll be null until [manga] is set.
     */
    private var loader: ChapterLoader? = null

    private val readingSession = ReadingSession()
    private var activityPageJob: Job? = null
    private var pendingActivityCompletion: Page? = null

    // Serializes the progress writes, which outlive the reader, so they are applied in order
    private val progressWrites = Mutex()

    // Set on Main, flushed from the chapter load too
    @Volatile
    private var pendingProgressChapter: ReaderChapter? = null
    private var pendingProgressSave: Job? = null

    private var chapterToDownload: Download? = null

    private var unfilteredChapterList: List<Chapter>? = null

    private suspend fun getUnfilteredChapterList(): List<Chapter> {
        return unfilteredChapterList
            ?: getChaptersByMangaId.await(manga!!.id, applyScanlatorFilter = false)
                .also { unfilteredChapterList = it }
    }

    /**
     * Chapter list for the active manga. Loaded by [init].
     */
    private lateinit var chapterList: List<ReaderChapter>

    private suspend fun loadChapterList(): List<ReaderChapter> {
        val manga = manga!!
        val allChapters = getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true)
            .let { filtered ->
                if (filtered.any { it.id == chapterId }) {
                    filtered
                } else {
                    filtered + getUnfilteredChapterList().filter { it.id == chapterId }
                }
            }

        val selectedChapter = allChapters.find { it.id == chapterId }
            ?: error("Requested chapter of id $chapterId not found in chapter list")

        // Several translation groups' uploads of one chapter count as one chapter, so the next chapter is
        // never another group's upload of the one just read
        val chapters = foldGroupUploads(allChapters, selectedChapter)

        val hideDecimalChapters = manga.id.toString() in libraryPreferences.hideDecimalChaptersMangaIds.get()
        val chaptersForReader = when {
            (readerPreferences.skipRead.get() || readerPreferences.skipFiltered.get() || hideDecimalChapters) -> {
                val filteredChapters = chapters.filterNot {
                    when {
                        hideDecimalChapters &&
                            DecimalChapterFilter.isDecimalChapter(it.chapterNumber, it.name) -> true
                        readerPreferences.skipRead.get() && it.read -> true
                        readerPreferences.skipFiltered.get() -> {
                            (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_READ && !it.read) ||
                                (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_UNREAD && it.read) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_DOWNLOADED &&
                                        !downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_NOT_DOWNLOADED &&
                                        downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_BOOKMARKED && !it.bookmark) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_NOT_BOOKMARKED && it.bookmark)
                        }
                        else -> false
                    }
                }

                if (filteredChapters.any { it.id == chapterId }) {
                    filteredChapters
                } else {
                    filteredChapters + listOf(selectedChapter)
                }
            }
            else -> chapters
        }

        return chaptersForReader
            .sortedWith(getChapterSort(manga, sortDescending = false))
            .run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(selectedChapter)
                } else {
                    this
                }
            }
            .run {
                if (basePreferences.downloadedOnly.get()) {
                    filterDownloaded(manga, downloadCache)
                } else {
                    this
                }
            }
            .map(::ReaderChapter)
    }

    /**
     * Leaves one upload per chapter on a title where several translation groups upload the same chapter.
     * With no group chosen for the title, the group of [current] is followed where it has the chapter.
     */
    private suspend fun foldGroupUploads(chapters: List<Chapter>, current: Chapter): List<Chapter> {
        val manga = manga ?: return chapters
        return chapterFolder.shown(manga, chapters, current)
    }

    /** The other translation groups' uploads of [chapter], on a title that shows one row per chapter. */
    private suspend fun otherGroupUploadsOf(chapter: Chapter): List<Chapter> {
        return chapterFolder.otherUploads(chapter.mangaId, listOf(chapter))
    }

    private var incognitoMode: Boolean = false
    private var hasSavedReadingProgress: Boolean = false
    internal val isIncognito: Boolean
        get() = incognitoMode || basePreferences.incognitoMode.get()
    private var isVaultManga: Boolean = false
    private var resumePosition: ReaderPosition? = null
    private var returnPosition: ReaderPosition? = null
    private var sleepTimer: Job? = null
    private var sleepDeadline: Long? = null
    private val downloadAheadAmount = downloadPreferences.autoDownloadWhileReading.get()

    init {
        // To save state
        state.map { it.viewerChapters?.currChapter }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach { currentChapter ->
                chapterId = currentChapter.chapter.id
            }
            .launchIn(viewModelScope)

        readerPreferences.nightPaperTint.changes()
            .onEach { value ->
                mutableState.update { it.copy(nightPaperTint = value.coerceIn(0, 55)) }
            }
            .launchIn(viewModelScope)

        readerPreferences.autoScrollSpeed.changes()
            .onEach { speed ->
                mutableState.update { it.copy(autoScrollSpeed = speed.coerceIn(0.5f, 4.0f)) }
            }
            .launchIn(viewModelScope)

        combine(
            meowmiPanelBookmarkRepository.bookmarksFlow,
            state.map { it.manga?.id }.distinctUntilChanged(),
        ) { allBookmarks, activeMangaId ->
            if (activeMangaId == null) {
                emptyList()
            } else {
                allBookmarks.filter { it.mangaId == activeMangaId }
            }
        }
            .onEach { bookmarks ->
                mutableState.update { it.copy(panelBookmarks = bookmarks) }
            }
            .launchIn(viewModelScope)

        if (hasValidArgs) {
            viewModelScope.launch { init() }
        }
    }

    override fun onCleared() {
        if (isVaultManga) {
            meowmiVaultController.setViewingVaultSurface(false)
        }
        val currentChapters = state.value.viewerChapters
        if (currentChapters != null) {
            currentChapters.unref()
            chapterToDownload?.let {
                // viewModelScope is already cancelled here
                appScope.launch { downloadManager.addDownloadsToStartOfQueue(listOf(it)) }
            }
        }
    }

    /**
     * Called when the user pressed the back button and is going to leave the reader. Used to
     * trigger deletion of the downloaded chapters.
     */
    fun onActivityFinish() {
        deletePendingChapters()
        if (hasSavedReadingProgress && !isIncognito) {
            hasSavedReadingProgress = false
            if (!isVaultManga) {
                getCurrentChapter()?.let { readerChapter ->
                    publishReadingPositionPulseIfAllowed(
                        readerChapter = readerChapter,
                        pageIndex = readerChapter.chapter.lastPageRead.coerceAtLeast(0),
                    )
                }
            }
            meowmiCloudSyncManager.schedulePostReadingSync()
        }
    }

    /**
     * Initializes this presenter with the [mangaId] and [initialChapterId] the reader was launched
     * with. This method will fetch the manga from the database and initialize the initial chapter.
     * Failures are reported through [State.initError].
     */
    private suspend fun init() {
        withContext(Dispatchers.IO) {
            try {
                val manga = getManga.await(mangaId) ?: error("Requested manga of id $mangaId not found")
                val source = sourceManager.getOrStub(manga.source)
                incognitoMode = getIncognitoState.await(manga.source)
                mutableState.update { it.copy(manga = manga, source = source) }
                val work = meowmiMultiSourceRepository.getWorkForManga(manga.id)
                val categoryMangaId = work?.primaryMangaId ?: manga.id
                val hiddenCategoryIds = meowmiShelfRepository.hiddenCategoryIds()
                if (
                    hiddenCategoryIds.isNotEmpty() &&
                    getCategories.await(categoryMangaId).any { it.id in hiddenCategoryIds }
                ) {
                    isVaultManga = true
                    meowmiVaultController.setViewingVaultSurface(true)
                }
                if (chapterId == -1L) chapterId = initialChapterId

                loader = ChapterLoader(
                    context,
                    downloadManager,
                    downloadProvider,
                    chapterCache,
                    appScope,
                    ::canLoadAhead,
                    manga,
                    source,
                )

                chapterList = loadChapterList()
                mutableState.update { it.copy(drawerChapters = chapterList) }
                loadChapter(loader!!, chapterList.first { chapterId == it.chapter.id })
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                mutableState.update { it.copy(initError = e) }
            }
        }
    }

    /**
     * Loads the given [chapter] with this [loader] and updates the currently active chapters.
     * Callers must handle errors.
     */
    private suspend fun loadChapter(
        loader: ChapterLoader,
        chapter: ReaderChapter,
    ): ViewerChapters {
        loader.loadChapter(chapter)

        // Resolve SavedState before publishing the chapter. Either viewer can lay it out immediately.
        val initialOpen = state.value.viewerChapters == null
        val count = chapter.pages.orEmpty().size
        if (initialOpen) {
            val requestedPage = MeowmiReadCompletion.resolveResumePage(
                requestedPage = chapter.requestedPage,
                lastPageRead = chapter.chapter.lastPageRead,
                pageCount = count,
            )
            chapter.requestedPage = MeowmiReaderTools.initialPage(chapterPageIndex, requestedPage, count)
        }

        // Read only for the initial open, never on adjacent chapter loads or deliberate jumps.
        if (
            initialOpen &&
            !ReadingMode.isPagerType(getMangaReadingMode()) &&
            !incognitoMode &&
            !basePreferences.incognitoMode.get()
        ) {
            val current = chapter.chapter
            val page = chapter.requestedPage
            if (page in 0 until count && page == current.lastPageRead) {
                val fraction = MeowmiReadingAnchor.restore(context, mangaId, current.url, page, count)
                if (fraction != null && fraction > 0f) {
                    resumePosition = ReaderPosition(current.id, page, count, fraction)
                }
            }
        }

        val chapterPos = chapterList.indexOf(chapter)
        val newChapters = ViewerChapters(
            chapter,
            chapterList.getOrNull(chapterPos - 1),
            chapterList.getOrNull(chapterPos + 1),
        )
        preloadNextChapterAfter(newChapters)

        withContext(Dispatchers.Main) {
            val toDownload = cancelQueuedDownloads(newChapters.currChapter)
            if (state.value.currentChapter != chapter) returnPosition = null
            mutableState.update {
                // Add new references first to avoid unnecessary recycling
                newChapters.ref()
                it.viewerChapters?.unref()

                chapterToDownload = toDownload
                it.copy(
                    viewerChapters = newChapters,
                    bookmarked = newChapters.currChapter.chapter.bookmark,
                    dialog = it.dialog.takeUnless { dialog ->
                        dialog is Dialog.PagePicker && dialog.chapterId != chapter.chapter.id
                    },
                )
            }
        }
        return newChapters
    }

    /**
     * Called when the user changed to the given [chapter] when changing pages from the viewer.
     * It's used only to set this chapter as active.
     */
    private fun loadNewChapter(chapter: ReaderChapter) {
        val loader = loader ?: return

        markCurrentChapterReadIfAdvancing(state.value.viewerChapters?.currChapter, chapter)

        viewModelScope.launch(Dispatchers.IO) {
            logcat { "Loading ${chapter.chapter.url}" }

            updateHistory()

            try {
                loadChapter(loader, chapter)
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /**
     * Called when the user is going to load the prev/next chapter through the toolbar buttons.
     */
    private suspend fun loadAdjacent(chapter: ReaderChapter) {
        val loader = loader ?: return

        logcat { "Loading adjacent ${chapter.chapter.url}" }

        mutableState.update { it.copy(isLoadingAdjacentChapter = true) }
        try {
            withContext(Dispatchers.IO) {
                loadChapter(loader, chapter)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            logcat(LogPriority.ERROR, e)
        } finally {
            mutableState.update { it.copy(isLoadingAdjacentChapter = false) }
        }
    }

    private var nextChapterPreloadJob: Job? = null

    /**
     * Preloads the next chapter of [chapters] once the current one has loaded, so it doesn't take bandwidth from the
     * pages being read. Skipped when loading ahead isn't allowed on this network.
     */
    private fun preloadNextChapterAfter(chapters: ViewerChapters) {
        val nextChapter = chapters.nextChapter ?: return
        nextChapterPreloadJob?.cancel()
        nextChapterPreloadJob = viewModelScope.launch(Dispatchers.IO) {
            if (!canLoadAhead()) return@launch
            val current = chapters.currChapter
            // Only online pages load in the background; other loaders load a page once it's shown
            if (current.pageLoader is HttpPageLoader) {
                current.pages.orEmpty().forEach { page ->
                    page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                }
            }
            preload(nextChapter)
        }
    }

    /**
     * Whether online chapters may load past the pages near the one being read.
     */
    private fun canLoadAhead(): Boolean =
        !readerPreferences.loadAheadOnlyOverWifi.get() || context.activeNetworkState().isWifi

    /**
     * Called when the viewers decide it's a good time to preload a [chapter] and improve the UX so
     * that the user doesn't have to wait too long to continue reading.
     */
    suspend fun preload(chapter: ReaderChapter) {
        if (chapter.state is ReaderChapter.State.Loaded || chapter.state == ReaderChapter.State.Loading) {
            return
        }

        if (chapter.pageLoader?.isLocal == false) {
            val manga = manga ?: return
            val dbChapter = chapter.chapter
            val source = state.value.source ?: return
            val isDownloaded = downloadManager.isChapterDownloadedOnDisk(
                dbChapter.name,
                dbChapter.scanlator,
                dbChapter.url,
                manga.title,
                source,
            )
            if (isDownloaded) {
                chapter.state = ReaderChapter.State.Wait
            }
        }

        if (chapter.state != ReaderChapter.State.Wait && chapter.state !is ReaderChapter.State.Error) {
            return
        }

        val loader = loader ?: return
        try {
            logcat { "Preloading ${chapter.chapter.url}" }
            loader.loadChapter(chapter)
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            return
        }
        eventChannel.trySend(Event.ReloadViewerChapters)
    }

    fun onViewerLoaded(viewer: Viewer?) {
        if (viewer !is WebtoonViewer) resumePosition = null
        mutableState.update {
            it.copy(viewer = viewer)
        }
    }

    internal fun takeResumeFraction(page: ReaderPage): Float? {
        val position = resumePosition ?: return null
        resumePosition = null
        val chapter = page.chapter
        if (incognitoMode || basePreferences.incognitoMode.get()) return null
        return position.takeIf {
            it.page == page.index && it.matches(chapter.chapter.id, chapter.pages.orEmpty().size)
        }?.fraction
    }

    fun saveReadingAnchor() {
        if (incognitoMode || basePreferences.incognitoMode.get()) return
        val current = state.value
        val chapter = current.currentChapter?.chapter ?: return
        val position = (current.viewer as? WebtoonViewer)?.readingPosition() ?: return
        if (!position.matches(chapter.id, current.totalPages) || position.page != chapter.lastPageRead) return
        if (resumePosition == position) return
        // Retain a synchronous copy for activity recreation, even if the IO write hasn't run yet.
        resumePosition = position
        hasSavedReadingProgress = true
        appScope.launch(Dispatchers.Main.immediate) {
            progressWrites.withLock {
                withContext(Dispatchers.IO) {
                    MeowmiReadingAnchor.save(
                        context,
                        mangaId,
                        chapter.url,
                        position.page,
                        position.pageCount,
                        position.fraction,
                    )
                }
            }
        }
    }

    fun rememberJumpOrigin() {
        val current = state.value
        val chapter = current.currentChapter ?: return
        val page = current.currentPage - 1
        if (page !in 0 until current.totalPages) return
        returnPosition = (current.viewer as? WebtoonViewer)?.readingPosition()?.takeIf {
            it.page == page && it.matches(chapter.chapter.id, current.totalPages)
        } ?: ReaderPosition(chapter.chapter.id, page, current.totalPages)
    }

    fun openPagePicker() {
        val current = state.value
        val id = current.currentChapter?.chapter?.id ?: return
        if (current.totalPages <= 0) return
        val origin = returnPosition?.takeIf { it.matches(id, current.totalPages) }
        mutableState.update { it.copy(dialog = Dialog.PagePicker(id, origin?.page)) }
    }

    fun jumpToPage(chapterId: Long, index: Int, returning: Boolean) {
        closeDialog()
        val current = state.value
        val chapter = current.currentChapter ?: return
        if (chapter.chapter.id != chapterId) return
        val page = chapter.pages?.getOrNull(index) ?: return
        val viewer = current.viewer ?: return
        val fraction = if (returning) {
            val origin = returnPosition ?: return
            if (!origin.matches(chapterId, current.totalPages) || origin.page != index) return
            returnPosition = null
            origin.fraction
        } else {
            if (index == current.currentPage - 1) return
            rememberJumpOrigin()
            0f
        }
        setAutoScrollPaused(true)
        if (viewer is WebtoonViewer) viewer.moveToPosition(page, fraction) else viewer.moveToPage(page)
    }

    /**
     * Called every time a page changes on the reader. Used to mark the flag of chapters being
     * read, update tracking services, enqueue downloaded chapter deletion, and updating the active chapter if this
     * [page]'s chapter is different from the currently active.
     */
    fun onPageSelected(page: ReaderPage, allowCompletion: Boolean = true) {
        // InsertPage doesn't change page progress
        if (page is InsertPage) {
            observeActivityPage(null)
            return
        }

        val selectedChapter = page.chapter
        val pages = selectedChapter.pages ?: return observeActivityPage(null)

        // Save last page read and mark as read if needed
        updateChapterProgress(selectedChapter, page, allowCompletion)

        if (selectedChapter != getCurrentChapter()) {
            logcat { "Setting ${selectedChapter.chapter.url} as active" }
            loadNewChapter(selectedChapter)
        }

        val inDownloadRange = page.number.toDouble() / pages.size > 0.25
        if (inDownloadRange) {
            downloadNextChapters()
        }

        eventChannel.trySend(Event.PageChanged)
    }

    private fun downloadNextChapters() {
        if (downloadAheadAmount == 0) return
        val manga = manga ?: return

        // Only download ahead if current + next chapter is already downloaded too to avoid jank
        if (getCurrentChapter()?.pageLoader !is DownloadPageLoader) return
        val nextChapter = state.value.viewerChapters?.nextChapter?.chapter ?: return

        viewModelScope.launch(Dispatchers.IO) {
            val isNextChapterDownloaded = downloadManager.isChapterDownloaded(
                nextChapter.name,
                nextChapter.scanlator,
                nextChapter.url,
                manga.title,
                manga.source,
            )
            if (!isNextChapterDownloaded) return@launch

            val chaptersToDownload = getNextChapters.await(manga.id, nextChapter.id).run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(nextChapter)
                } else {
                    this
                }
            }.let { foldGroupUploads(it, nextChapter) }.take(downloadAheadAmount)

            downloadManager.downloadChapters(
                manga,
                chaptersToDownload,
            )
        }
    }

    /**
     * Removes [currentChapter] from download queue
     * if setting is enabled and [currentChapter] is queued for download
     */
    private suspend fun cancelQueuedDownloads(currentChapter: ReaderChapter): Download? {
        return downloadManager.getQueuedDownloadOrNull(currentChapter.chapter.id)?.also {
            downloadManager.cancelQueuedDownloads(listOf(it))
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last chapter actually exists.
     * If both conditions are satisfied enqueues chapter for delete
     * @param currentChapter current chapter, which is going to be marked as read.
     */
    private suspend fun deleteChapterIfNeeded(currentChapter: ReaderChapter) {
        val removeAfterReadSlots = downloadPreferences.removeAfterReadSlots.get()
        if (removeAfterReadSlots == -1) return

        // Determine which chapter should be deleted and enqueue
        val currentChapterPosition = chapterList.indexOf(currentChapter)
        val chapterToDelete = chapterList.getOrNull(currentChapterPosition - removeAfterReadSlots)

        // If chapter is completely read, no need to download it
        chapterToDownload = null

        if (chapterToDelete == null || !chapterToDelete.chapter.read) return

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        val duplicateChapters = if (markDuplicateAsRead) {
            getUnfilteredChapterList()
                .filter {
                    it.id != chapterToDelete.chapter.id &&
                        it.isRecognizedNumber &&
                        it.chapterNumber == chapterToDelete.chapter.chapterNumber
                }
                // The list is loaded once, before these were marked read along with chapterToDelete
                .map { it.copy(read = true) }
        } else {
            emptyList()
        }
        enqueueDeleteChapters(listOf(chapterToDelete.chapter) + duplicateChapters)
    }

    /**
     * Saves the chapter progress (last read page and whether it's read)
     * if incognito mode isn't on.
     *
     * Completing a chapter is saved right away. Other page changes are saved once the reader settles on a page, or
     * when [saveChapterProgress] is called, so flipping through pages doesn't write to the database on every page.
     */
    private fun updateChapterProgress(readerChapter: ReaderChapter, page: ReaderPage, allowCompletion: Boolean) {
        val pageIndex = page.index

        mutableState.update {
            it.copy(currentPage = pageIndex + 1)
        }
        readerChapter.requestedPage = pageIndex
        chapterPageIndex = pageIndex

        if (incognitoMode || page.status is Page.State.Error) return observeActivityPage(page)

        val totalPages = readerChapter.pages?.size ?: 0
        val countedRead = allowCompletion &&
            MeowmiReadCompletion.shouldCountAsRead(
                pageIndex = pageIndex,
                pageCount = totalPages,
                advancingToNext = false,
            )
        val isLastPage = allowCompletion && totalPages > 0 && pageIndex == totalPages - 1
        val newlyRead = countedRead && !readerChapter.chapter.read
        val read = readerChapter.chapter.read || countedRead
        // A page change in another chapter would replace that chapter's pending save
        if (pendingProgressChapter != readerChapter) saveChapterProgress()
        readerChapter.update { it.copy(lastPageRead = pageIndex, read = read) }
        pendingProgressSave?.cancel()

        if (newlyRead || isLastPage) {
            pendingProgressChapter = null
            writeChapterProgress(readerChapter, onComplete = newlyRead)
        } else {
            pendingProgressChapter = readerChapter
            pendingProgressSave = viewModelScope.launch {
                delay(PROGRESS_SAVE_DELAY)
                saveChapterProgress()
            }
        }
        // Enqueue the chapter write before checking whether a completion may be credited.
        observeActivityPage(page, completed = newlyRead)
    }

    // The final image may have been selected before its bottom was visible. Finish just once,
    // without replaying page selection, chapter loading, or display-refresh events.
    internal fun onWebtoonEndReached(page: ReaderPage) {
        if (page.chapter.chapter.read || page.chapter.pages?.lastOrNull() !== page) return
        if (page.chapter.requestedPage != page.index || state.value.currentPage != page.number) return
        updateChapterProgress(page.chapter, page, allowCompletion = true)
    }

    /**
     * Writes the progress of the chapter whose page change hasn't been saved yet.
     */
    private fun saveChapterProgress() {
        val readerChapter = pendingProgressChapter ?: return
        pendingProgressChapter = null
        writeChapterProgress(readerChapter, onComplete = false)
    }

    /**
     * Writes the progress of [readerChapter] on the app scope, so it's saved even when the reader is closing.
     */
    private fun writeChapterProgress(readerChapter: ReaderChapter, onComplete: Boolean) {
        if (!incognitoMode && !basePreferences.incognitoMode.get()) {
            hasSavedReadingProgress = true
            publishReadingPositionPulseIfAllowed(
                readerChapter = readerChapter,
                pageIndex = readerChapter.chapter.lastPageRead.coerceAtLeast(0),
            )
        }
        // Immediate and through the mutex, which is fair, so the writes land in the order they were made
        appScope.launch(Dispatchers.Main.immediate) {
            progressWrites.withLock {
                if (onComplete) updateChapterProgressOnComplete(readerChapter)

                val chapter = readerChapter.chapter
                updateChapter.await(
                    ChapterUpdate(chapter.id) {
                        read = chapter.read
                        lastPageRead = chapter.lastPageRead
                    },
                )
                if (chapter.isRecognizedNumber) {
                    meowmiMultiSourceRepository.syncReadProgressAcrossWork(
                        sourceMangaId = chapter.mangaId,
                        chapterNumber = chapter.chapterNumber,
                        read = chapter.read,
                        lastPageRead = chapter.lastPageRead.toLong(),
                        bookmark = chapter.bookmark,
                    )
                }
            }
        }
    }

    private fun publishReadingPositionPulseIfAllowed(readerChapter: ReaderChapter, pageIndex: Int) {
        if (isIncognito || isVaultManga) return
        val activeManga = manga ?: return
        val chapter = readerChapter.chapter
        val chapterNumber = chapter.chapterNumber.takeIf { chapter.isRecognizedNumber && it >= 0.0 }
        meowmiCloudSyncManager.publishReadingPositionPulse(
            mangaKey = MeowmiSyncCodec.mangaSyncKey(activeManga.source, activeManga.url),
            mangaTitle = activeManga.title,
            chapterNumber = chapterNumber,
            pageIndex = pageIndex.coerceAtLeast(0),
            pageCount = readerChapter.pages?.size ?: 0,
        )
    }

    private suspend fun updateChapterProgressOnComplete(readerChapter: ReaderChapter) {
        updateTrackChapterRead(readerChapter)
        deleteChapterIfNeeded(readerChapter)

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        if (!markDuplicateAsRead) {
            // Finishing a chapter finishes the other translation groups' uploads of it as well
            val otherUploads = otherGroupUploadsOf(readerChapter.chapter)
                .filterNot { it.read }
                .map { chapter -> ChapterUpdate(chapter.id) { read = true } }
            if (otherUploads.isNotEmpty()) updateChapter.awaitAll(otherUploads)
            return
        }

        val duplicateUnreadChapters = getUnfilteredChapterList()
            .mapNotNull { chapter ->
                if (
                    !chapter.read &&
                    chapter.isRecognizedNumber &&
                    chapter.chapterNumber == readerChapter.chapter.chapterNumber
                ) {
                    ChapterUpdate(chapter.id) { read = true }
                } else {
                    null
                }
            }
        updateChapter.awaitAll(duplicateUnreadChapters)
    }

    fun restartReadTimer() {
        readingSession.resume(SystemClock.elapsedRealtime(), System.currentTimeMillis())
    }

    fun onReadingInteraction() {
        readingSession.interaction(SystemClock.elapsedRealtime(), System.currentTimeMillis())
    }

    // Selection often precedes download. Only the selected page can start or stop timing, including
    // a retry that becomes ready without another selection. Re-selecting it must not lose a pending finish.
    private fun observeActivityPage(page: ReaderPage?, completed: Boolean = false) {
        activityPageJob?.cancel()
        if (page == null || isVaultManga || incognitoMode || basePreferences.incognitoMode.get()) {
            pendingActivityCompletion = null
            readingSession.page(SystemClock.elapsedRealtime(), System.currentTimeMillis(), ready = false)
            return
        }
        pendingActivityCompletion = page.takeIf { completed || pendingActivityCompletion === it }
        activityPageJob = viewModelScope.launch(Dispatchers.Main.immediate) {
            page.statusFlow.collect { status ->
                val ready = status == Page.State.Ready && !basePreferences.incognitoMode.get()
                val finishDay = readingSession.page(
                    elapsed = SystemClock.elapsedRealtime(),
                    wallMs = System.currentTimeMillis(),
                    ready = ready,
                    completed = pendingActivityCompletion === page,
                )
                if (ready) pendingActivityCompletion = null
                if (finishDay != null) {
                    recordActivity(mapOf(finishDay to ReadingTotals(completed = 1)), page.chapter.chapter.id)
                }
            }
        }
    }

    private fun recordActivity(activity: Map<LocalDate, ReadingTotals>, completedChapterId: Long? = null) {
        if (isVaultManga || activity.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            // UpdateChapter.await logs failures instead of returning a result. Wait behind its write,
            // then verify the exact chapter, not a duplicate upload or a linked mirror.
            if (completedChapterId != null) {
                val saved = progressWrites.withLock { getChapter.await(completedChapterId)?.read == true }
                if (!saved) return@launch
            }
            val sourceManga = manga ?: return@launch
            val work = meowmiMultiSourceRepository.getWorkForManga(sourceManga.id)
            val primaryId = work?.primaryMangaId ?: sourceManga.id
            val primary = if (primaryId == sourceManga.id) sourceManga else getManga.await(primaryId)
            if (primary?.favorite != true || getIncognitoState.await(sourceManga.source)) return@launch
            val hidden = meowmiShelfRepository.hiddenCategoryIds()
            if (hidden.isNotEmpty()) {
                val ids = setOf(primaryId, sourceManga.id)
                if (ids.any { id -> getCategories.await(id).any { it.id in hidden } }) return@launch
            }
            activity.forEach { (day, delta) ->
                MeowmiReadingActivity.record(context, primaryId, day.toString(), delta.activeMs, delta.completed)
            }
        }
    }

    /**
     * Saves the chapter last read history on the app scope, so it's written even when the reader is closing.
     */
    fun saveHistory() {
        // Immediate so the read time is taken when the reader pauses
        appScope.launch(Dispatchers.Main.immediate) { updateHistory(pause = true) }
    }

    /**
     * Saves the chapter last read history if incognito mode isn't on.
     */
    private suspend fun updateHistory(pause: Boolean = false) {
        val activity = readingSession.drain(SystemClock.elapsedRealtime(), pause)
        saveChapterProgress()
        if (incognitoMode || basePreferences.incognitoMode.get()) return
        if (activity.isEmpty() && !isVaultManga) return
        if (activity.isNotEmpty()) {
            hasSavedReadingProgress = true
        }
        getCurrentChapter()?.let { readerChapter ->
            val chapter = readerChapter.chapter
            val endTime = Clock.System.now()
            val work = meowmiMultiSourceRepository.getWorkForManga(chapter.mangaId)
            recordActivity(activity)

            val sessionReadDuration = activity.values.sumOf { it.activeMs }
            upsertHistory.await(HistoryUpdate(chapter.id, endTime, sessionReadDuration))

            if (chapter.isRecognizedNumber) {
                if (work != null && work.primaryMangaId != chapter.mangaId) {
                    val primaryChapter = getChaptersByMangaId.await(work.primaryMangaId)
                        .firstOrNull {
                            it.isRecognizedNumber && it.chapterNumber == chapter.chapterNumber
                        }
                    if (primaryChapter != null) {
                        // Mirror recency, not duration: this interval was already counted above.
                        upsertHistory.await(HistoryUpdate(primaryChapter.id, endTime, 0L))
                    }
                }
            }
        }
    }

    private fun markCurrentChapterReadIfAdvancing(
        currentChapter: ReaderChapter?,
        targetChapter: ReaderChapter,
    ) {
        if (currentChapter == null || incognitoMode || basePreferences.incognitoMode.get()) return
        if (currentChapter.chapter.read) return
        val viewerNext = state.value.viewerChapters?.nextChapter ?: return
        if (viewerNext.chapter.id != targetChapter.chapter.id) return

        val totalPages = currentChapter.pages?.size ?: 0
        val currentPageIndex = currentChapter.chapter.lastPageRead.coerceAtLeast(0)
        val shouldMarkRead = MeowmiReadCompletion.shouldCountAsRead(
            pageIndex = currentPageIndex,
            pageCount = totalPages,
            advancingToNext = true,
        )
        if (!shouldMarkRead) return

        if (pendingProgressChapter == currentChapter) {
            pendingProgressSave?.cancel()
            pendingProgressChapter = null
        }
        currentChapter.update { it.copy(read = true, lastPageRead = currentPageIndex) }
        writeChapterProgress(currentChapter, onComplete = true)
    }

    /**
     * Called from the activity to load and set the next chapter as active.
     */
    suspend fun loadNextChapter() {
        val current = state.value.viewerChapters ?: return
        val nextChapter = current.nextChapter ?: return
        markCurrentChapterReadIfAdvancing(current.currChapter, nextChapter)
        loadAdjacent(nextChapter)
    }

    /**
     * Called from the activity to load and set the previous chapter as active.
     */
    suspend fun loadPreviousChapter() {
        val prevChapter = state.value.viewerChapters?.prevChapter ?: return
        loadAdjacent(prevChapter)
    }

    /**
     * Loads a chapter from [chapterList] by [chapterId] and navigates to [initialPageIndex].
     *
     * @return `true` if the chapter was found in the loaded chapter list, `false` otherwise.
     */
    fun loadChapterById(
        chapterId: Long,
        initialPageIndex: Int = 0,
        originalPageCount: Int = -1,
        originalFraction: Float = 0f,
        onPositioned: (() -> Unit)? = null,
    ): Boolean {
        if (!::chapterList.isInitialized) return false
        val targetChapter = chapterList.firstOrNull { it.chapter.id == chapterId } ?: return false
        val targetPageIndex = initialPageIndex.coerceAtLeast(0)
        val currentChapter = state.value.currentChapter

        fun position(page: ReaderPage, count: Int) {
            val viewer = state.value.viewer ?: return
            if (
                viewer is WebtoonViewer &&
                page.index == initialPageIndex &&
                count == originalPageCount &&
                originalFraction > 0f && originalFraction <= 1f
            ) {
                viewer.moveToPosition(page, originalFraction)
            } else {
                viewer.moveToPage(page)
            }
            onPositioned?.invoke()
        }

        mutableState.update {
            it.copy(
                drawerVisible = false,
                bookmarksSheetVisible = false,
            )
        }

        if (currentChapter?.chapter?.id == chapterId) {
            val pages = currentChapter.pages ?: return true
            val safeIndex = targetPageIndex.coerceIn(0, pages.lastIndex.coerceAtLeast(0))
            val page = pages.getOrNull(safeIndex) ?: return true
            chapterPageIndex = safeIndex
            currentChapter.requestedPage = safeIndex
            position(page, pages.size)
            return true
        }

        viewModelScope.launch {
            saveChapterProgress()
            updateHistory()
            chapterPageIndex = targetPageIndex
            targetChapter.requestedPage = targetPageIndex
            loadAdjacent(targetChapter)
            val current = state.value.currentChapter
            if (current?.chapter?.id != chapterId) return@launch
            val loadedPages = current.pages
            if (loadedPages.isNullOrEmpty()) return@launch
            val safeIndex = targetPageIndex.coerceIn(0, loadedPages.lastIndex)
            current.requestedPage = safeIndex
            chapterPageIndex = safeIndex
            loadedPages.getOrNull(safeIndex)?.let { page ->
                position(page, loadedPages.size)
            }
        }
        return true
    }

    fun savePanelBookmark(page: ReaderPage? = null) {
        val manga = manga ?: return
        val currentChapter = getCurrentChapter()
        val resolvedPage = page
            ?: currentChapter?.pages?.getOrNull((state.value.currentPage - 1).coerceAtLeast(0))
        val streamProvider = resolvedPage?.stream
        if (resolvedPage == null || resolvedPage.status != Page.State.Ready || streamProvider == null) {
            eventChannel.trySend(Event.PanelBookmark(PanelBookmarkResult.PageNotReady))
            return
        }
        val pageChapter = resolvedPage.chapter.chapter
        val pageIndex = resolvedPage.index

        viewModelScope.launch {
            try {
                meowmiPanelBookmarkRepository.savePanelSnapshot(
                    mangaId = manga.id,
                    mangaTitle = manga.title,
                    chapterId = pageChapter.id,
                    chapterTitle = pageChapter.name,
                    pageIndex = pageIndex,
                    streamProvider = streamProvider,
                )
                mutableState.update { it.copy(snapshotFlashSeq = it.snapshotFlashSeq + 1) }
                eventChannel.trySend(Event.PanelBookmark(PanelBookmarkResult.Saved))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Failed to save panel bookmark" }
                eventChannel.trySend(Event.PanelBookmark(PanelBookmarkResult.Error))
            }
        }
    }

    fun deletePanelBookmark(bookmarkId: Long) {
        viewModelScope.launch {
            try {
                meowmiPanelBookmarkRepository.deleteBookmark(bookmarkId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Failed to delete panel bookmark" }
                eventChannel.trySend(Event.PanelBookmark(PanelBookmarkResult.Error))
            }
        }
    }

    fun setNightPaperTint(value: Int) {
        val coerced = value.coerceIn(0, 55)
        readerPreferences.nightPaperTint.set(coerced)
        mutableState.update { it.copy(nightPaperTint = coerced) }
    }

    fun setAutoScrollSpeed(speed: Float) {
        val coerced = speed.coerceIn(0.5f, 4.0f)
        readerPreferences.autoScrollSpeed.set(coerced)
        mutableState.update { it.copy(autoScrollSpeed = coerced) }
    }

    fun toggleAutoScroll() {
        if (state.value.isAutoScrollActive) {
            closeAutoScroll()
            return
        }
        mutableState.update { current ->
            current.copy(
                isAutoScrollActive = true,
                isAutoScrollPaused = false,
                drawerVisible = false,
                quickControlsVisible = false,
                bookmarksSheetVisible = false,
            )
        }
    }

    fun setSleepTimer(minutes: Int) {
        if (!state.value.isAutoScrollActive || minutes !in MeowmiReaderTools.sleepMinutes) return
        sleepTimer?.cancel()
        sleepDeadline = MeowmiReaderTools.sleepDeadline(minutes, SystemClock.elapsedRealtime())
        mutableState.update { it.copy(sleepMinutes = minutes, sleepRemaining = minutes) }
        refreshSleepTimer()
    }

    // elapsedRealtime includes device sleep, unlike delay. Recheck on resume as well as each tick.
    fun refreshSleepTimer() {
        val deadline = sleepDeadline ?: return
        sleepTimer?.cancel()
        sleepTimer = viewModelScope.launch {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                val remaining = MeowmiReaderTools.minutesLeft(deadline, now)
                if (remaining == 0) {
                    closeAutoScroll()
                    break
                }
                mutableState.update { it.copy(sleepRemaining = remaining) }
                delay(deadline - now - (remaining - 1) * 60_000L)
            }
        }
    }

    fun setAutoScrollPaused(paused: Boolean) {
        mutableState.update { current ->
            if (!current.isAutoScrollActive || current.isAutoScrollPaused == paused) {
                current
            } else {
                current.copy(isAutoScrollPaused = paused)
            }
        }
    }

    fun closeAutoScroll() {
        sleepTimer?.cancel()
        sleepTimer = null
        sleepDeadline = null
        mutableState.update {
            it.copy(
                isAutoScrollActive = false,
                isAutoScrollPaused = false,
                sleepMinutes = 0,
                sleepRemaining = 0,
            )
        }
    }

    fun setDrawerVisible(visible: Boolean) {
        mutableState.update {
            it.copy(
                drawerVisible = visible,
                quickControlsVisible = if (visible) false else it.quickControlsVisible,
                bookmarksSheetVisible = if (visible) false else it.bookmarksSheetVisible,
            )
        }
    }

    fun setQuickControlsVisible(visible: Boolean) {
        mutableState.update {
            it.copy(
                quickControlsVisible = visible,
                drawerVisible = if (visible) false else it.drawerVisible,
                bookmarksSheetVisible = if (visible) false else it.bookmarksSheetVisible,
            )
        }
    }

    fun setBookmarksSheetVisible(visible: Boolean) {
        mutableState.update {
            it.copy(
                bookmarksSheetVisible = visible,
                drawerVisible = if (visible) false else it.drawerVisible,
                quickControlsVisible = if (visible) false else it.quickControlsVisible,
            )
        }
    }

    /**
     * Returns the currently active chapter.
     */
    private fun getCurrentChapter(): ReaderChapter? {
        return state.value.currentChapter
    }

    fun getSource() = state.value.source as? HttpSource

    fun getChapterUrl(): String? {
        val sChapter = getCurrentChapter()?.chapter?.toSChapter() ?: return null
        val source = getSource() ?: return null

        return try {
            source.getChapterUrl(sChapter)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    /**
     * Bookmarks the currently active chapter.
     */
    fun toggleChapterBookmark() {
        val readerChapter = getCurrentChapter() ?: return
        val bookmarked = !readerChapter.chapter.bookmark
        readerChapter.update { it.copy(bookmark = bookmarked) }

        // On Main so quick toggles are saved in order
        viewModelScope.launch {
            val chapter = readerChapter.chapter
            updateChapter.await(
                ChapterUpdate(chapter.id) {
                    bookmark = bookmarked
                },
            )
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

        mutableState.update {
            it.copy(
                bookmarked = bookmarked,
            )
        }
    }

    /**
     * Returns the viewer position used by this manga or the default one.
     */
    fun getMangaReadingMode(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultReadingMode.get()
        val readingMode = ReadingMode.fromPreference(manga?.readingMode?.toInt())
        return when {
            resolveDefault && readingMode == ReadingMode.DEFAULT -> default
            else -> manga?.readingMode?.toInt() ?: default
        }
    }

    private var readingModeJob: Job? = null

    /**
     * Updates the viewer position for the open manga.
     */
    fun setMangaReadingMode(readingMode: ReadingMode) {
        val manga = manga ?: return
        // Only the latest pick matters, and letting an older one finish last would restore its choice
        readingModeJob?.cancel()
        readingModeJob = viewModelScope.launch(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetReadingMode(manga.id, readingMode.flagValue.toLong())
            val updatedManga = getManga.await(manga.id)
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.lastPageRead

                mutableState.update { it.copy(manga = updatedManga) }
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    /**
     * Returns the orientation type used by this manga or the default one.
     */
    fun getMangaOrientation(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultOrientationType.get()
        val orientation = ReaderOrientation.fromPreference(manga?.readerOrientation?.toInt())
        return when {
            resolveDefault && orientation == ReaderOrientation.DEFAULT -> default
            else -> manga?.readerOrientation?.toInt() ?: default
        }
    }

    private var orientationJob: Job? = null

    /**
     * Updates the orientation type for the open manga.
     */
    fun setMangaOrientationType(orientation: ReaderOrientation) {
        val manga = manga ?: return
        // Only the latest pick matters, and letting an older one finish last would restore its choice
        orientationJob?.cancel()
        orientationJob = viewModelScope.launch(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetOrientation(manga.id, orientation.flagValue.toLong())
            val updatedManga = getManga.await(manga.id)
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.lastPageRead

                mutableState.update { it.copy(manga = updatedManga) }
                eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    fun toggleCropBorders(): Boolean {
        val isPagerType = ReadingMode.isPagerType(getMangaReadingMode())
        return if (isPagerType) {
            readerPreferences.cropBorders.toggle()
        } else {
            readerPreferences.cropBordersWebtoon.toggle()
        }
    }

    /**
     * Generate a filename for the given [manga] and [page]
     */
    private fun generateFilename(
        manga: Manga,
        page: ReaderPage,
    ): String {
        val chapter = page.chapter.chapter
        val filenameSuffix = " - ${page.number}"
        return DiskUtil.buildValidFilename(
            "${manga.title} - ${chapter.name}",
            DiskUtil.MAX_FILE_NAME_BYTES - filenameSuffix.byteSize(),
        ) + filenameSuffix
    }

    fun showMenus(visible: Boolean) {
        mutableState.update { it.copy(menuVisible = visible) }
    }

    fun showLoadingDialog() {
        mutableState.update { it.copy(dialog = Dialog.Loading) }
    }

    fun openReadingModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.ReadingModeSelect) }
    }

    fun openOrientationModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.OrientationModeSelect) }
    }

    fun openPageDialog(page: ReaderPage) {
        mutableState.update { it.copy(dialog = Dialog.PageActions(page)) }
    }

    fun openSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.Settings) }
    }

    fun closeDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    fun setBrightnessOverlayValue(value: Int) {
        mutableState.update { it.copy(brightnessOverlayValue = value) }
    }

    /**
     * Saves the image of the selected page on the pictures directory and notifies the UI of the result.
     * There's also a notification to allow sharing the image somewhere else or deleting it.
     */
    fun saveImage() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return

        val notifier = SaveImageNotifier(context)
        notifier.onClear()

        val filename = generateFilename(manga, page)

        // Pictures directory.
        val relativePath = if (readerPreferences.folderPerManga.get()) {
            DiskUtil.buildValidFilename(
                manga.title,
            )
        } else {
            ""
        }

        // The save and its notification outlive the reader, the result event doesn't
        viewModelScope.launch {
            val result = appScope.async {
                try {
                    val uri = imageSaver.save(
                        image = Image.Page(
                            inputStream = page.stream!!,
                            name = filename,
                            location = Location.Pictures.create(relativePath),
                        ),
                    )
                    withContext(Dispatchers.Main) { notifier.onComplete(uri) }
                    SaveImageResult.Success(uri)
                } catch (e: Throwable) {
                    notifier.onError(e.message)
                    SaveImageResult.Error(e)
                }
            }.await()
            eventChannel.send(Event.SavedImage(result))
        }
    }

    /**
     * Shares the image of the selected page and notifies the UI with the path of the file to share.
     * The image must be first copied to the internal partition because there are many possible
     * formats it can come from, like a zipped chapter, in which case it's not possible to directly
     * get a path to the file and it has to be decompressed somewhere first. Only the last shared
     * image will be kept so it won't be taking lots of internal disk space.
     */
    fun shareImage(copyToClipboard: Boolean) {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return

        val destDir = context.cacheImageDir

        val filename = generateFilename(manga, page)

        viewModelScope.launch(Dispatchers.IO) {
            try {
                destDir.deleteRecursively()
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = page.stream!!,
                        name = filename,
                        location = Location.Cache,
                    ),
                )
                eventChannel.send(if (copyToClipboard) Event.CopyImage(uri) else Event.ShareImage(uri, page))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /**
     * Sets the image of the selected page as cover and notifies the UI of the result.
     */
    fun setAsCover() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return
        val stream = page.stream ?: return

        viewModelScope.launch {
            val result = appScope.async {
                try {
                    manga.editCover(coverManager, stream(), updateManga, coverCache)
                    if (manga.isLocal() || manga.favorite) {
                        SetAsCoverResult.Success
                    } else {
                        SetAsCoverResult.AddToLibraryFirst
                    }
                } catch (e: Exception) {
                    SetAsCoverResult.Error
                }
            }.await()
            eventChannel.send(Event.SetCoverResult(result))
        }
    }

    enum class SetAsCoverResult {
        Success,
        AddToLibraryFirst,
        Error,
    }

    enum class PanelBookmarkResult {
        Saved,
        PageNotReady,
        Error,
    }

    sealed interface SaveImageResult {
        class Success(val uri: Uri) : SaveImageResult
        class Error(val error: Throwable) : SaveImageResult
    }

    /**
     * Starts the service that updates the last chapter read in sync services. This operation
     * will run in a background thread and errors are ignored.
     */
    private fun updateTrackChapterRead(readerChapter: ReaderChapter) {
        if (incognitoMode) return
        if (!trackPreferences.autoUpdateTrack.get()) return

        val manga = manga ?: return

        // Reading the last page and leaving right away is common, so it outlives the reader
        appScope.launch {
            val targetMangaId = meowmiMultiSourceRepository
                .getWorkForManga(manga.id)
                ?.primaryMangaId
                ?: manga.id
            trackChapter.await(context, targetMangaId, readerChapter.chapter.chapterNumber)
        }
    }

    /**
     * Enqueues these [chapters] to be deleted when [deletePendingChapters] is called. The download
     * manager handles persisting them across process deaths.
     */
    private suspend fun enqueueDeleteChapters(chapters: List<Chapter>) {
        val manga = manga ?: return
        downloadManager.enqueueChaptersToDelete(chapters, manga)
    }

    /**
     * Deletes all the pending chapters. This operation will run in a background thread and errors
     * are ignored.
     */
    private fun deletePendingChapters() {
        appScope.launch {
            // Progress writes started before leaving may still enqueue the chapter just finished
            progressWrites.withLock {}
            downloadManager.deletePendingChapters()
        }
    }

    @Immutable
    data class State(
        val manga: Manga? = null,
        val source: Source? = null,
        val initError: Throwable? = null,
        val viewerChapters: ViewerChapters? = null,
        val bookmarked: Boolean = false,
        val isLoadingAdjacentChapter: Boolean = false,
        val currentPage: Int = -1,

        /**
         * Viewer used to display the pages (pager, webtoon, ...).
         */
        val viewer: Viewer? = null,
        val dialog: Dialog? = null,
        val menuVisible: Boolean = false,
        @IntRange(from = -100, to = 100) val brightnessOverlayValue: Int = 0,
        val drawerChapters: List<ReaderChapter> = emptyList(),
        val panelBookmarks: List<PanelBookmarkRecord> = emptyList(),
        val isAutoScrollActive: Boolean = false,
        val isAutoScrollPaused: Boolean = false,
        val autoScrollSpeed: Float = 1.5f,
        val sleepMinutes: Int = 0,
        val sleepRemaining: Int = 0,
        val nightPaperTint: Int = 0,
        val drawerVisible: Boolean = false,
        val quickControlsVisible: Boolean = false,
        val bookmarksSheetVisible: Boolean = false,
        val snapshotFlashSeq: Int = 0,
    ) {
        val currentChapter: ReaderChapter?
            get() = viewerChapters?.currChapter

        val totalPages: Int
            get() = currentChapter?.pages?.size ?: -1
    }

    sealed interface Dialog {
        data class PagePicker(val chapterId: Long, val returnPage: Int?) : Dialog
        data object Loading : Dialog
        data object Settings : Dialog
        data object ReadingModeSelect : Dialog
        data object OrientationModeSelect : Dialog
        data class PageActions(val page: ReaderPage) : Dialog
    }

    sealed interface Event {
        data object ReloadViewerChapters : Event
        data object PageChanged : Event
        data class SetOrientation(val orientation: Int) : Event
        data class SetCoverResult(val result: SetAsCoverResult) : Event
        data class PanelBookmark(val result: PanelBookmarkResult) : Event

        data class SavedImage(val result: SaveImageResult) : Event
        data class ShareImage(val uri: Uri, val page: ReaderPage) : Event
        data class CopyImage(val uri: Uri) : Event
    }
}

private val PROGRESS_SAVE_DELAY = 2.seconds
