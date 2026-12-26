package app.tachimeowmi.sync

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import app.tachimeowmi.data.DownloadMode
import app.tachimeowmi.data.MeowmiMetaDatabase
import app.tachimeowmi.data.MeowmiMultiSourceRepository
import app.tachimeowmi.data.MeowmiPanelBookmarkRepository
import app.tachimeowmi.data.MeowmiSampleDataManager
import app.tachimeowmi.data.MeowmiShelfRepository
import app.tachimeowmi.data.ShelfKind
import app.tachimeowmi.data.SyncEntityType
import app.tachimeowmi.data.SyncSnapshotRecord
import app.tachimeowmi.data.SyncTombstoneRecord
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import logcat.LogPriority
import mihon.core.common.extensions.EMPTY
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.DeleteCategory
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.source.local.LocalSource
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Instant

enum class SyncPhase {
    SIGNED_OUT,
    IDLE,
    AUTHORIZING,
    SYNCING,
    NEEDS_REAUTH,
    ERROR,
}

data class SyncCounts(
    val mangaCount: Int = 0,
    val chapterCount: Int = 0,
    val categoryCount: Int = 0,
    val unifiedWorkCount: Int = 0,
    val panelBookmarkCount: Int = 0,
)

data class CloudSyncUiState(
    val phase: SyncPhase = SyncPhase.SIGNED_OUT,
    val isSignedIn: Boolean = false,
    val accountEmail: String? = null,
    val accountDisplayName: String? = null,
    val lastSyncedAt: Long = 0L,
    val lastError: String? = null,
    val statusDetail: String? = null,
    val autoSyncEnabled: Boolean = true,
    val autoSyncIntervalHours: Int = 6,
    val autoSyncOnOpen: Boolean = true,
    val syncLibraryAndProgress: Boolean = true,
    val syncShelvesAndVault: Boolean = true,
    val syncMultiSourceLinks: Boolean = true,
    val syncPanelBookmarks: Boolean = true,
    val lastCounts: SyncCounts = SyncCounts(),
    val pendingResolution: PendingIntent? = null,
)

@Inject
@SingleIn(AppScope::class)
class MeowmiCloudSyncManager(
    private val context: Context,
    @AppCoroutineScope private val scope: CoroutineScope,
    private val preferences: MeowmiSyncPreferences,
    private val authManager: MeowmiDriveAuthManager,
    private val driveClient: MeowmiDriveClient,
    private val metaDatabase: MeowmiMetaDatabase,
    private val getFavorites: GetFavorites,
    private val getCategories: GetCategories,
    private val categoryRepository: CategoryRepository,
    private val deleteCategory: DeleteCategory,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val historyRepository: HistoryRepository,
    private val trackRepository: TrackRepository,
    private val setMangaCategories: SetMangaCategories,
    private val updateManga: UpdateManga,
    private val networkToLocalManga: NetworkToLocalManga,
    private val upsertHistory: UpsertHistory,
    private val meowmiShelfRepository: MeowmiShelfRepository,
    private val meowmiMultiSourceRepository: MeowmiMultiSourceRepository,
    private val meowmiPanelBookmarkRepository: MeowmiPanelBookmarkRepository,
) {
    private val appContext = context.applicationContext
    private val syncMutex = Mutex()
    private val syncActive = AtomicBoolean(false)

    @Volatile
    private var isApplyingSync: Boolean = false

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<CloudSyncUiState> = _state.asStateFlow()

    suspend fun beginSignIn(activity: Activity? = null): Result<Unit> {
        _state.update {
            it.copy(
                phase = SyncPhase.AUTHORIZING,
                lastError = null,
                statusDetail = "Requesting Google Drive permission",
                pendingResolution = null,
            )
        }

        return when (val authResult = authManager.authorizeDriveAppData(activity)) {
            is DriveAuthResult.Authorized -> completeSignInWithToken(authResult.accessToken)
            is DriveAuthResult.NeedsResolution -> {
                _state.update {
                    it.copy(
                        phase = SyncPhase.AUTHORIZING,
                        statusDetail = "Waiting for Google sign-in consent",
                        pendingResolution = authResult.pendingIntent,
                    )
                }
                Result.success(Unit)
            }
            is DriveAuthResult.Unavailable -> {
                setAuthFailure(authResult.message)
                Result.failure(IllegalStateException(authResult.message))
            }
            is DriveAuthResult.Failed -> {
                setAuthFailure(authResult.message)
                Result.failure(authResult.cause ?: IllegalStateException(authResult.message))
            }
        }
    }

    suspend fun onAuthorizationActivityResult(
        resultCode: Int,
        data: Intent?,
        activity: Activity? = null,
    ): Result<Unit> {
        clearPendingResolution()

        return when (val authResult = authManager.extractFromActivityResult(resultCode, data, activity)) {
            is DriveAuthResult.Authorized -> completeSignInWithToken(authResult.accessToken)
            is DriveAuthResult.NeedsResolution -> {
                _state.update {
                    it.copy(
                        phase = SyncPhase.AUTHORIZING,
                        statusDetail = "Waiting for Google sign-in consent",
                        pendingResolution = authResult.pendingIntent,
                    )
                }
                Result.success(Unit)
            }
            is DriveAuthResult.Unavailable -> {
                setAuthFailure(authResult.message)
                Result.failure(IllegalStateException(authResult.message))
            }
            is DriveAuthResult.Failed -> {
                setAuthFailure(authResult.message)
                Result.failure(authResult.cause ?: IllegalStateException(authResult.message))
            }
        }
    }

    fun onAuthorizationLaunchFailed(error: Throwable) {
        clearPendingResolution()
        val detail = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        setAuthFailure("Could not open Google sign-in dialog: $detail")
    }

    fun clearPendingResolution() {
        _state.update { it.copy(pendingResolution = null) }
    }

    suspend fun signOut() {
        syncMutex.withLock {
            MeowmiSyncWorker.cancel(appContext)
            preferences.clearAccountSession()
            _state.update {
                it.copy(
                    phase = SyncPhase.SIGNED_OUT,
                    isSignedIn = false,
                    accountEmail = null,
                    accountDisplayName = null,
                    lastError = null,
                    statusDetail = null,
                    pendingResolution = null,
                )
            }
        }
    }

    suspend fun syncNow(reason: String = "manual"): Result<SyncCounts> {
        if (!preferences.isSignedIn) {
            val message = "Sign in with Google Drive before syncing."
            _state.update {
                it.copy(
                    phase = SyncPhase.SIGNED_OUT,
                    isSignedIn = false,
                    lastError = if (reason == "manual") message else null,
                )
            }
            return Result.failure(IllegalStateException(message))
        }

        val isInteractive = reason.startsWith("manual") || reason == "sign_in"
        syncActive.set(true)
        return try {
            syncMutex.withLock {
                _state.update {
                    it.copy(
                        phase = SyncPhase.SYNCING,
                        lastError = null,
                        statusDetail = "Authorizing Google Drive",
                    )
                }

                when (val authResult = authManager.authorizeDriveAppData()) {
                    is DriveAuthResult.Authorized -> {
                        executeSyncLocked(accessToken = authResult.accessToken, reason = reason)
                    }
                    is DriveAuthResult.NeedsResolution -> {
                        val message = "Reconnect Google Drive to resume cloud sync."
                        _state.update {
                            it.copy(
                                phase = SyncPhase.NEEDS_REAUTH,
                                lastError = message,
                                statusDetail = null,
                                pendingResolution = if (isInteractive) authResult.pendingIntent else null,
                            )
                        }
                        Result.failure(DriveUnauthorizedException(message))
                    }
                    is DriveAuthResult.Unavailable -> {
                        _state.update {
                            it.copy(
                                phase = SyncPhase.ERROR,
                                lastError = authResult.message,
                                statusDetail = null,
                            )
                        }
                        Result.failure(IllegalStateException(authResult.message))
                    }
                    is DriveAuthResult.Failed -> {
                        _state.update {
                            it.copy(
                                phase = SyncPhase.ERROR,
                                lastError = authResult.message,
                                statusDetail = null,
                            )
                        }
                        Result.failure(authResult.cause ?: IllegalStateException(authResult.message))
                    }
                }
            }
        } finally {
            syncActive.set(false)
        }
    }

    fun triggerStaleSyncIfNeeded() {
        if (!preferences.isSignedIn || !preferences.autoSyncOnOpen) return
        if (syncActive.get()) return
        val elapsed = System.currentTimeMillis() - preferences.lastSyncedAt
        if (preferences.lastSyncedAt > 0L && elapsed < STALE_SYNC_THRESHOLD_MS) return

        scope.launch(Dispatchers.IO) {
            runCatching {
                syncNow(reason = "app_open")
            }.onFailure { e ->
                if (e !is CancellationException) {
                    logcat(LogPriority.WARN, e) { "Stale cloud sync skipped or failed" }
                }
            }
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        preferences.autoSyncEnabled = enabled
        _state.update { it.copy(autoSyncEnabled = enabled) }
        reschedulePeriodicWork()
    }

    fun setAutoSyncIntervalHours(hours: Int) {
        val normalized = if (hours in MeowmiSyncPreferences.VALID_INTERVAL_HOURS) {
            hours
        } else {
            MeowmiSyncPreferences.DEFAULT_INTERVAL_HOURS
        }
        preferences.autoSyncIntervalHours = normalized
        _state.update { it.copy(autoSyncIntervalHours = normalized) }
        reschedulePeriodicWork()
    }

    fun setAutoSyncOnOpen(enabled: Boolean) {
        preferences.autoSyncOnOpen = enabled
        _state.update { it.copy(autoSyncOnOpen = enabled) }
    }

    fun setSyncLibraryAndProgress(enabled: Boolean) {
        preferences.syncLibraryAndProgress = enabled
        _state.update { it.copy(syncLibraryAndProgress = enabled) }
    }

    fun setSyncShelvesAndVault(enabled: Boolean) {
        preferences.syncShelvesAndVault = enabled
        _state.update { it.copy(syncShelvesAndVault = enabled) }
    }

    fun setSyncMultiSourceLinks(enabled: Boolean) {
        preferences.syncMultiSourceLinks = enabled
        _state.update { it.copy(syncMultiSourceLinks = enabled) }
    }

    fun setSyncPanelBookmarks(enabled: Boolean) {
        preferences.syncPanelBookmarks = enabled
        _state.update { it.copy(syncPanelBookmarks = enabled) }
    }

    private suspend fun completeSignInWithToken(accessToken: String): Result<Unit> {
        _state.update {
            it.copy(
                phase = SyncPhase.AUTHORIZING,
                statusDetail = "Loading Google account profile",
                lastError = null,
            )
        }

        val profileResult = driveClient.fetchUserProfile(accessToken)
        val profileError = profileResult.exceptionOrNull()
        if (profileError != null) {
            val message = profileError.message ?: "Failed to read Google Drive account profile."
            setAuthFailure(message)
            return Result.failure(profileError)
        }

        val profile = profileResult.getOrNull()
        preferences.isSignedIn = true
        preferences.accountEmail = profile?.emailAddress
        preferences.accountDisplayName = profile?.displayName

        _state.update {
            it.copy(
                phase = SyncPhase.IDLE,
                isSignedIn = true,
                accountEmail = profile?.emailAddress,
                accountDisplayName = profile?.displayName,
                lastError = null,
                statusDetail = "Connected to Google Drive",
                pendingResolution = null,
            )
        }

        reschedulePeriodicWork()

        syncActive.set(true)
        val initialSync = try {
            syncMutex.withLock {
                executeSyncLocked(accessToken = accessToken, reason = "sign_in")
            }
        } finally {
            syncActive.set(false)
        }

        return initialSync.fold(
            onSuccess = { Result.success(Unit) },
            onFailure = { Result.failure(it) },
        )
    }

    private suspend fun executeSyncLocked(
        accessToken: String,
        reason: String,
    ): Result<SyncCounts> = withContext(Dispatchers.IO) {
        try {
            val now = System.currentTimeMillis()
            val syncLibrary = preferences.syncLibraryAndProgress
            val syncShelves = preferences.syncShelvesAndVault
            val syncWorks = preferences.syncMultiSourceLinks
            val syncBookmarks = preferences.syncPanelBookmarks

            _state.update {
                it.copy(
                    phase = SyncPhase.SYNCING,
                    lastError = null,
                    statusDetail = "Collecting local library state",
                )
            }

            val collected = collectLocalEnvelope(
                now = now,
                syncLibrary = syncLibrary,
                syncShelves = syncShelves,
                syncWorks = syncWorks,
                syncBookmarks = syncBookmarks,
            )

            if (syncBookmarks && collected.panelBlobsToUpload.isNotEmpty()) {
                _state.update { it.copy(statusDetail = "Uploading panel bookmark snapshots") }
                for (blob in collected.panelBlobsToUpload) {
                    runCatching {
                        driveClient.uploadPanelBlobIfAbsent(
                            accessToken = accessToken,
                            sha256 = blob.sha256,
                            bytes = blob.bytes,
                        ).getOrThrow()
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        if (e is DriveUnauthorizedException) throw e
                        logcat(LogPriority.WARN, e) { "Skipping failed panel snapshot upload: ${blob.sha256}" }
                    }
                }
            }

            _state.update { it.copy(statusDetail = "Merging with Google Drive") }

            val retryResult = driveClient.syncWithEtagRetry(
                accessToken = accessToken,
                fileName = MeowmiSyncCodec.SYNC_FILE_NAME,
                knownFileId = preferences.lastDriveFileId,
                maxAttempts = MeowmiDriveClient.DEFAULT_MAX_ETAG_ATTEMPTS,
            ) { remote ->
                val baseRemote = remote ?: SyncEnvelopeV1()
                val rawMerged = MeowmiSyncMerger.merge(
                    local = collected.envelope,
                    remote = baseRemote,
                    writerDeviceId = preferences.deviceId,
                    writerPlatform = PLATFORM_ANDROID,
                    now = now,
                )
                applyScopePreservation(
                    merged = rawMerged,
                    remote = baseRemote,
                    syncLibrary = syncLibrary,
                    syncShelves = syncShelves,
                    syncWorks = syncWorks,
                    syncBookmarks = syncBookmarks,
                )
            }

            when (retryResult) {
                is DriveSyncRetryResult.Success -> {
                    _state.update { it.copy(statusDetail = "Applying merged changes locally") }
                    applyMergedToLocal(
                        merged = retryResult.mergedEnvelope,
                        accessToken = accessToken,
                        now = now,
                        syncLibrary = syncLibrary,
                        syncShelves = syncShelves,
                        syncWorks = syncWorks,
                        syncBookmarks = syncBookmarks,
                    )

                    val counts = computeCounts(retryResult.mergedEnvelope)
                    val completedAt = System.currentTimeMillis()
                    preferences.lastDriveFileId = retryResult.fileId
                    preferences.lastSyncedAt = completedAt
                    preferences.lastCounts = counts

                    _state.update {
                        it.copy(
                            phase = SyncPhase.IDLE,
                            isSignedIn = true,
                            lastSyncedAt = completedAt,
                            lastCounts = counts,
                            lastError = null,
                            statusDetail = null,
                            pendingResolution = null,
                        )
                    }
                    logcat(LogPriority.INFO) {
                        "Cloud sync ($reason) succeeded in ${retryResult.attempts} attempt(s): $counts"
                    }
                    Result.success(counts)
                }
                DriveSyncRetryResult.Unauthorized -> {
                    val message = "Google Drive authorization expired. Reconnect to resume syncing."
                    _state.update {
                        it.copy(
                            phase = SyncPhase.NEEDS_REAUTH,
                            lastError = message,
                            statusDetail = null,
                        )
                    }
                    Result.failure(DriveUnauthorizedException(message))
                }
                is DriveSyncRetryResult.ConflictExhausted -> {
                    val message = "Cloud sync conflicted with another device after ${retryResult.attempts} attempts. " +
                        "Tap Sync now to retry."
                    _state.update {
                        it.copy(
                            phase = SyncPhase.ERROR,
                            lastError = message,
                            statusDetail = null,
                        )
                    }
                    Result.failure(IllegalStateException(message))
                }
                is DriveSyncRetryResult.Failed -> {
                    _state.update {
                        it.copy(
                            phase = SyncPhase.ERROR,
                            lastError = retryResult.message,
                            statusDetail = null,
                        )
                    }
                    Result.failure(retryResult.cause ?: IllegalStateException(retryResult.message))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveUnauthorizedException) {
            val message = e.message ?: "Google Drive authorization expired. Reconnect to resume syncing."
            _state.update {
                it.copy(
                    phase = SyncPhase.NEEDS_REAUTH,
                    lastError = message,
                    statusDetail = null,
                )
            }
            Result.failure(e)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Cloud sync ($reason) failed" }
            val message = e.message?.takeIf { it.isNotBlank() } ?: "Cloud sync failed."
            _state.update {
                it.copy(
                    phase = SyncPhase.ERROR,
                    lastError = message,
                    statusDetail = null,
                )
            }
            Result.failure(e)
        }
    }

    private suspend fun collectLocalEnvelope(
        now: Long,
        syncLibrary: Boolean,
        syncShelves: Boolean,
        syncWorks: Boolean,
        syncBookmarks: Boolean,
    ): CollectedLocalState {
        val existingTombstones = metaDatabase.getSyncTombstones()
        val existingSnapshots = metaDatabase.getSyncSnapshots()
        val snapshotByType = existingSnapshots.groupBy { it.entityType }
            .mapValues { (_, list) -> list.associate { it.entityKey to it.updatedAt } }

        val newlyDetectedTombstones = mutableListOf<SyncTombstoneRecord>()

        val mangaMetaHashes = preferences.getMangaMetaHashes()
        val categoryMetaHashes = preferences.getCategoryMetaHashes()
        val chapterFingerprints = preferences.getChapterFingerprints()
        val trackFingerprints = preferences.getTrackFingerprints()

        // 1. Categories + Shelves/Vault
        val syncCategories = mutableListOf<SyncCategoryV1>()
        if (syncShelves) {
            val localCategories = getCategories.await().filterNot { it.isSystemCategory }
            val shelfMetaById = metaDatabase.getAllShelfCategoryMeta()
            val prevCatSnapshots = snapshotByType[SyncEntityType.CATEGORY].orEmpty()
            val currentCatNames = HashSet<String>(localCategories.size)

            for (category in localCategories) {
                currentCatNames.add(category.name)
                val shelfMeta = shelfMetaById[category.id]
                val shelfKindName = shelfMeta?.shelfKind?.name
                val isHiddenVault = shelfMeta?.isHiddenVault
                val currentHash = computeCategoryHash(
                    order = category.order,
                    flags = category.flags,
                    shelfKind = shelfKindName,
                    isHiddenVault = isHiddenVault,
                )
                val prevUpdatedAt = prevCatSnapshots[category.name]
                val prevHash = categoryMetaHashes[category.name]
                val updatedAt = when {
                    prevUpdatedAt != null && prevHash == currentHash -> prevUpdatedAt
                    prevCatSnapshots.isEmpty() -> 0L
                    else -> now
                }
                syncCategories.add(
                    SyncCategoryV1(
                        name = category.name,
                        order = category.order,
                        flags = category.flags,
                        shelfKind = shelfKindName,
                        isHiddenVault = isHiddenVault,
                        updatedAt = updatedAt,
                    ),
                )
            }

            if (!isApplyingSync) {
                for (prevKey in prevCatSnapshots.keys) {
                    if (prevKey !in currentCatNames) {
                        newlyDetectedTombstones.add(
                            SyncTombstoneRecord(
                                entityType = SyncEntityType.CATEGORY,
                                entityKey = prevKey,
                                deletedAt = now,
                            ),
                        )
                    }
                }
            }
        }

        // 2. Favorite Manga, Chapters, History, Tracks
        val syncMangaList = mutableListOf<SyncMangaV1>()
        if (syncLibrary) {
            val favoriteMangas = getFavorites.await()
                .filterNot { MeowmiSampleDataManager.isSampleManga(it) }
            val mangaIds = favoriteMangas.map { it.id }
            val chaptersByManga = if (mangaIds.isNotEmpty()) {
                chapterRepository.getChaptersByMangaIds(mangaIds)
            } else {
                emptyMap()
            }
            val categoriesByManga = if (mangaIds.isNotEmpty()) {
                categoryRepository.getCategoriesByMangaIds(mangaIds)
            } else {
                emptyMap()
            }
            val historyByManga = if (mangaIds.isNotEmpty()) {
                historyRepository.getHistoryByMangaIds(mangaIds)
            } else {
                emptyMap()
            }
            val tracksByManga = if (mangaIds.isNotEmpty()) {
                trackRepository.getTracksByMangaIds(mangaIds)
            } else {
                emptyMap()
            }

            val prevMangaSnapshots = snapshotByType[SyncEntityType.MANGA].orEmpty()
            val currentMangaKeys = HashSet<String>(favoriteMangas.size)

            for (manga in favoriteMangas) {
                val mangaKey = MeowmiSyncCodec.mangaSyncKey(manga.source, manga.url)
                currentMangaKeys.add(mangaKey)

                val categoryNames = categoriesByManga[manga.id]
                    .orEmpty()
                    .filterNot { it.isSystemCategory }
                    .map { it.name }
                    .distinct()
                    .sorted()

                val dateAddedMs = manga.favoriteAt?.toEpochMilliseconds()?.takeIf { it > 0L } ?: 0L
                val genres = manga.genre.orEmpty()
                val currentMetaHash = computeMangaMetaHash(
                    title = manga.title,
                    artist = manga.artist,
                    author = manga.author,
                    description = manga.description,
                    genre = genres,
                    status = manga.status,
                    thumbnailUrl = manga.thumbnailUrl,
                    favorite = manga.favorite,
                    viewerFlags = manga.viewerFlags,
                    chapterFlags = manga.chapterFlags,
                    categories = categoryNames,
                )

                val prevUpdatedAt = prevMangaSnapshots[mangaKey]
                val prevMetaHash = mangaMetaHashes[mangaKey]
                val mangaUpdatedAt = when {
                    prevUpdatedAt != null && prevMetaHash == currentMetaHash -> prevUpdatedAt
                    prevMetaHash != null && prevMetaHash != currentMetaHash -> now
                    dateAddedMs > 0L -> dateAddedMs
                    else -> now
                }

                val localChapters = chaptersByManga[manga.id].orEmpty()
                val chapterUrlById = HashMap<Long, String>(localChapters.size)
                val syncChapters = localChapters.map { ch ->
                    chapterUrlById[ch.id] = ch.url
                    val chFpKey = "$mangaKey|${ch.url}"
                    val chHash = computeChapterStateHash(
                        read = ch.read,
                        bookmark = ch.bookmark,
                        lastPageRead = ch.lastPageRead.toLong(),
                    )
                    val prevFp = chapterFingerprints[chFpKey]
                    val lastModifiedAt = when {
                        prevFp == null -> 0L
                        prevFp.hash == chHash -> prevFp.modifiedAt
                        else -> now
                    }
                    SyncChapterV1(
                        url = ch.url,
                        name = ch.name,
                        scanlator = ch.scanlator,
                        read = ch.read,
                        bookmark = ch.bookmark,
                        lastPageRead = ch.lastPageRead.toLong(),
                        chapterNumber = ch.chapterNumber,
                        sourceOrder = ch.sourceOrder,
                        dateFetch = ch.dateFetch.toEpochMilliseconds().coerceAtLeast(0L),
                        dateUpload = ch.dateUpload?.toEpochMilliseconds()?.coerceAtLeast(0L) ?: 0L,
                        lastModifiedAt = lastModifiedAt,
                    )
                }

                val syncHistory = historyByManga[manga.id]
                    .orEmpty()
                    .mapNotNull { h ->
                        val chapterUrl = chapterUrlById[h.chapterId] ?: return@mapNotNull null
                        val readAtMs = h.readAt?.toEpochMilliseconds()?.takeIf { it > 0L } ?: return@mapNotNull null
                        SyncHistoryV1(
                            chapterUrl = chapterUrl,
                            lastRead = readAtMs,
                            readDuration = h.readDuration.coerceAtLeast(0L),
                        )
                    }

                val syncTracks = tracksByManga[manga.id]
                    .orEmpty()
                    .map { tr ->
                        val trackKey = "$mangaKey|${tr.trackerId}"
                        val trackHash = computeTrackHash(tr)
                        val prevFp = trackFingerprints[trackKey]
                        val trackUpdatedAt = when {
                            prevFp == null -> 0L
                            prevFp.hash == trackHash -> prevFp.modifiedAt
                            else -> now
                        }
                        SyncTrackV1(
                            trackerId = tr.trackerId,
                            remoteId = tr.remoteId,
                            title = tr.title,
                            lastChapterRead = tr.lastChapterRead,
                            totalChapters = tr.totalChapters,
                            status = tr.status,
                            score = tr.score,
                            remoteUrl = tr.remoteUrl,
                            startDate = tr.startDate?.toEpochMilliseconds()?.coerceAtLeast(0L) ?: 0L,
                            finishDate = tr.finishDate?.toEpochMilliseconds()?.coerceAtLeast(0L) ?: 0L,
                            updatedAt = trackUpdatedAt,
                        )
                    }

                syncMangaList.add(
                    SyncMangaV1(
                        source = manga.source,
                        url = manga.url,
                        title = manga.title,
                        artist = manga.artist,
                        author = manga.author,
                        description = manga.description,
                        genre = genres,
                        status = manga.status,
                        thumbnailUrl = manga.thumbnailUrl,
                        favorite = manga.favorite,
                        dateAdded = dateAddedMs,
                        viewerFlags = manga.viewerFlags,
                        chapterFlags = manga.chapterFlags,
                        categories = categoryNames,
                        updatedAt = mangaUpdatedAt,
                        chapters = syncChapters,
                        history = syncHistory,
                        tracks = syncTracks,
                    ),
                )
            }

            if (!isApplyingSync) {
                for (prevKey in prevMangaSnapshots.keys) {
                    if (prevKey !in currentMangaKeys) {
                        newlyDetectedTombstones.add(
                            SyncTombstoneRecord(
                                entityType = SyncEntityType.MANGA,
                                entityKey = prevKey,
                                deletedAt = now,
                            ),
                        )
                    }
                }
            }
        }

        // 3. Multi-Source Unified Works
        val syncWorksList = mutableListOf<SyncUnifiedWorkV1>()
        if (syncWorks) {
            val works = metaDatabase.getAllWorks().values
            val workUpdatedAtMap = metaDatabase.getWorkUpdatedAtMap()
            val prevWorkSnapshots = snapshotByType[SyncEntityType.UNIFIED_WORK].orEmpty()
            val currentWorkKeys = HashSet<String>(works.size)

            for (work in works) {
                val primaryManga = getMangaOrNull(work.primaryMangaId) ?: continue
                if (MeowmiSampleDataManager.isSampleManga(primaryManga)) continue

                val workKey = MeowmiSyncCodec.workSyncKey(primaryManga.source, primaryManga.url)
                currentWorkKeys.add(workKey)

                val sources = work.sources.sortedBy { it.priority }.mapNotNull { link ->
                    val linkedManga = getMangaOrNull(link.mangaId) ?: return@mapNotNull null
                    if (MeowmiSampleDataManager.isSampleManga(linkedManga)) return@mapNotNull null
                    SyncWorkSourceV1(
                        source = linkedManga.source,
                        url = linkedManga.url,
                        priority = link.priority,
                    )
                }
                val updatedAt = workUpdatedAtMap[work.workId]?.takeIf { it > 0L }
                    ?: prevWorkSnapshots[workKey]
                    ?: now

                syncWorksList.add(
                    SyncUnifiedWorkV1(
                        primarySource = primaryManga.source,
                        primaryUrl = primaryManga.url,
                        downloadMode = work.downloadMode.name,
                        checkAllSources = work.checkAllSources,
                        updatedAt = updatedAt,
                        sources = sources,
                    ),
                )
            }

            if (!isApplyingSync) {
                for (prevKey in prevWorkSnapshots.keys) {
                    if (prevKey !in currentWorkKeys) {
                        newlyDetectedTombstones.add(
                            SyncTombstoneRecord(
                                entityType = SyncEntityType.UNIFIED_WORK,
                                entityKey = prevKey,
                                deletedAt = now,
                            ),
                        )
                    }
                }
            }
        }

        // 4. Panel Bookmarks + Snapshots
        val syncBookmarksList = mutableListOf<SyncPanelBookmarkV1>()
        val blobsToUpload = LinkedHashMap<String, PanelBlobUpload>()
        if (syncBookmarks) {
            val localBookmarks = metaDatabase.getAllPanelBookmarks()
            val prevBookmarkSnapshots = snapshotByType[SyncEntityType.PANEL_BOOKMARK].orEmpty()
            val currentBookmarkKeys = HashSet<String>(localBookmarks.size)

            for (record in localBookmarks) {
                val manga = getMangaOrNull(record.mangaId) ?: continue
                if (MeowmiSampleDataManager.isSampleManga(manga)) continue
                val chapter = chapterRepository.getChapterById(record.chapterId) ?: continue

                val bookmarkKey = MeowmiSyncCodec.bookmarkSyncKey(
                    source = manga.source,
                    mangaUrl = manga.url,
                    chapterUrl = chapter.url,
                    pageIndex = record.pageIndex,
                    createdAt = record.createdAt,
                )
                currentBookmarkKeys.add(bookmarkKey)

                var snapshotFileName: String? = null
                var snapshotSha256: String? = null
                val path = record.snapshotPath
                if (!path.isNullOrBlank()) {
                    val file = File(path)
                    if (file.exists() && file.isFile && file.length() in 1L..MeowmiSyncCodec.MAX_PANEL_BLOB_BYTES) {
                        val bytes = runCatching { file.readBytes() }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty() && bytes.size <= MeowmiSyncCodec.MAX_PANEL_BLOB_BYTES) {
                            val sha = MeowmiSyncCodec.sha256Hex(bytes)
                            snapshotSha256 = sha
                            snapshotFileName = MeowmiSyncCodec.panelBlobFileName(sha)
                            blobsToUpload.putIfAbsent(sha, PanelBlobUpload(sha256 = sha, bytes = bytes))
                        }
                    }
                }

                syncBookmarksList.add(
                    SyncPanelBookmarkV1(
                        bookmarkKey = bookmarkKey,
                        source = manga.source,
                        mangaUrl = manga.url,
                        chapterUrl = chapter.url,
                        pageIndex = record.pageIndex,
                        note = record.note,
                        mangaTitle = record.mangaTitle ?: manga.title,
                        chapterTitle = record.chapterTitle ?: chapter.name,
                        createdAt = record.createdAt,
                        snapshotFileName = snapshotFileName,
                        snapshotSha256 = snapshotSha256,
                    ),
                )
            }

            if (!isApplyingSync) {
                for (prevKey in prevBookmarkSnapshots.keys) {
                    if (prevKey !in currentBookmarkKeys) {
                        newlyDetectedTombstones.add(
                            SyncTombstoneRecord(
                                entityType = SyncEntityType.PANEL_BOOKMARK,
                                entityKey = prevKey,
                                deletedAt = now,
                            ),
                        )
                    }
                }
            }
        }

        if (newlyDetectedTombstones.isNotEmpty()) {
            metaDatabase.upsertSyncTombstones(newlyDetectedTombstones)
        }

        val allTombstones = LinkedHashMap<Pair<SyncEntityType, String>, Long>()
        for (record in existingTombstones + newlyDetectedTombstones) {
            val key = record.entityType to record.entityKey
            val prev = allTombstones[key]
            allTombstones[key] = if (prev == null) record.deletedAt else maxOf(prev, record.deletedAt)
        }

        val deletedCategories = mutableListOf<SyncCategoryTombstoneV1>()
        val deletedManga = mutableListOf<SyncMangaTombstoneV1>()
        val deletedWorks = mutableListOf<SyncWorkTombstoneV1>()
        val deletedBookmarks = mutableListOf<SyncBookmarkTombstoneV1>()

        for ((typedKey, deletedAt) in allTombstones) {
            val (type, rawKey) = typedKey
            when (type) {
                SyncEntityType.CATEGORY -> if (syncShelves) {
                    deletedCategories.add(SyncCategoryTombstoneV1(name = rawKey, deletedAt = deletedAt))
                }
                SyncEntityType.MANGA -> if (syncLibrary) {
                    val parsed = MeowmiSyncCodec.parseMangaSyncKey(rawKey) ?: continue
                    deletedManga.add(
                        SyncMangaTombstoneV1(
                            source = parsed.first,
                            url = parsed.second,
                            deletedAt = deletedAt,
                        ),
                    )
                }
                SyncEntityType.UNIFIED_WORK -> if (syncWorks) {
                    val parsed = MeowmiSyncCodec.parseWorkSyncKey(rawKey) ?: continue
                    deletedWorks.add(
                        SyncWorkTombstoneV1(
                            primarySource = parsed.first,
                            primaryUrl = parsed.second,
                            deletedAt = deletedAt,
                        ),
                    )
                }
                SyncEntityType.PANEL_BOOKMARK -> if (syncBookmarks) {
                    deletedBookmarks.add(SyncBookmarkTombstoneV1(bookmarkKey = rawKey, deletedAt = deletedAt))
                }
            }
        }

        val envelope = SyncEnvelopeV1(
            schemaVersion = 1,
            updatedAt = now,
            lastWriterDeviceId = preferences.deviceId,
            lastWriterPlatform = PLATFORM_ANDROID,
            categories = syncCategories,
            deletedCategories = deletedCategories,
            manga = syncMangaList,
            deletedManga = deletedManga,
            unifiedWorks = syncWorksList,
            deletedUnifiedWorks = deletedWorks,
            panelBookmarks = syncBookmarksList,
            deletedPanelBookmarks = deletedBookmarks,
        )

        return CollectedLocalState(
            envelope = envelope,
            panelBlobsToUpload = blobsToUpload.values.toList(),
        )
    }

    private fun applyScopePreservation(
        merged: SyncEnvelopeV1,
        remote: SyncEnvelopeV1,
        syncLibrary: Boolean,
        syncShelves: Boolean,
        syncWorks: Boolean,
        syncBookmarks: Boolean,
    ): SyncEnvelopeV1 {
        return merged.copy(
            categories = if (syncShelves) merged.categories else remote.categories,
            deletedCategories = if (syncShelves) merged.deletedCategories else remote.deletedCategories,
            manga = if (syncLibrary) merged.manga else remote.manga,
            deletedManga = if (syncLibrary) merged.deletedManga else remote.deletedManga,
            unifiedWorks = if (syncWorks) merged.unifiedWorks else remote.unifiedWorks,
            deletedUnifiedWorks = if (syncWorks) merged.deletedUnifiedWorks else remote.deletedUnifiedWorks,
            panelBookmarks = if (syncBookmarks) merged.panelBookmarks else remote.panelBookmarks,
            deletedPanelBookmarks = if (syncBookmarks) merged.deletedPanelBookmarks else remote.deletedPanelBookmarks,
        )
    }

    private suspend fun applyMergedToLocal(
        merged: SyncEnvelopeV1,
        accessToken: String,
        now: Long,
        syncLibrary: Boolean,
        syncShelves: Boolean,
        syncWorks: Boolean,
        syncBookmarks: Boolean,
    ) {
        isApplyingSync = true
        try {
            // 1. Apply Categories + Shelves/Vault
            if (syncShelves) {
                applyCategories(merged)
            }

            // 2. Apply Manga, Chapters, History, Tracks
            if (syncLibrary) {
                applyMangaLibrary(merged, now)
            }

            // 3. Apply Unified Works
            if (syncWorks) {
                applyUnifiedWorks(merged)
            }

            // 4. Apply Panel Bookmarks
            if (syncBookmarks) {
                applyPanelBookmarks(merged, accessToken)
            }

            // 5. Persist merged snapshots, tombstones, and fingerprints for future diffs
            persistPostSyncMetadata(
                merged = merged,
                syncLibrary = syncLibrary,
                syncShelves = syncShelves,
                syncWorks = syncWorks,
                syncBookmarks = syncBookmarks,
            )
        } finally {
            isApplyingSync = false
        }
    }

    private suspend fun applyCategories(merged: SyncEnvelopeV1) {
        val deletedNames = merged.deletedCategories.map { it.name }.toSet()
        val initialCategories = getCategories.await().filterNot { it.isSystemCategory }

        for (cat in initialCategories) {
            if (cat.name in deletedNames) {
                deleteCategory.await(cat.id)
                metaDatabase.deleteShelfCategoryMeta(cat.id)
            }
        }

        val existingAfterDeletes = getCategories.await()
            .filterNot { it.isSystemCategory }
            .associateBy { it.name }

        val toInsert = merged.categories
            .filter { it.name.isNotBlank() && it.name !in existingAfterDeletes }
            .map { NewCategory(name = it.name, flags = it.flags) }
        if (toInsert.isNotEmpty()) {
            categoryRepository.insertAll(toInsert)
        }

        val currentCategoriesByName = getCategories.await()
            .filterNot { it.isSystemCategory }
            .associateBy { it.name }

        for (syncCat in merged.categories) {
            val localCat = currentCategoriesByName[syncCat.name] ?: continue
            if (localCat.flags != syncCat.flags) {
                categoryRepository.updateFlags(localCat.id, syncCat.flags)
            }
            val parsedShelfKind = syncCat.shelfKind?.let { raw ->
                ShelfKind.entries.firstOrNull { it.name == raw }
            }
            if (parsedShelfKind != null) {
                meowmiShelfRepository.setShelfKind(localCat.id, parsedShelfKind)
            }
            if (syncCat.isHiddenVault != null) {
                meowmiShelfRepository.setCategoryHiddenVault(localCat.id, syncCat.isHiddenVault)
            }
        }

        val orderedIds = merged.categories
            .sortedWith(compareBy<SyncCategoryV1>({ it.order }, { it.name }))
            .mapNotNull { currentCategoriesByName[it.name]?.id }
        if (orderedIds.isNotEmpty()) {
            categoryRepository.updateAllOrders(orderedIds)
        }
    }

    private suspend fun applyMangaLibrary(merged: SyncEnvelopeV1, now: Long) {
        val categoriesByName = getCategories.await()
            .filterNot { it.isSystemCategory }
            .associateBy { it.name }

        // Unfavorite tombstoned manga (never touches sample mangas).
        for (tomb in merged.deletedManga) {
            if (isSampleKey(tomb.source, tomb.url)) continue
            val local = mangaRepository.getMangaByUrlAndSourceId(tomb.url, tomb.source) ?: continue
            if (local.favorite) {
                updateManga.await(
                    MangaUpdate(local.id) {
                        favoriteAt = null
                    },
                )
            }
        }

        for (syncManga in merged.manga) {
            if (isSampleKey(syncManga.source, syncManga.url)) continue

            val targetDateAdded = syncManga.dateAdded.takeIf { it > 0L } ?: now
            val targetFavoriteAt = if (syncManga.favorite) {
                Instant.fromEpochMilliseconds(targetDateAdded)
            } else {
                null
            }

            val existing = mangaRepository.getMangaByUrlAndSourceId(syncManga.url, syncManga.source)
            val localManga = if (existing == null) {
                val inserted = networkToLocalManga(
                    Manga(
                        id = -1L,
                        source = syncManga.source,
                        lastUpdate = null,
                        nextUpdate = null,
                        fetchInterval = 0,
                        favoriteAt = targetFavoriteAt,
                        viewerFlags = syncManga.viewerFlags,
                        chapterFlags = syncManga.chapterFlags,
                        coverLastModified = null,
                        url = syncManga.url,
                        title = syncManga.title,
                        artist = syncManga.artist,
                        author = syncManga.author,
                        description = syncManga.description,
                        genre = syncManga.genre.takeIf { it.isNotEmpty() },
                        status = syncManga.status,
                        thumbnailUrl = syncManga.thumbnailUrl,
                        updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
                        initialized = syncManga.description != null ||
                            syncManga.author != null ||
                            syncManga.genre.isNotEmpty(),
                        notes = "",
                        memo = JsonObject.EMPTY,
                    ),
                )
                if (inserted.favorite != syncManga.favorite ||
                    inserted.viewerFlags != syncManga.viewerFlags ||
                    inserted.chapterFlags != syncManga.chapterFlags
                ) {
                    updateManga.await(
                        MangaUpdate(inserted.id) {
                            favoriteAt = targetFavoriteAt
                            viewerFlags = syncManga.viewerFlags
                            chapterFlags = syncManga.chapterFlags
                        },
                    )
                }
                inserted
            } else {
                val favoriteChanged = existing.favorite != syncManga.favorite ||
                    (syncManga.favorite && existing.favoriteAt != targetFavoriteAt && syncManga.dateAdded > 0L)
                if (favoriteChanged ||
                    existing.viewerFlags != syncManga.viewerFlags ||
                    existing.chapterFlags != syncManga.chapterFlags
                ) {
                    updateManga.await(
                        MangaUpdate(existing.id) {
                            if (favoriteChanged) {
                                favoriteAt = targetFavoriteAt
                            }
                            if (existing.viewerFlags != syncManga.viewerFlags) {
                                viewerFlags = syncManga.viewerFlags
                            }
                            if (existing.chapterFlags != syncManga.chapterFlags) {
                                chapterFlags = syncManga.chapterFlags
                            }
                        },
                    )
                }

                val desiredGenres = syncManga.genre.takeIf { it.isNotEmpty() } ?: existing.genre
                val desiredTitle = syncManga.title.ifBlank { existing.title }
                val remoteChanged = desiredTitle != existing.title ||
                    syncManga.author != existing.author ||
                    syncManga.artist != existing.artist ||
                    syncManga.description != existing.description ||
                    desiredGenres != existing.genre ||
                    syncManga.status != existing.status ||
                    (syncManga.thumbnailUrl != null && syncManga.thumbnailUrl != existing.thumbnailUrl)
                if (remoteChanged && desiredTitle.isNotBlank()) {
                    mangaRepository.updateRemote(
                        MangaRemoteUpdate(
                            id = existing.id,
                            title = desiredTitle,
                            author = syncManga.author ?: existing.author,
                            artist = syncManga.artist ?: existing.artist,
                            description = syncManga.description ?: existing.description,
                            genre = desiredGenres,
                            status = syncManga.status,
                            thumbnailUrl = syncManga.thumbnailUrl ?: existing.thumbnailUrl,
                            updateStrategy = existing.updateStrategy,
                            memo = existing.memo,
                            initialized = existing.initialized ||
                                syncManga.description != null ||
                                syncManga.author != null,
                            coverLastModified = existing.coverLastModified,
                        ),
                    )
                }
                existing
            }

            // Categories assignment
            val targetCategoryIds = syncManga.categories
                .mapNotNull { categoriesByName[it]?.id }
                .distinct()
            val currentCategoryIds = categoryRepository.getCategoriesByMangaId(localManga.id)
                .filterNot { it.isSystemCategory }
                .map { it.id }
                .distinct()
            if (targetCategoryIds.toSet() != currentCategoryIds.toSet()) {
                setMangaCategories.await(localManga.id, targetCategoryIds)
            }

            // Chapters
            val existingChapters = chapterRepository.getChapterByMangaId(localManga.id)
            val existingChaptersByUrl = existingChapters.associateBy { it.url }
            val chapterUpdates = mutableListOf<ChapterUpdate>()
            val chaptersToInsert = mutableListOf<Chapter>()

            for (syncCh in syncManga.chapters) {
                val targetLastPage = syncCh.lastPageRead.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                val existingCh = existingChaptersByUrl[syncCh.url]
                if (existingCh != null) {
                    if (existingCh.read != syncCh.read ||
                        existingCh.bookmark != syncCh.bookmark ||
                        existingCh.lastPageRead != targetLastPage
                    ) {
                        chapterUpdates.add(
                            ChapterUpdate(existingCh.id) {
                                read = syncCh.read
                                bookmark = syncCh.bookmark
                                lastPageRead = targetLastPage
                            },
                        )
                    }
                } else {
                    chaptersToInsert.add(
                        Chapter(
                            id = -1L,
                            mangaId = localManga.id,
                            read = syncCh.read,
                            bookmark = syncCh.bookmark,
                            lastPageRead = targetLastPage,
                            dateFetch = Instant.fromEpochMilliseconds(syncCh.dateFetch.coerceAtLeast(0L)),
                            sourceOrder = syncCh.sourceOrder,
                            url = syncCh.url,
                            name = syncCh.name,
                            dateUpload = syncCh.dateUpload.takeIf { it > 0L }
                                ?.let { Instant.fromEpochMilliseconds(it) },
                            chapterNumber = syncCh.chapterNumber,
                            scanlator = syncCh.scanlator,
                            memo = JsonObject.EMPTY,
                        ),
                    )
                }
            }

            if (chapterUpdates.isNotEmpty()) {
                chapterRepository.updateAll(chapterUpdates)
            }
            val insertedChapters = if (chaptersToInsert.isNotEmpty()) {
                chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = chaptersToInsert,
                    updated = emptyList(),
                )
            } else {
                emptyList()
            }

            // History (delta-based duration so history.sq's additive upsert never double-counts)
            if (syncManga.history.isNotEmpty()) {
                val chapterIdByUrl = HashMap<String, Long>(existingChapters.size + insertedChapters.size)
                for (ch in existingChapters) chapterIdByUrl[ch.url] = ch.id
                for (ch in insertedChapters) chapterIdByUrl[ch.url] = ch.id

                val existingHistoryByChapterId = historyRepository.getHistoryByMangaId(localManga.id)
                    .associateBy { it.chapterId }

                for (syncHist in syncManga.history) {
                    if (syncHist.lastRead <= 0L) continue
                    val chapterId = chapterIdByUrl[syncHist.chapterUrl] ?: continue
                    val existingHist = existingHistoryByChapterId[chapterId]
                    val existingReadAt = existingHist?.readAt?.toEpochMilliseconds() ?: 0L
                    val existingDuration = existingHist?.readDuration?.coerceAtLeast(0L) ?: 0L
                    val targetReadAt = maxOf(existingReadAt, syncHist.lastRead)
                    val deltaDuration = (syncHist.readDuration - existingDuration).coerceAtLeast(0L)

                    if (targetReadAt > existingReadAt || deltaDuration > 0L) {
                        upsertHistory.await(
                            HistoryUpdate(
                                chapterId = chapterId,
                                readAt = Instant.fromEpochMilliseconds(targetReadAt),
                                sessionReadDuration = deltaDuration,
                            ),
                        )
                    }
                }
            }

            // Tracks
            if (syncManga.tracks.isNotEmpty()) {
                val existingTracksByTracker = trackRepository.getTracksByMangaId(localManga.id)
                    .associateBy { it.trackerId }
                val tracksToUpsert = mutableListOf<Track>()

                for (syncTrack in syncManga.tracks) {
                    val existingTrack = existingTracksByTracker[syncTrack.trackerId]
                    val desiredStart = syncTrack.startDate.takeIf { it > 0L }
                        ?.let { Instant.fromEpochMilliseconds(it) }
                    val desiredFinish = syncTrack.finishDate.takeIf { it > 0L }
                        ?.let { Instant.fromEpochMilliseconds(it) }
                    val candidate = Track(
                        id = existingTrack?.id ?: 0L,
                        mangaId = localManga.id,
                        trackerId = syncTrack.trackerId,
                        remoteId = syncTrack.remoteId,
                        libraryId = existingTrack?.libraryId,
                        title = syncTrack.title,
                        lastChapterRead = syncTrack.lastChapterRead,
                        totalChapters = syncTrack.totalChapters,
                        status = syncTrack.status,
                        score = syncTrack.score,
                        remoteUrl = syncTrack.remoteUrl,
                        startDate = desiredStart,
                        finishDate = desiredFinish,
                        private = existingTrack?.private ?: false,
                    )
                    if (existingTrack == null || existingTrack != candidate) {
                        tracksToUpsert.add(candidate)
                    }
                }
                if (tracksToUpsert.isNotEmpty()) {
                    trackRepository.upsertAll(tracksToUpsert)
                }
            }
        }
    }

    private suspend fun applyUnifiedWorks(merged: SyncEnvelopeV1) {
        // Delete tombstoned works locally
        for (tomb in merged.deletedUnifiedWorks) {
            val primaryManga = mangaRepository.getMangaByUrlAndSourceId(tomb.primaryUrl, tomb.primarySource)
                ?: continue
            val existingWork = metaDatabase.getWorkByMangaId(primaryManga.id) ?: continue
            for (link in existingWork.sources) {
                meowmiMultiSourceRepository.unlinkSource(existingWork.workId, link.mangaId)
            }
        }

        // Apply active unified works
        for (syncWork in merged.unifiedWorks) {
            val primaryManga = mangaRepository.getMangaByUrlAndSourceId(
                syncWork.primaryUrl,
                syncWork.primarySource,
            ) ?: continue
            if (MeowmiSampleDataManager.isSampleManga(primaryManga)) continue

            val sortedSources = syncWork.sources.sortedBy { it.priority }
            val orderedMangaIds = mutableListOf<Long>()
            orderedMangaIds.add(primaryManga.id)

            var workId: Long? = metaDatabase.getWorkByMangaId(primaryManga.id)?.workId
            for (src in sortedSources) {
                val linkedManga = mangaRepository.getMangaByUrlAndSourceId(src.url, src.source) ?: continue
                if (MeowmiSampleDataManager.isSampleManga(linkedManga)) continue
                if (linkedManga.id !in orderedMangaIds) {
                    orderedMangaIds.add(linkedManga.id)
                }
                if (linkedManga.id != primaryManga.id) {
                    val linkedWork = meowmiMultiSourceRepository.linkSource(
                        primaryMangaId = primaryManga.id,
                        secondaryMangaId = linkedManga.id,
                        secondarySourceId = linkedManga.source,
                    )
                    workId = linkedWork.workId
                }
            }

            val resolvedWorkId = workId ?: continue
            val orderedFromRemote = sortedSources.mapNotNull { src ->
                mangaRepository.getMangaByUrlAndSourceId(src.url, src.source)?.id
            }
            val finalOrder = if (orderedFromRemote.isNotEmpty()) orderedFromRemote else orderedMangaIds
            meowmiMultiSourceRepository.reorderSources(resolvedWorkId, finalOrder)

            val parsedMode = DownloadMode.entries.firstOrNull { it.name == syncWork.downloadMode }
                ?: DownloadMode.WATERFALL_FAILOVER
            meowmiMultiSourceRepository.setDownloadMode(resolvedWorkId, parsedMode)
            meowmiMultiSourceRepository.setCheckAllSources(resolvedWorkId, syncWork.checkAllSources)
        }
    }

    private suspend fun applyPanelBookmarks(
        merged: SyncEnvelopeV1,
        accessToken: String,
    ) {
        val localBookmarks = metaDatabase.getAllPanelBookmarks()
        val localByKey = HashMap<String, Long>(localBookmarks.size)
        for (record in localBookmarks) {
            val manga = getMangaOrNull(record.mangaId) ?: continue
            val chapter = chapterRepository.getChapterById(record.chapterId) ?: continue
            val key = MeowmiSyncCodec.bookmarkSyncKey(
                source = manga.source,
                mangaUrl = manga.url,
                chapterUrl = chapter.url,
                pageIndex = record.pageIndex,
                createdAt = record.createdAt,
            )
            localByKey[key] = record.bookmarkId
        }

        // Delete tombstoned bookmarks
        for (tomb in merged.deletedPanelBookmarks) {
            val existingId = localByKey[tomb.bookmarkKey] ?: continue
            meowmiPanelBookmarkRepository.deleteBookmark(existingId)
            localByKey.remove(tomb.bookmarkKey)
        }

        // Insert missing remote bookmarks
        var insertedAny = false
        for (syncBookmark in merged.panelBookmarks) {
            if (syncBookmark.bookmarkKey in localByKey) continue
            if (isSampleKey(syncBookmark.source, syncBookmark.mangaUrl)) continue

            val manga = mangaRepository.getMangaByUrlAndSourceId(syncBookmark.mangaUrl, syncBookmark.source)
                ?: continue
            val chapter = chapterRepository.getChapterByUrlAndMangaId(syncBookmark.chapterUrl, manga.id)
                ?: continue

            var savedSnapshotPath: String? = null
            val remoteFileName = syncBookmark.snapshotFileName
            if (!remoteFileName.isNullOrBlank()) {
                val blobResult = runCatching {
                    driveClient.downloadPanelBlob(accessToken, remoteFileName).getOrNull()
                }.getOrNull()
                if (blobResult != null && blobResult.isNotEmpty()) {
                    val expectedSha = syncBookmark.snapshotSha256?.lowercase()
                    val actualSha = MeowmiSyncCodec.sha256Hex(blobResult)
                    if (expectedSha.isNullOrBlank() || actualSha == expectedSha) {
                        savedSnapshotPath = writeSyncedPanelSnapshot(
                            mangaId = manga.id,
                            chapterId = chapter.id,
                            pageIndex = syncBookmark.pageIndex,
                            createdAt = syncBookmark.createdAt,
                            bytes = blobResult,
                        )
                    }
                }
            }

            metaDatabase.insertPanelBookmark(
                mangaId = manga.id,
                chapterId = chapter.id,
                pageIndex = syncBookmark.pageIndex,
                note = syncBookmark.note,
                createdAt = syncBookmark.createdAt,
                snapshotPath = savedSnapshotPath,
                mangaTitle = syncBookmark.mangaTitle ?: manga.title,
                chapterTitle = syncBookmark.chapterTitle ?: chapter.name,
            )
            insertedAny = true
        }

        if (insertedAny) {
            // Triggers MeowmiPanelBookmarkRepository to reload its StateFlow cleanly.
            meowmiPanelBookmarkRepository.deleteBookmark(-1L)
        }
    }

    private fun writeSyncedPanelSnapshot(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        createdAt: Long,
        bytes: ByteArray,
    ): String? {
        return runCatching {
            val dir = File(appContext.filesDir, MeowmiPanelBookmarkRepository.SNAPSHOT_DIR_NAME)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "panel_${mangaId}_${chapterId}_${pageIndex}_${createdAt}.jpg")
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.flush()
            }
            file.absolutePath
        }.getOrNull()
    }

    private fun persistPostSyncMetadata(
        merged: SyncEnvelopeV1,
        syncLibrary: Boolean,
        syncShelves: Boolean,
        syncWorks: Boolean,
        syncBookmarks: Boolean,
    ) {
        val existingTombstones = metaDatabase.getSyncTombstones()
        val finalTombstones = mutableListOf<SyncTombstoneRecord>()

        if (syncShelves) {
            merged.deletedCategories.forEach {
                finalTombstones.add(SyncTombstoneRecord(SyncEntityType.CATEGORY, it.name, it.deletedAt))
            }
            metaDatabase.replaceSyncSnapshots(
                SyncEntityType.CATEGORY,
                merged.categories.map {
                    SyncSnapshotRecord(SyncEntityType.CATEGORY, it.name, it.updatedAt)
                },
            )
            preferences.setCategoryMetaHashes(
                merged.categories.associate { cat ->
                    cat.name to computeCategoryHash(cat.order, cat.flags, cat.shelfKind, cat.isHiddenVault)
                },
            )
        } else {
            finalTombstones.addAll(existingTombstones.filter { it.entityType == SyncEntityType.CATEGORY })
        }

        if (syncLibrary) {
            merged.deletedManga.forEach {
                finalTombstones.add(
                    SyncTombstoneRecord(
                        SyncEntityType.MANGA,
                        MeowmiSyncCodec.mangaSyncKey(it.source, it.url),
                        it.deletedAt,
                    ),
                )
            }
            metaDatabase.replaceSyncSnapshots(
                SyncEntityType.MANGA,
                merged.manga.map {
                    SyncSnapshotRecord(
                        SyncEntityType.MANGA,
                        MeowmiSyncCodec.mangaSyncKey(it.source, it.url),
                        it.updatedAt,
                    )
                },
            )

            val newMangaHashes = HashMap<String, String>(merged.manga.size)
            val newChapterFps = HashMap<String, SyncStateFingerprint>()
            val newTrackFps = HashMap<String, SyncStateFingerprint>()
            for (manga in merged.manga) {
                val mangaKey = MeowmiSyncCodec.mangaSyncKey(manga.source, manga.url)
                newMangaHashes[mangaKey] = computeMangaMetaHash(
                    title = manga.title,
                    artist = manga.artist,
                    author = manga.author,
                    description = manga.description,
                    genre = manga.genre,
                    status = manga.status,
                    thumbnailUrl = manga.thumbnailUrl,
                    favorite = manga.favorite,
                    viewerFlags = manga.viewerFlags,
                    chapterFlags = manga.chapterFlags,
                    categories = manga.categories.distinct().sorted(),
                )
                for (ch in manga.chapters) {
                    newChapterFps["$mangaKey|${ch.url}"] = SyncStateFingerprint(
                        hash = computeChapterStateHash(ch.read, ch.bookmark, ch.lastPageRead),
                        modifiedAt = ch.lastModifiedAt,
                    )
                }
                for (tr in manga.tracks) {
                    newTrackFps["$mangaKey|${tr.trackerId}"] = SyncStateFingerprint(
                        hash = computeSyncTrackHash(tr),
                        modifiedAt = tr.updatedAt,
                    )
                }
            }
            preferences.setMangaMetaHashes(newMangaHashes)
            preferences.setChapterFingerprints(newChapterFps)
            preferences.setTrackFingerprints(newTrackFps)
        } else {
            finalTombstones.addAll(existingTombstones.filter { it.entityType == SyncEntityType.MANGA })
        }

        if (syncWorks) {
            merged.deletedUnifiedWorks.forEach {
                finalTombstones.add(
                    SyncTombstoneRecord(
                        SyncEntityType.UNIFIED_WORK,
                        MeowmiSyncCodec.workSyncKey(it.primarySource, it.primaryUrl),
                        it.deletedAt,
                    ),
                )
            }
            metaDatabase.replaceSyncSnapshots(
                SyncEntityType.UNIFIED_WORK,
                merged.unifiedWorks.map {
                    SyncSnapshotRecord(
                        SyncEntityType.UNIFIED_WORK,
                        MeowmiSyncCodec.workSyncKey(it.primarySource, it.primaryUrl),
                        it.updatedAt,
                    )
                },
            )
        } else {
            finalTombstones.addAll(existingTombstones.filter { it.entityType == SyncEntityType.UNIFIED_WORK })
        }

        if (syncBookmarks) {
            merged.deletedPanelBookmarks.forEach {
                finalTombstones.add(
                    SyncTombstoneRecord(SyncEntityType.PANEL_BOOKMARK, it.bookmarkKey, it.deletedAt),
                )
            }
            metaDatabase.replaceSyncSnapshots(
                SyncEntityType.PANEL_BOOKMARK,
                merged.panelBookmarks.map {
                    SyncSnapshotRecord(SyncEntityType.PANEL_BOOKMARK, it.bookmarkKey, it.createdAt)
                },
            )
        } else {
            finalTombstones.addAll(existingTombstones.filter { it.entityType == SyncEntityType.PANEL_BOOKMARK })
        }

        metaDatabase.replaceSyncTombstones(finalTombstones)
    }

    private suspend fun getMangaOrNull(mangaId: Long): Manga? {
        return runCatching { mangaRepository.getMangaById(mangaId) }.getOrNull()
    }

    private fun isSampleKey(source: Long, url: String): Boolean {
        return source == LocalSource.ID && url.startsWith(MeowmiSampleDataManager.SAMPLE_URL_PREFIX)
    }

    private fun computeCounts(envelope: SyncEnvelopeV1): SyncCounts {
        return SyncCounts(
            mangaCount = envelope.manga.size,
            chapterCount = envelope.manga.sumOf { it.chapters.size },
            categoryCount = envelope.categories.size,
            unifiedWorkCount = envelope.unifiedWorks.size,
            panelBookmarkCount = envelope.panelBookmarks.size,
        )
    }

    private fun computeCategoryHash(
        order: Long,
        flags: Long,
        shelfKind: String?,
        isHiddenVault: Boolean?,
    ): String {
        return MeowmiSyncCodec.sha256Hex("$order|$flags|${shelfKind.orEmpty()}|${isHiddenVault ?: ""}")
    }

    private fun computeMangaMetaHash(
        title: String,
        artist: String?,
        author: String?,
        description: String?,
        genre: List<String>,
        status: Long,
        thumbnailUrl: String?,
        favorite: Boolean,
        viewerFlags: Long,
        chapterFlags: Long,
        categories: List<String>,
    ): String {
        val raw = buildString {
            append(title).append('\u001F')
            append(artist.orEmpty()).append('\u001F')
            append(author.orEmpty()).append('\u001F')
            append(description.orEmpty()).append('\u001F')
            append(genre.joinToString(",")).append('\u001F')
            append(status).append('\u001F')
            append(thumbnailUrl.orEmpty()).append('\u001F')
            append(favorite).append('\u001F')
            append(viewerFlags).append('\u001F')
            append(chapterFlags).append('\u001F')
            append(categories.joinToString(","))
        }
        return MeowmiSyncCodec.sha256Hex(raw)
    }

    private fun computeChapterStateHash(read: Boolean, bookmark: Boolean, lastPageRead: Long): String {
        return "$read|$bookmark|$lastPageRead"
    }

    private fun computeTrackHash(track: Track): String {
        val start = track.startDate?.toEpochMilliseconds()?.coerceAtLeast(0L) ?: 0L
        val finish = track.finishDate?.toEpochMilliseconds()?.coerceAtLeast(0L) ?: 0L
        return MeowmiSyncCodec.sha256Hex(
            "${track.remoteId}|${track.title}|${track.lastChapterRead}|${track.totalChapters}|" +
                "${track.status}|${track.score}|${track.remoteUrl}|$start|$finish",
        )
    }

    private fun computeSyncTrackHash(track: SyncTrackV1): String {
        return MeowmiSyncCodec.sha256Hex(
            "${track.remoteId}|${track.title}|${track.lastChapterRead}|${track.totalChapters}|" +
                "${track.status}|${track.score}|${track.remoteUrl}|${track.startDate}|${track.finishDate}",
        )
    }

    private fun setAuthFailure(message: String) {
        val signedIn = preferences.isSignedIn
        _state.update {
            it.copy(
                phase = if (signedIn) SyncPhase.NEEDS_REAUTH else SyncPhase.SIGNED_OUT,
                isSignedIn = signedIn,
                lastError = message,
                statusDetail = null,
                pendingResolution = null,
            )
        }
    }

    private fun reschedulePeriodicWork() {
        val current = _state.value
        if (current.isSignedIn && current.autoSyncEnabled && current.autoSyncIntervalHours > 0) {
            MeowmiSyncWorker.setupTask(
                context = appContext,
                enabled = true,
                intervalHours = current.autoSyncIntervalHours,
            )
        } else {
            MeowmiSyncWorker.cancel(appContext)
        }
    }

    private fun loadInitialState(): CloudSyncUiState {
        val signedIn = preferences.isSignedIn
        return CloudSyncUiState(
            phase = if (signedIn) SyncPhase.IDLE else SyncPhase.SIGNED_OUT,
            isSignedIn = signedIn,
            accountEmail = preferences.accountEmail,
            accountDisplayName = preferences.accountDisplayName,
            lastSyncedAt = preferences.lastSyncedAt,
            autoSyncEnabled = preferences.autoSyncEnabled,
            autoSyncIntervalHours = preferences.autoSyncIntervalHours,
            autoSyncOnOpen = preferences.autoSyncOnOpen,
            syncLibraryAndProgress = preferences.syncLibraryAndProgress,
            syncShelvesAndVault = preferences.syncShelvesAndVault,
            syncMultiSourceLinks = preferences.syncMultiSourceLinks,
            syncPanelBookmarks = preferences.syncPanelBookmarks,
            lastCounts = preferences.lastCounts,
        )
    }

    private class PanelBlobUpload(
        val sha256: String,
        val bytes: ByteArray,
    )

    private data class CollectedLocalState(
        val envelope: SyncEnvelopeV1,
        val panelBlobsToUpload: List<PanelBlobUpload>,
    )

    companion object {
        private const val PLATFORM_ANDROID = "android"
        const val STALE_SYNC_THRESHOLD_MS = 15L * 60L * 1000L
    }
}
