package eu.kanade.tachiyomi.data.library

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.tachimeowmi.data.UpdateRunFailure
import app.tachimeowmi.data.UpdateScope
import app.tachimeowmi.data.WorkSourceLink
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import eu.kanade.tachiyomi.util.system.isConnectedToWifi
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.source.interactor.UpdateMangaFromRemote
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_CHARGING
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_NETWORK_NOT_METERED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_ONLY_ON_WIFI
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_HAS_UNREAD
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_NON_COMPLETED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_NON_READ
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_OUTSIDE_RELEASE_PERIOD
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.SourceNotInstalledException
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalAtomicApi::class)
class LibraryUpdateWorker(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    @Inject private lateinit var sourceManager: SourceManager

    @Inject private lateinit var libraryPreferences: LibraryPreferences

    @Inject private lateinit var downloadManager: DownloadManager

    @Inject private lateinit var getLibraryManga: GetLibraryManga

    @Inject private lateinit var getManga: GetManga

    @Inject private lateinit var getChaptersByMangaId: GetChaptersByMangaId

    @Inject private lateinit var fetchInterval: FetchInterval

    @Inject private lateinit var filterChaptersForDownload: FilterChaptersForDownload

    @Inject private lateinit var updateMangaFromRemote: UpdateMangaFromRemote

    @Inject private lateinit var notifier: LibraryUpdateNotifier

    private var mangaToUpdate: List<LibraryManga> = mutableListOf()
    private var hiddenMangaIds: Set<Long> = emptySet()

    override suspend fun doWork(): Result {
        graph.inject(this)

        val isAutoRun = tags.contains(WORK_NAME_AUTO)
        if (isAutoRun) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                val restrictions = libraryPreferences.autoUpdateDeviceRestrictions.get()
                if ((DEVICE_ONLY_ON_WIFI in restrictions) && !context.isConnectedToWifi()) {
                    return Result.retry()
                }
            }

            // Find a running manual worker. If exists, try again later
            if (context.workManager.isRunning(WORK_NAME_MANUAL)) {
                return Result.retry()
            }
        }

        setForegroundSafely()

        libraryPreferences.lastUpdatedTimestamp.set(Clock.System.now().toEpochMilliseconds())

        val categoryId = inputData.getLong(KEY_CATEGORY, -1L)
        val forceAll = inputData.getBoolean(KEY_FORCE_ALL, false)
        val rawScope = inputData.getString(KEY_SCOPE) ?: libraryPreferences.updateDefaultScope.get()
        val resolvedScope = UpdateScope.entries.firstOrNull { it.name == rawScope } ?: UpdateScope.READING

        val skippedCount = addMangaToQueue(
            categoryId = categoryId,
            scope = resolvedScope,
            forceAll = forceAll,
            isAutoRun = isAutoRun,
        )

        val updateStateStore = graph.meowmiUpdateStateStore
        updateStateStore.startRun(resolvedScope, mangaToUpdate.size)
        if (skippedCount > 0) {
            updateStateStore.recordProgress(completed = 0, newChaptersDelta = 0, skippedDelta = skippedCount)
        }

        return withContext(Dispatchers.IO) {
            try {
                updateChapterList()
                Result.success()
            } catch (e: Exception) {
                if (e is CancellationException) {
                    // Assume success although cancelled
                    Result.success()
                } else {
                    logcat(LogPriority.ERROR, e)
                    Result.failure()
                }
            } finally {
                updateStateStore.finishRun()
                notifier.cancelProgressNotification()
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_LIBRARY_PROGRESS,
            notifier.progressNotificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    /**
     * Adds list of manga to be updated.
     *
     * @param categoryId the ID of the category to update, or -1 if no category specified.
     * @param scope the resolved [UpdateScope] when updating across shelves.
     * @param forceAll whether to bypass manga update restrictions.
     * @param isAutoRun whether this is a scheduled background update.
     * @return the number of skipped manga entries.
     */
    private suspend fun addMangaToQueue(
        categoryId: Long,
        scope: UpdateScope,
        forceAll: Boolean,
        isAutoRun: Boolean,
    ): Int {
        val libraryManga = getLibraryManga.await()
        val shelfRepo = graph.meowmiShelfRepository
        val hiddenCategoryIds = shelfRepo.hiddenCategoryIds()

        fun isHidden(item: LibraryManga): Boolean {
            return hiddenCategoryIds.isNotEmpty() && item.categories.any { it in hiddenCategoryIds }
        }

        val nonHiddenLibrary = libraryManga.filterNot(::isHidden)
        val excludedCategories = libraryPreferences.updateCategoriesExclude.get().mapNotNull { it.toLongOrNull() }
            .toSet()

        val listToUpdate = if (categoryId != -1L) {
            val base = if (isAutoRun) nonHiddenLibrary else libraryManga
            base.filter { categoryId in it.categories }
        } else {
            when (scope) {
                UpdateScope.READING -> {
                    val readingIds = shelfRepo.readingShelfCategoryIds()
                    val readingManga = if (readingIds.isNotEmpty()) {
                        nonHiddenLibrary.filter { it.categories.any { id -> id in readingIds } }
                    } else {
                        emptyList()
                    }
                    readingManga.ifEmpty { nonHiddenLibrary }
                }

                UpdateScope.ALL_ACTIVE -> {
                    val activeIds = shelfRepo.activeShelfCategoryIds()
                    val activeManga = if (activeIds.isNotEmpty()) {
                        nonHiddenLibrary.filter { it.categories.any { id -> id in activeIds } }
                    } else {
                        emptyList()
                    }
                    activeManga.ifEmpty {
                        nonHiddenLibrary.filter { it.manga.status.toInt() != SManga.COMPLETED }
                    }
                }

                UpdateScope.EVERYTHING -> {
                    if (isAutoRun) nonHiddenLibrary else libraryManga
                }
            }.filter { item ->
                if (forceAll || scope == UpdateScope.EVERYTHING) {
                    true
                } else {
                    item.categories.none { it in excludedCategories }
                }
            }
        }

        val bypassRestrictions = forceAll || scope == UpdateScope.EVERYTHING
        val restrictions = libraryPreferences.autoUpdateMangaRestrictions.get()
        val skippedUpdates = mutableListOf<Pair<Manga, String?>>()
        val timeZone = TimeZone.currentSystemDefault()
        val fetchWindowUpperBound = fetchInterval.getWindow(
            Clock.System.now().toLocalDateTime(timeZone).date,
            timeZone,
        ).endInclusive

        mangaToUpdate = listToUpdate
            .filter {
                when {
                    !forceAll && it.manga.updateStrategy == UpdateStrategy.ONLY_FETCH_ONCE && it.totalChapters > 0L -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_always_update),
                        )
                        false
                    }

                    !bypassRestrictions &&
                        MANGA_NON_COMPLETED in restrictions &&
                        it.manga.status.toInt() == SManga.COMPLETED -> {
                        skippedUpdates.add(it.manga to context.stringResource(MR.strings.skipped_reason_completed))
                        false
                    }

                    !bypassRestrictions && MANGA_HAS_UNREAD in restrictions && it.unreadCount != 0L -> {
                        skippedUpdates.add(it.manga to context.stringResource(MR.strings.skipped_reason_not_caught_up))
                        false
                    }

                    !bypassRestrictions &&
                        MANGA_NON_READ in restrictions &&
                        it.totalChapters > 0L &&
                        !it.hasStarted -> {
                        skippedUpdates.add(it.manga to context.stringResource(MR.strings.skipped_reason_not_started))
                        false
                    }

                    !bypassRestrictions &&
                        MANGA_OUTSIDE_RELEASE_PERIOD in restrictions &&
                        it.manga.nextUpdate.let { next -> next != null && next > fetchWindowUpperBound } -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_in_release_period),
                        )
                        false
                    }

                    else -> true
                }
            }
            .sortedBy { it.manga.title }

        hiddenMangaIds = mangaToUpdate
            .filter(::isHidden)
            .mapTo(HashSet()) { it.manga.id }

        notifier.showQueueSizeWarningNotificationIfNeeded(mangaToUpdate)

        if (skippedUpdates.isNotEmpty()) {
            logcat {
                skippedUpdates
                    .groupBy { it.second }
                    .map { (reason, entries) -> "$reason: [${entries.map { it.first.title }.sorted().joinToString()}]" }
                    .joinToString()
            }
        }

        return skippedUpdates.size
    }

    /**
     * Method that updates manga in [mangaToUpdate]. It's called in a background thread, so it's safe
     * to do heavy operations or network calls here.
     * For each manga it calls [updateManga] and updates the notification showing the current
     * progress.
     */
    private suspend fun updateChapterList() {
        val semaphore = Semaphore(5)
        val progressCount = AtomicInt(0)
        val currentlyUpdatingManga = CopyOnWriteArrayList<Manga>()
        val newUpdates = CopyOnWriteArrayList<Pair<Manga, Array<Chapter>>>()
        val failedUpdates = CopyOnWriteArrayList<Pair<Manga, String?>>()
        val hasDownloads = AtomicBoolean(false)
        val timeZone = TimeZone.currentSystemDefault()
        val fetchWindow = fetchInterval.getWindow(Clock.System.now().toLocalDateTime(timeZone).date, timeZone)
        val healthTracker = graph.meowmiSourceHealthTracker
        val multiSourceRepo = graph.meowmiMultiSourceRepository
        val updateStateStore = graph.meowmiUpdateStateStore

        coroutineScope {
            mangaToUpdate.groupBy { it.manga.source }.values
                .sortedByDescending { it.size }
                .map { mangaInSource ->
                    async {
                        semaphore.withPermit {
                            mangaInSource.forEach { libraryManga ->
                                val manga = libraryManga.manga
                                ensureActive()

                                // Don't continue to update if manga is not in library
                                if (getManga.await(manga.id)?.favorite != true) {
                                    return@forEach
                                }

                                withUpdateNotification(
                                    currentlyUpdatingManga,
                                    progressCount,
                                    manga,
                                ) {
                                    var newChaptersDelta = 0
                                    val work = multiSourceRepo.getWorkForManga(manga.id)
                                    val backupLinks = work?.sources
                                        ?.filter { it.mangaId != manga.id }
                                        ?.sortedBy { it.priority }
                                        .orEmpty()

                                    try {
                                        val newChapters = updateManga(manga, fetchWindow)
                                            .sortedByDescending { it.sourceOrder }
                                        healthTracker.recordSuccess(manga.source)

                                        if (newChapters.isNotEmpty()) {
                                            recordNewChapters(
                                                manga = manga,
                                                newChapters = newChapters,
                                                newUpdates = newUpdates,
                                                hasDownloads = hasDownloads,
                                            )
                                            newChaptersDelta += newChapters.size
                                        }

                                        if (work?.checkAllSources == true && backupLinks.isNotEmpty()) {
                                            val primaryChapters = getChaptersByMangaId.await(manga.id)
                                            backupLinks.forEach { link ->
                                                val backupResult = syncBackupSource(
                                                    link = link,
                                                    primaryManga = manga,
                                                    primaryChapters = primaryChapters,
                                                    fetchWindow = fetchWindow,
                                                )
                                                if (backupResult != null && backupResult.second.isNotEmpty()) {
                                                    recordNewChapters(
                                                        manga = backupResult.first,
                                                        newChapters = backupResult.second,
                                                        newUpdates = newUpdates,
                                                        hasDownloads = hasDownloads,
                                                    )
                                                    newChaptersDelta += backupResult.second.size
                                                }
                                            }
                                        }
                                    } catch (e: Throwable) {
                                        if (e is CancellationException) throw e
                                        healthTracker.recordFailure(manga.source, e)

                                        var rescuedByBackup = false
                                        if (backupLinks.isNotEmpty()) {
                                            val primaryChapters = getChaptersByMangaId.await(manga.id)
                                            for (link in backupLinks) {
                                                val backupResult = syncBackupSource(
                                                    link = link,
                                                    primaryManga = manga,
                                                    primaryChapters = primaryChapters,
                                                    fetchWindow = fetchWindow,
                                                )
                                                if (backupResult != null) {
                                                    rescuedByBackup = true
                                                    if (backupResult.second.isNotEmpty()) {
                                                        recordNewChapters(
                                                            manga = backupResult.first,
                                                            newChapters = backupResult.second,
                                                            newUpdates = newUpdates,
                                                            hasDownloads = hasDownloads,
                                                        )
                                                        newChaptersDelta += backupResult.second.size
                                                    }
                                                    if (work?.checkAllSources != true) {
                                                        break
                                                    }
                                                }
                                            }
                                        }

                                        if (!rescuedByBackup) {
                                            val errorMessage = when (e) {
                                                is NoChaptersException -> context.stringResource(
                                                    MR.strings.no_chapters_error,
                                                )
                                                // failedUpdates will already have the source
                                                is SourceNotInstalledException -> context.stringResource(
                                                    MR.strings.loader_not_implemented_error,
                                                )
                                                else -> e.message
                                            }
                                            val maskedTitle = if (manga.id in hiddenMangaIds) {
                                                HIDDEN_MANGA_PLACEHOLDER
                                            } else {
                                                manga.title
                                            }
                                            failedUpdates.add(manga.copy(title = maskedTitle) to errorMessage)
                                            val source = sourceManager.getOrStub(manga.source)
                                            updateStateStore.recordFailure(
                                                UpdateRunFailure(
                                                    mangaId = manga.id,
                                                    mangaTitle = maskedTitle,
                                                    sourceId = manga.source,
                                                    sourceName = source.name,
                                                    reason = errorMessage ?: e.javaClass.simpleName,
                                                    isCloudflare = isCloudflareError(e),
                                                ),
                                            )
                                        }
                                    }

                                    newChaptersDelta
                                }
                            }
                        }
                    }
                }
                .awaitAll()
        }

        notifier.cancelProgressNotification()

        if (newUpdates.isNotEmpty()) {
            notifier.showUpdateNotifications(newUpdates)
            if (hasDownloads.load()) {
                downloadManager.startDownloads()
            }
        }

        if (failedUpdates.isNotEmpty()) {
            val errorFile = writeErrorFile(failedUpdates)
            notifier.showUpdateErrorNotification(
                failedUpdates.size,
                errorFile.getUriCompat(context),
            )
        }
    }

    private suspend fun recordNewChapters(
        manga: Manga,
        newChapters: List<Chapter>,
        newUpdates: CopyOnWriteArrayList<Pair<Manga, Array<Chapter>>>,
        hasDownloads: AtomicBoolean,
    ) {
        val chaptersToDownload = filterChaptersForDownload.await(manga, newChapters)
        if (chaptersToDownload.isNotEmpty()) {
            downloadChapters(manga, chaptersToDownload)
            hasDownloads.store(true)
        }

        // Sources update concurrently, and getAndSet is a separate read and write
        synchronized(libraryPreferences.newUpdatesCount) {
            libraryPreferences.newUpdatesCount.getAndSet { it + newChapters.size }
        }

        newUpdates.add(manga to newChapters.toTypedArray())
    }

    private suspend fun syncBackupSource(
        link: WorkSourceLink,
        primaryManga: Manga,
        primaryChapters: List<Chapter>,
        fetchWindow: ClosedRange<Instant>,
    ): Pair<Manga, List<Chapter>>? {
        val backupManga = getManga.await(link.mangaId) ?: return null
        val backupSource = sourceManager.getOrStub(link.sourceId)
        val healthTracker = graph.meowmiSourceHealthTracker
        val multiSourceRepo = graph.meowmiMultiSourceRepository

        return try {
            val update = updateMangaFromRemote(
                source = backupSource,
                manga = backupManga,
                fetchDetails = false,
                fetchChapters = true,
                fetchWindow = fetchWindow,
            ).getOrThrow()
            healthTracker.recordSuccess(link.sourceId)

            val newChapterNumbers = update.newChapters
                .filter { it.isRecognizedNumber }
                .mapTo(HashSet()) { it.chapterNumber }

            if (newChapterNumbers.isNotEmpty()) {
                primaryChapters
                    .filter {
                        it.isRecognizedNumber &&
                            it.chapterNumber in newChapterNumbers &&
                            (it.read || it.lastPageRead > 0 || it.bookmark)
                    }
                    .forEach { chapter ->
                        multiSourceRepo.syncReadProgressAcrossWork(
                            sourceMangaId = primaryManga.id,
                            chapterNumber = chapter.chapterNumber,
                            read = chapter.read,
                            lastPageRead = chapter.lastPageRead.toLong(),
                            bookmark = chapter.bookmark,
                        )
                    }
            }

            update.manga to update.newChapters.sortedByDescending { it.sourceOrder }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            healthTracker.recordFailure(link.sourceId, e)
            null
        }
    }

    private fun isCloudflareError(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            val simpleName = current.javaClass.simpleName
            val message = current.message.orEmpty()
            if (
                simpleName.contains("Cloudflare", ignoreCase = true) ||
                message.contains("cloudflare", ignoreCase = true) ||
                (current is HttpException && (current.code == 403 || current.code == 503))
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private suspend fun downloadChapters(manga: Manga, chapters: List<Chapter>) {
        // We don't want to start downloading while the library is updating, because websites
        // may don't like it and they could ban the user.
        downloadManager.downloadChapters(manga, chapters, false)
    }

    /**
     * Updates the chapters for the given manga and adds them to the database.
     *
     * @param manga the manga to update.
     * @return a pair of the inserted and removed chapters.
     */
    private suspend fun updateManga(manga: Manga, fetchWindow: ClosedRange<Instant>): List<Chapter> {
        val source = sourceManager.getOrStub(manga.source)

        val update = updateMangaFromRemote(
            source = source,
            manga = manga,
            fetchDetails = libraryPreferences.autoUpdateMetadata.get(),
            fetchChapters = true,
            fetchWindow = fetchWindow,
        )
            .getOrThrow()

        return if (update.manga.favorite) update.newChapters else emptyList()
    }

    private suspend fun withUpdateNotification(
        updatingManga: CopyOnWriteArrayList<Manga>,
        completed: AtomicInt,
        manga: Manga,
        block: suspend () -> Int,
    ) = coroutineScope {
        ensureActive()

        val displayManga = if (manga.id in hiddenMangaIds) {
            manga.copy(title = HIDDEN_MANGA_PLACEHOLDER)
        } else {
            manga
        }
        updatingManga.add(displayManga)
        notifier.showProgressNotification(
            updatingManga,
            completed.load(),
            mangaToUpdate.size,
        )

        val newChaptersDelta = block()

        ensureActive()

        updatingManga.remove(displayManga)
        val completedNow = completed.incrementAndFetch()
        graph.meowmiUpdateStateStore.recordProgress(
            completed = completedNow,
            newChaptersDelta = newChaptersDelta,
            skippedDelta = 0,
        )
        notifier.showProgressNotification(
            updatingManga,
            completedNow,
            mangaToUpdate.size,
        )
    }

    /**
     * Writes basic file of update errors to cache dir.
     */
    private suspend fun writeErrorFile(errors: List<Pair<Manga, String?>>): File {
        try {
            if (errors.isNotEmpty()) {
                val file = context.createFileInCacheDir("mihon_update_errors.txt")
                file.bufferedWriter().use { out ->
                    out.write(context.stringResource(MR.strings.library_errors_help, ERROR_LOG_HELP_URL) + "\n\n")
                    // Error file format:
                    // ! Error
                    //   # Source
                    //     - Manga
                    errors.groupBy({ it.second }, { it.first }).forEach { (error, mangas) ->
                        out.write("\n! ${error}\n")
                        mangas.groupBy { it.source }.forEach { (srcId, mangas) ->
                            val source = sourceManager.getOrStub(srcId)
                            out.write("  # $source\n")
                            mangas.forEach { manga ->
                                out.write("    - ${manga.title}\n")
                            }
                        }
                    }
                }
                return file
            }
        } catch (_: Exception) {}
        return File("")
    }

    companion object {
        private const val TAG = "LibraryUpdate"
        private const val WORK_NAME_AUTO = "LibraryUpdate-auto"
        private const val WORK_NAME_MANUAL = "LibraryUpdate-manual"

        private const val ERROR_LOG_HELP_URL = "https://mihon.app/docs/guides/troubleshooting/"

        private const val MANGA_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 60
        private const val HIDDEN_MANGA_PLACEHOLDER = "Hidden item"

        /**
         * Key for category to update.
         */
        private const val KEY_CATEGORY = "category"

        /**
         * Key for Meowmi update scope (`READING`, `ALL_ACTIVE`, `EVERYTHING`).
         */
        const val KEY_SCOPE = "meowmi_scope"

        /**
         * Key to bypass manga update restrictions for this run.
         */
        const val KEY_FORCE_ALL = "meowmi_force_all"

        fun setupTask(
            context: Context,
            prefInterval: Int? = null,
        ) {
            val preferences = context.appGraph.libraryPreferences
            val interval = prefInterval ?: preferences.autoUpdateInterval.get()
            if (interval > 0) {
                val restrictions = preferences.autoUpdateDeviceRestrictions.get()
                val networkType = if (DEVICE_NETWORK_NOT_METERED in restrictions) {
                    NetworkType.UNMETERED
                } else {
                    NetworkType.CONNECTED
                }
                val networkRequest = NetworkRequest.Builder().apply {
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    if (DEVICE_ONLY_ON_WIFI in restrictions) {
                        addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    }
                    if (DEVICE_NETWORK_NOT_METERED in restrictions) {
                        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    }
                }
                    .build()
                val constraints = Constraints.Builder()
                    // 'networkRequest' only applies to Android 9+, otherwise 'networkType' is used
                    .setRequiredNetworkRequest(networkRequest, networkType)
                    .setRequiresCharging(DEVICE_CHARGING in restrictions)
                    .setRequiresBatteryNotLow(true)
                    .build()

                val request = PeriodicWorkRequestBuilder<LibraryUpdateWorker>(
                    interval.toLong(),
                    TimeUnit.HOURS,
                    10,
                    TimeUnit.MINUTES,
                )
                    .addTag(TAG)
                    .addTag(WORK_NAME_AUTO)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                    .build()

                context.workManager.enqueueUniquePeriodicWork(
                    WORK_NAME_AUTO,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            } else {
                context.workManager.cancelUniqueWork(WORK_NAME_AUTO)
            }
        }

        suspend fun startNow(
            workManager: WorkManager,
            category: Category? = null,
            scope: UpdateScope? = null,
            forceAll: Boolean = false,
        ): Boolean {
            if (workManager.isRunning(TAG)) {
                // Already running either as a scheduled or manual job
                return false
            }

            val inputData = workDataOf(
                KEY_CATEGORY to category?.id,
                KEY_SCOPE to scope?.name,
                KEY_FORCE_ALL to forceAll,
            )
            val request = OneTimeWorkRequestBuilder<LibraryUpdateWorker>()
                .addTag(TAG)
                .addTag(WORK_NAME_MANUAL)
                .setInputData(inputData)
                .build()
            workManager.enqueueUniqueWork(WORK_NAME_MANUAL, ExistingWorkPolicy.KEEP, request)

            return true
        }

        suspend fun stop(context: Context) {
            val workManager = context.workManager
            val workQuery = WorkQuery.Builder.fromTags(listOf(TAG))
                .addStates(listOf(WorkInfo.State.RUNNING))
                .build()
            workManager.getWorkInfosFlow(workQuery).first()
                // Should only return one work but just in case
                .forEach {
                    workManager.cancelWorkById(it.id)

                    // Re-enqueue cancelled scheduled work
                    if (it.tags.contains(WORK_NAME_AUTO)) {
                        setupTask(context)
                    }
                }
        }
    }
}
