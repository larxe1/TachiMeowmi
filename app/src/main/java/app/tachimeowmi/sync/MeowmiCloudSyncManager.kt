package app.tachimeowmi.sync

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import app.tachimeowmi.covers.MeowmiCoverSync
import app.tachimeowmi.covers.MeowmiCoverWorker
import app.tachimeowmi.data.DownloadMode
import app.tachimeowmi.data.MeowmiMetaDatabase
import app.tachimeowmi.data.MeowmiMultiSourceRepository
import app.tachimeowmi.data.MeowmiPanelBookmarkRepository
import app.tachimeowmi.data.MeowmiSampleDataManager
import app.tachimeowmi.data.MeowmiShelfRepository
import app.tachimeowmi.data.PanelBookmarkRecord
import app.tachimeowmi.data.ShelfCategoryMeta
import app.tachimeowmi.data.ShelfKind
import app.tachimeowmi.data.SyncEntityType
import app.tachimeowmi.data.SyncSnapshotRecord
import app.tachimeowmi.data.SyncTombstoneRecord
import app.tachimeowmi.data.SyncedWorkSource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.core.common.extensions.EMPTY
import mihon.core.metro.AppCoroutineScope
import mihon.domain.extension.repository.ExtensionStoreRepository
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.DeleteCategory
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterRemoteUpdate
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
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.source.local.LocalSource
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
    val extensionRepoCount: Int = 0,
    val extensionCount: Int = 0,
)

data class PendingMissingExtension(
    val pkgName: String,
    val name: String,
    val lang: String = "",
    val repoUrl: String? = null,
    val versionCode: Long = 0L,
    val reason: String? = null,
)

data class CloudSyncUiState(
    val phase: SyncPhase = SyncPhase.SIGNED_OUT,
    val isSignedIn: Boolean = false,
    val accountEmail: String? = null,
    val accountDisplayName: String? = null,
    val lastSyncedAt: Long = 0L,
    val lastError: String? = null,
    val oldWriterWarning: String? = null,
    val statusDetail: String? = null,
    val autoSyncEnabled: Boolean = true,
    val autoSyncIntervalHours: Int = 6,
    val autoSyncIntervalMinutes: Int = MeowmiSyncPreferences.DEFAULT_INTERVAL_MINUTES,
    val autoSyncOnOpen: Boolean = true,
    val syncLibraryAndProgress: Boolean = true,
    val syncShelvesAndVault: Boolean = true,
    val syncMultiSourceLinks: Boolean = true,
    val syncPanelBookmarks: Boolean = true,
    val backupDownloadedChapters: Boolean = false,
    val deleteDriveBackupOnLocalDelete: Boolean = false,
    val backupWifiOnly: Boolean = true,
    val hasDriveFileAccess: Boolean = false,
    val lastCounts: SyncCounts = SyncCounts(),
    val pendingMissingExtensions: List<PendingMissingExtension> = emptyList(),
    val isInstallingPendingExtensions: Boolean = false,
    val liveSyncConnected: Boolean = false,
    val liveSyncConfigured: Boolean = false,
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
    private val extensionStoreRepository: ExtensionStoreRepository,
    private val extensionManager: ExtensionManager,
    private val sourcePreferences: SourcePreferences,
    private val basePreferences: BasePreferences,
    private val sourceManager: SourceManager,
    private val stubSourceRepository: StubSourceRepository,
    private val supabaseClient: MeowmiSupabaseClient,
    private val realtimeClient: MeowmiSupabaseRealtimeClient,
) {
    private val appContext = context.applicationContext
    private val syncMutex = Mutex()
    private val syncActive = AtomicBoolean(false)
    private val postReadingSyncJob = AtomicReference<Job?>(null)
    private val pendingBackupRestoreRevivalAt = AtomicLong(0L)
    private val lastReadingPulseAt = AtomicLong(0L)
    private val lastRealtimeSyncTriggerAt = AtomicLong(0L)
    private val pendingDriveFileConsent = AtomicBoolean(false)
    private val pendingDriveFileOnlyConsent = AtomicBoolean(false)

    @Volatile
    private var isApplyingSync: Boolean = false

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<CloudSyncUiState> = _state.asStateFlow()

    init {
        scope.launch {
            realtimeClient.isConnected.collect { connected ->
                val configured = supabaseClient.isConfigured
                _state.update { current ->
                    if (current.liveSyncConnected == connected && current.liveSyncConfigured == configured) {
                        current
                    } else {
                        current.copy(
                            liveSyncConnected = connected,
                            liveSyncConfigured = configured,
                        )
                    }
                }
            }
        }
    }

    suspend fun beginSignIn(activity: Activity? = null): Result<Unit> {
        val includeDriveFile = preferences.backupDownloadedChapters
        pendingDriveFileConsent.set(includeDriveFile)
        pendingDriveFileOnlyConsent.set(false)
        _state.update {
            it.copy(
                phase = SyncPhase.AUTHORIZING,
                lastError = null,
                statusDetail = "Requesting Google Drive permission",
                pendingResolution = null,
            )
        }

        return when (val authResult = authManager.authorizeDriveAppData(activity, includeDriveFile)) {
            is DriveAuthResult.Authorized -> {
                if (includeDriveFile) {
                    preferences.hasDriveFileAccess = true
                    _state.update { it.copy(hasDriveFileAccess = true) }
                    runCatching { appContext.appGraph.meowmiChapterBackupManager.refreshState() }
                }
                pendingDriveFileConsent.set(false)
                completeSignInWithToken(authResult.accessToken)
            }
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
                pendingDriveFileConsent.set(false)
                setAuthFailure(authResult.message)
                Result.failure(IllegalStateException(authResult.message))
            }
            is DriveAuthResult.Failed -> {
                pendingDriveFileConsent.set(false)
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
            is DriveAuthResult.Authorized -> {
                val grantedDriveFile = pendingDriveFileConsent.getAndSet(false)
                val wasDriveFileOnly = pendingDriveFileOnlyConsent.getAndSet(false)
                if (grantedDriveFile) {
                    preferences.hasDriveFileAccess = true
                    _state.update { it.copy(hasDriveFileAccess = true) }
                    runCatching { appContext.appGraph.meowmiChapterBackupManager.refreshState() }
                }
                if (wasDriveFileOnly && preferences.isSignedIn) {
                    _state.update {
                        it.copy(
                            phase = SyncPhase.IDLE,
                            hasDriveFileAccess = preferences.hasDriveFileAccess,
                            lastError = null,
                            statusDetail = "Google Drive file access granted",
                            pendingResolution = null,
                        )
                    }
                    Result.success(Unit)
                } else {
                    completeSignInWithToken(authResult.accessToken)
                }
            }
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
                pendingDriveFileConsent.set(false)
                pendingDriveFileOnlyConsent.set(false)
                setAuthFailure(authResult.message)
                Result.failure(IllegalStateException(authResult.message))
            }
            is DriveAuthResult.Failed -> {
                pendingDriveFileConsent.set(false)
                pendingDriveFileOnlyConsent.set(false)
                setAuthFailure(authResult.message)
                Result.failure(authResult.cause ?: IllegalStateException(authResult.message))
            }
        }
    }

    fun onAuthorizationLaunchFailed(error: Throwable) {
        pendingDriveFileConsent.set(false)
        pendingDriveFileOnlyConsent.set(false)
        clearPendingResolution()
        val detail = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        setAuthFailure("Could not open Google sign-in dialog: $detail")
    }

    fun clearPendingResolution() {
        _state.update { it.copy(pendingResolution = null) }
    }

    suspend fun signOut() {
        syncMutex.withLock {
            stopLiveSyncSession()
            supabaseClient.clearSession()
            MeowmiSyncWorker.cancel(appContext)
            MeowmiChapterBackupWorker.cancelAll(appContext)
            pendingDriveFileConsent.set(false)
            pendingDriveFileOnlyConsent.set(false)
            preferences.clearAccountSession()
            metaDatabase.clearAllSyncMetadata()
            runCatching { appContext.appGraph.meowmiChapterBackupManager.clearSessionCache() }
            _state.update {
                it.copy(
                    phase = SyncPhase.SIGNED_OUT,
                    isSignedIn = false,
                    accountEmail = null,
                    accountDisplayName = null,
                    lastSyncedAt = 0L,
                    lastCounts = SyncCounts(),
                    hasDriveFileAccess = false,
                    lastError = null,
                    oldWriterWarning = null,
                    statusDetail = null,
                    pendingMissingExtensions = emptyList(),
                    isInstallingPendingExtensions = false,
                    liveSyncConnected = false,
                    pendingResolution = null,
                )
            }
        }
    }

    suspend fun installPendingExtensions(): Result<Int> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val pendingList = _state.value.pendingMissingExtensions
            if (pendingList.isEmpty()) {
                return@withContext Result.success(0)
            }

            _state.update {
                it.copy(
                    isInstallingPendingExtensions = true,
                    lastError = null,
                    statusDetail = "Checking available extensions",
                )
            }

            try {
                runCatching { extensionManager.findAvailableExtensions() }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        logcat(LogPriority.WARN, e) { "Failed to refresh extension listings before install" }
                    }
                val available = runCatching { extensionStoreRepository.fetchExtensions() }
                    .onFailure { e -> if (e is CancellationException) throw e }
                    .getOrDefault(emptyList())
                val priorityOrder = sourcePreferences.extensionStorePriority.get()

                val installedNow = (extensionManager.getLoadedExtensions() + extensionManager.getNotLoadedExtensions())
                    .mapTo(HashSet()) { MeowmiSyncCodec.normalizePkgName(it.pkgName) }

                val remaining = mutableListOf<PendingMissingExtension>()
                val newlyInstalled = mutableListOf<SyncExtensionV1>()
                var installedCount = 0

                for (pending in pendingList) {
                    val normalizedPkg = MeowmiSyncCodec.normalizePkgName(pending.pkgName)
                    if (normalizedPkg in installedNow) {
                        installedCount++
                        continue
                    }
                    val syncExt = SyncExtensionV1(
                        pkgName = normalizedPkg,
                        name = pending.name,
                        lang = pending.lang,
                        repoUrl = pending.repoUrl,
                        versionCode = pending.versionCode,
                    )
                    val offer = selectAvailableExtensionOffer(syncExt, available, priorityOrder)
                    if (offer == null) {
                        remaining.add(pending.copy(reason = "Not found in configured extension stores"))
                        continue
                    }

                    _state.update {
                        it.copy(statusDetail = "Installing ${pending.name.ifBlank { pending.pkgName }}")
                    }
                    val installedOk = installExtensionWithTimeout(
                        offer = offer,
                        timeoutMs = INTERACTIVE_EXTENSION_INSTALL_TIMEOUT_MS,
                    )
                    if (installedOk) {
                        installedNow.add(normalizedPkg)
                        newlyInstalled.add(
                            syncExt.copy(
                                name = offer.name,
                                lang = offer.lang,
                                repoUrl = MeowmiSyncCodec.normalizeRepoUrl(offer.store.indexUrl),
                                versionCode = offer.versionCode,
                                updatedAt = System.currentTimeMillis(),
                            ),
                        )
                        installedCount++
                    } else {
                        remaining.add(pending.copy(reason = "Installation did not complete"))
                    }
                }

                if (newlyInstalled.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    metaDatabase.upsertSyncSnapshots(
                        newlyInstalled.map {
                            SyncSnapshotRecord(
                                entityType = SyncEntityType.EXTENSION,
                                entityKey = it.pkgName,
                                updatedAt = now,
                            )
                        },
                    )
                    val updatedHashes = preferences.getExtensionMetaHashes().toMutableMap()
                    for (ext in newlyInstalled) {
                        updatedHashes[ext.pkgName] = computeExtensionHash(
                            name = ext.name,
                            lang = ext.lang,
                            repoUrl = ext.repoUrl,
                            versionCode = ext.versionCode,
                        )
                    }
                    preferences.setExtensionMetaHashes(updatedHashes)
                }

                _state.update {
                    it.copy(
                        pendingMissingExtensions = remaining,
                        isInstallingPendingExtensions = false,
                        statusDetail = null,
                    )
                }
                Result.success(installedCount)
            } catch (e: CancellationException) {
                _state.update {
                    it.copy(
                        isInstallingPendingExtensions = false,
                        statusDetail = null,
                    )
                }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed installing pending synced extensions" }
                _state.update {
                    it.copy(
                        isInstallingPendingExtensions = false,
                        lastError = e.message ?: "Failed to install missing extensions.",
                        statusDetail = null,
                    )
                }
                Result.failure(e)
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

                val includeDriveFile = preferences.backupDownloadedChapters
                pendingDriveFileConsent.set(includeDriveFile)
                pendingDriveFileOnlyConsent.set(false)
                when (val authResult = authManager.authorizeDriveAppData(includeDriveFile = includeDriveFile)) {
                    is DriveAuthResult.Authorized -> {
                        if (includeDriveFile) {
                            preferences.hasDriveFileAccess = true
                            _state.update { it.copy(hasDriveFileAccess = true) }
                            runCatching { appContext.appGraph.meowmiChapterBackupManager.refreshState() }
                        }
                        pendingDriveFileConsent.set(false)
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
                        pendingDriveFileConsent.set(false)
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
                        pendingDriveFileConsent.set(false)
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

    fun triggerForegroundPeriodicSyncIfDue() {
        if (!preferences.isSignedIn || !preferences.autoSyncEnabled) return
        if (syncActive.get()) return
        val elapsed = System.currentTimeMillis() - preferences.lastSyncedAt
        if (preferences.lastSyncedAt > 0L && elapsed < FOREGROUND_SYNC_MIN_GAP_MS) return

        scope.launch(Dispatchers.IO) {
            runCatching {
                syncNow(reason = "foreground_periodic")
            }.onFailure { e ->
                if (e !is CancellationException) {
                    logcat(LogPriority.WARN, e) { "Foreground periodic cloud sync skipped or failed" }
                }
            }
        }
    }

    fun schedulePostReadingSync() {
        if (!preferences.isSignedIn || !preferences.autoSyncEnabled) return
        val newJob = scope.launch(Dispatchers.IO) {
            delay(POST_READING_DEBOUNCE_MS)
            if (!preferences.isSignedIn || !preferences.autoSyncEnabled) return@launch
            if (syncActive.get()) return@launch
            runCatching {
                syncNow(reason = "post_reading")
            }.onFailure { e ->
                if (e !is CancellationException) {
                    logcat(LogPriority.WARN, e) { "Post-reading cloud sync skipped or failed" }
                }
            }
        }
        postReadingSyncJob.getAndSet(newJob)?.cancel()
    }

    fun startLiveSyncSession(lifecycleScope: CoroutineScope) {
        if (!preferences.isSignedIn || !supabaseClient.isConfigured) {
            stopLiveSyncSession()
            return
        }
        realtimeClient.start(
            scope = lifecycleScope,
            localDeviceId = preferences.deviceId,
            accessTokenProvider = { resolveSupabaseAccessToken() },
            onRemotePulse = { triggerRealtimeSyncIfAllowed() },
        )
    }

    fun stopLiveSyncSession() {
        realtimeClient.stop()
    }

    fun triggerRealtimeSyncIfAllowed() {
        if (!preferences.isSignedIn || !preferences.autoSyncEnabled) return
        if (syncActive.get()) return
        val now = System.currentTimeMillis()
        val prev = lastRealtimeSyncTriggerAt.get()
        if (prev > 0L && now - prev < REALTIME_SYNC_COOLDOWN_MS) return
        if (!lastRealtimeSyncTriggerAt.compareAndSet(prev, now)) return

        scope.launch(Dispatchers.IO) {
            runCatching {
                syncNow(reason = "realtime_nudge")
            }.onFailure { e ->
                if (e !is CancellationException) {
                    logcat(LogPriority.WARN, e) { "Realtime-triggered cloud sync skipped or failed" }
                }
            }
        }
    }

    fun publishReadingPositionPulse(
        mangaKey: String,
        mangaTitle: String,
        chapterNumber: Double?,
        pageIndex: Int,
        pageCount: Int,
    ) {
        if (!preferences.isSignedIn || !preferences.autoSyncEnabled || !supabaseClient.isConfigured) return
        if (basePreferences.incognitoMode.get()) return
        if (mangaKey.isBlank()) return

        val now = System.currentTimeMillis()
        val prev = lastReadingPulseAt.get()
        if (prev > 0L && now - prev < READING_PULSE_MIN_GAP_MS) return
        if (!lastReadingPulseAt.compareAndSet(prev, now)) return

        val localDeviceId = preferences.deviceId
        scope.launch(Dispatchers.IO) {
            runCatching {
                val googleToken = if (supabaseClient.getCachedSession()?.isValid(now) == true) {
                    null
                } else {
                    (
                        authManager.authorizeDriveAppData(
                            includeDriveFile = preferences.backupDownloadedChapters,
                        ) as? DriveAuthResult.Authorized
                        )?.accessToken
                }
                supabaseClient.publishSyncPulse(
                    deviceId = localDeviceId,
                    eventKind = MeowmiSupabaseClient.EVENT_READING_POSITION,
                    mangaKey = mangaKey,
                    mangaTitle = mangaTitle,
                    chapterNumber = chapterNumber,
                    pageIndex = pageIndex,
                    pageCount = pageCount,
                    googleAccessToken = googleToken,
                    nowMs = now,
                )
            }
        }
    }

    private suspend fun resolveSupabaseAccessToken(): String? {
        if (!preferences.isSignedIn || !supabaseClient.isConfigured) return null
        supabaseClient.ensureValidSession()?.let { return it.accessToken }
        val authResult = authManager.authorizeDriveAppData(
            includeDriveFile = preferences.backupDownloadedChapters,
        )
        val googleToken = (authResult as? DriveAuthResult.Authorized)?.accessToken ?: return null
        return supabaseClient.ensureValidSession(googleAccessToken = googleToken)?.accessToken
    }

    /**
     * Called after a `.tachibk` backup restore succeeds on Android.
     * Clears local deletion tombstones so restored entries revive cleanly with `nowMs` instead of
     * being suppressed by older deletions, and launches an immediate non-blocking sync when signed in.
     */
    fun onBackupRestored() {
        val now = System.currentTimeMillis()
        pendingBackupRestoreRevivalAt.set(now)
        runCatching {
            metaDatabase.clearAllSyncTombstones()
        }.onFailure { e ->
            logcat(LogPriority.WARN, e) { "Failed to clear local sync tombstones after backup restore" }
        }

        if (!preferences.isSignedIn) return

        scope.launch(Dispatchers.IO) {
            runCatching {
                syncNow(reason = "backup_restore")
            }.onFailure { e ->
                if (e !is CancellationException) {
                    logcat(LogPriority.WARN, e) { "Post-backup-restore cloud sync failed" }
                }
            }
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        preferences.autoSyncEnabled = enabled
        _state.update { it.copy(autoSyncEnabled = enabled) }
        reschedulePeriodicWork()
    }

    fun setAutoSyncIntervalMinutes(minutes: Int) {
        val normalized = if (minutes in MeowmiSyncPreferences.VALID_INTERVAL_MINUTES) {
            minutes
        } else {
            MeowmiSyncPreferences.DEFAULT_INTERVAL_MINUTES
        }
        preferences.autoSyncIntervalMinutes = normalized
        _state.update {
            it.copy(
                autoSyncIntervalMinutes = normalized,
                autoSyncIntervalHours = preferences.autoSyncIntervalHours,
            )
        }
        reschedulePeriodicWork()
    }

    fun setAutoSyncIntervalHours(hours: Int) {
        val normalized = if (hours in MeowmiSyncPreferences.VALID_INTERVAL_HOURS) {
            hours
        } else {
            MeowmiSyncPreferences.DEFAULT_INTERVAL_HOURS
        }
        preferences.autoSyncIntervalHours = normalized
        _state.update {
            it.copy(
                autoSyncIntervalHours = preferences.autoSyncIntervalHours,
                autoSyncIntervalMinutes = preferences.autoSyncIntervalMinutes,
            )
        }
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

    suspend fun setBackupDownloadedChapters(
        enabled: Boolean,
        activity: Activity? = null,
    ): Result<Unit> {
        preferences.backupDownloadedChapters = enabled
        _state.update { it.copy(backupDownloadedChapters = enabled) }
        if (!enabled) {
            MeowmiChapterBackupWorker.cancelAll(appContext)
            runCatching { appContext.appGraph.meowmiChapterBackupManager.refreshState() }
            return Result.success(Unit)
        }
        runCatching { appContext.appGraph.meowmiChapterBackupManager.refreshState() }
        if (preferences.isSignedIn && !preferences.hasDriveFileAccess) {
            return requestDriveFileAccess(activity)
        }
        return Result.success(Unit)
    }

    suspend fun requestDriveFileAccess(activity: Activity? = null): Result<Unit> {
        pendingDriveFileConsent.set(true)
        pendingDriveFileOnlyConsent.set(preferences.isSignedIn)
        _state.update {
            it.copy(
                lastError = null,
                statusDetail = "Requesting Google Drive file access",
                pendingResolution = null,
            )
        }
        return when (val authResult = authManager.authorizeDriveAppData(activity = activity, includeDriveFile = true)) {
            is DriveAuthResult.Authorized -> {
                pendingDriveFileConsent.set(false)
                pendingDriveFileOnlyConsent.set(false)
                preferences.hasDriveFileAccess = true
                _state.update {
                    it.copy(
                        hasDriveFileAccess = true,
                        lastError = null,
                        statusDetail = "Google Drive file access granted",
                        pendingResolution = null,
                    )
                }
                runCatching { appContext.appGraph.meowmiChapterBackupManager.refreshState() }
                Result.success(Unit)
            }
            is DriveAuthResult.NeedsResolution -> {
                _state.update {
                    it.copy(
                        statusDetail = "Waiting for Google Drive file access consent",
                        pendingResolution = authResult.pendingIntent,
                    )
                }
                Result.success(Unit)
            }
            is DriveAuthResult.Unavailable -> {
                pendingDriveFileConsent.set(false)
                pendingDriveFileOnlyConsent.set(false)
                _state.update {
                    it.copy(
                        lastError = authResult.message,
                        statusDetail = null,
                    )
                }
                Result.failure(IllegalStateException(authResult.message))
            }
            is DriveAuthResult.Failed -> {
                pendingDriveFileConsent.set(false)
                pendingDriveFileOnlyConsent.set(false)
                _state.update {
                    it.copy(
                        lastError = authResult.message,
                        statusDetail = null,
                    )
                }
                Result.failure(authResult.cause ?: IllegalStateException(authResult.message))
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun setDeleteDriveBackupOnLocalDelete(enabled: Boolean) {
        // Automatic local-to-cloud deletion is disabled by policy (cloudDeletePolicyVersion = 2).
        preferences.deleteDriveBackupOnLocalDelete = false
        _state.update { it.copy(deleteDriveBackupOnLocalDelete = false) }
    }

    fun setBackupWifiOnly(enabled: Boolean) {
        preferences.backupWifiOnly = enabled
        _state.update { it.copy(backupWifiOnly = enabled) }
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
            if (profileError is DriveApiDisabledException) {
                val signedIn = preferences.isSignedIn
                _state.update {
                    it.copy(
                        phase = if (signedIn) SyncPhase.ERROR else SyncPhase.SIGNED_OUT,
                        isSignedIn = signedIn,
                        lastError = message,
                        statusDetail = null,
                        pendingResolution = null,
                    )
                }
            } else {
                setAuthFailure(message)
            }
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
            val revivalToken = pendingBackupRestoreRevivalAt.get()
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
                reviveRestoredEntries = revivalToken > 0L,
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
                        if (e is DriveUnauthorizedException || e is DriveApiDisabledException) throw e
                        logcat(LogPriority.WARN, e) { "Skipping failed panel snapshot upload: ${blob.sha256}" }
                    }
                }
            }

            _state.update { it.copy(statusDetail = "Merging with Google Drive") }

            val activeAccountEmail = preferences.accountEmail
            val activeDeviceId = preferences.deviceId
            val retryResult = driveClient.syncPerDevice(
                accessToken = accessToken,
                deviceId = activeDeviceId,
                knownLocalFileId = preferences.getDeviceSyncFileId(activeAccountEmail, activeDeviceId),
                previousLegacyFingerprints = preferences.getLegacySyncFileFingerprints(activeAccountEmail),
                maxAttempts = MeowmiDriveClient.DEFAULT_MAX_ETAG_ATTEMPTS,
            ) { remoteReduced ->
                val rawMerged = MeowmiSyncMerger.merge(
                    local = collected.envelope,
                    remote = remoteReduced,
                    writerDeviceId = activeDeviceId,
                    writerPlatform = PLATFORM_ANDROID,
                    now = now,
                )
                applyScopePreservation(
                    merged = rawMerged,
                    remote = remoteReduced,
                    syncLibrary = syncLibrary,
                    syncShelves = syncShelves,
                    syncWorks = syncWorks,
                    syncBookmarks = syncBookmarks,
                )
            }

            when (retryResult) {
                is DrivePerDeviceSyncResult.Success -> {
                    _state.update { it.copy(statusDetail = "Applying merged changes locally") }
                    // Apply locally and advance snapshots/tombstones ONLY after upload HTTP 200/201 succeeds.
                    val pendingMissing = applyMergedToLocal(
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
                    if (revivalToken > 0L) {
                        pendingBackupRestoreRevivalAt.compareAndSet(revivalToken, 0L)
                    }
                    preferences.setDeviceSyncFileId(
                        accountEmail = activeAccountEmail,
                        fileId = retryResult.localDeviceFileId,
                        deviceId = activeDeviceId,
                    )
                    preferences.setLegacySyncFileFingerprints(
                        accountEmail = activeAccountEmail,
                        fingerprints = retryResult.legacyFingerprints,
                    )
                    preferences.oldWriterWarning = retryResult.oldWriterWarning
                    preferences.lastSyncedAt = completedAt
                    preferences.lastCounts = counts

                    _state.update {
                        it.copy(
                            phase = SyncPhase.IDLE,
                            isSignedIn = true,
                            lastSyncedAt = completedAt,
                            lastCounts = counts,
                            pendingMissingExtensions = pendingMissing,
                            lastError = null,
                            oldWriterWarning = retryResult.oldWriterWarning,
                            statusDetail = null,
                            pendingResolution = null,
                        )
                    }
                    logcat(LogPriority.INFO) {
                        "Cloud sync ($reason) succeeded in ${retryResult.attempts} attempt(s): " +
                            "file=${retryResult.localDeviceFileName}, $counts, " +
                            "pendingMissingExtensions=${pendingMissing.size}, " +
                            "oldWriterWarning=${retryResult.oldWriterWarning != null}"
                    }
                    // Titles that just arrived may have no cover yet; repair them and share covers with the desktop.
                    runCatching { MeowmiCoverWorker.enqueue(appContext, manual = false) }
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            supabaseClient.publishSyncPulse(
                                deviceId = activeDeviceId,
                                eventKind = MeowmiSupabaseClient.EVENT_DRIVE_SYNCED,
                                driveSyncedAt = completedAt,
                                googleAccessToken = accessToken,
                                nowMs = completedAt,
                            )
                        }
                    }
                    Result.success(counts)
                }
                is DrivePerDeviceSyncResult.Paused -> {
                    // Retain local tombstones and sync snapshots untouched when remote decode/schema pauses sync.
                    _state.update {
                        it.copy(
                            phase = SyncPhase.ERROR,
                            lastError = retryResult.reason,
                            statusDetail = null,
                        )
                    }
                    Result.failure(retryResult.cause ?: IllegalStateException(retryResult.reason))
                }
                DrivePerDeviceSyncResult.Unauthorized -> {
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
                is DrivePerDeviceSyncResult.ConflictExhausted -> {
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
                is DrivePerDeviceSyncResult.Failed -> {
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
        reviveRestoredEntries: Boolean = false,
    ): CollectedLocalState {
        val existingTombstones = metaDatabase.getSyncTombstones()
        val existingSnapshots = metaDatabase.getSyncSnapshots()
        val snapshotByType = existingSnapshots.groupBy { it.entityType }
            .mapValues { (_, list) -> list.associate { it.entityKey to it.updatedAt } }

        val newlyDetectedTombstones = mutableListOf<SyncTombstoneRecord>()

        val mangaMetaHashes = preferences.getMangaMetaHashes()
        val categoryMetaHashes = preferences.getCategoryMetaHashes()
        val extensionRepoMetaHashes = preferences.getExtensionRepoMetaHashes()
        val extensionMetaHashes = preferences.getExtensionMetaHashes()
        val chapterFingerprints = preferences.getChapterFingerprints()
        val trackFingerprints = preferences.getTrackFingerprints()

        // 0. Extension Repos, Store Priority & Installed Extensions
        val syncExtensionRepos = mutableListOf<SyncExtensionRepoV1>()
        val localStores = extensionStoreRepository.getAll()
        val prevRepoSnapshots = snapshotByType[SyncEntityType.EXTENSION_REPO].orEmpty()
        val currentRepoUrls = HashSet<String>(localStores.size)

        for (store in localStores) {
            val normalizedUrl = MeowmiSyncCodec.normalizeRepoUrl(store.indexUrl)
            if (normalizedUrl.isEmpty()) continue
            if (!currentRepoUrls.add(normalizedUrl)) continue
            val signingKey = store.signingKey.takeIf { it.isNotBlank() }
            val currentHash = computeExtensionRepoHash(
                name = store.name,
                signingKey = signingKey,
                isLegacy = store.isLegacy,
                extensionListUrl = store.extensionListUrl,
            )
            val updatedAt = resolveEntityUpdatedAt(
                prevUpdatedAt = prevRepoSnapshots[normalizedUrl],
                prevHash = extensionRepoMetaHashes[normalizedUrl],
                currentHash = currentHash,
                now = now,
            )
            syncExtensionRepos.add(
                SyncExtensionRepoV1(
                    indexUrl = normalizedUrl,
                    name = store.name,
                    signingKey = signingKey,
                    isLegacy = store.isLegacy,
                    extensionListUrl = store.extensionListUrl,
                    updatedAt = updatedAt,
                ),
            )
        }

        if (!isApplyingSync) {
            for (prevKey in prevRepoSnapshots.keys) {
                if (prevKey !in currentRepoUrls) {
                    newlyDetectedTombstones.add(
                        SyncTombstoneRecord(
                            entityType = SyncEntityType.EXTENSION_REPO,
                            entityKey = prevKey,
                            deletedAt = now,
                        ),
                    )
                }
            }
        }

        val localStorePriority = sourcePreferences.extensionStorePriority.get()
        val localStorePriorityHash = MeowmiSyncCodec.sha256Hex(localStorePriority.joinToString(","))
        val prevPriorityHash = preferences.extensionStorePriorityHash
        val prevPriorityUpdatedAt = preferences.extensionStorePriorityUpdatedAt
        val storePriorityUpdatedAt = when {
            prevPriorityHash != null && prevPriorityHash == localStorePriorityHash -> prevPriorityUpdatedAt
            localStorePriority.isNotEmpty() || prevPriorityHash != null -> now
            else -> 0L
        }

        val syncExtensions = mutableListOf<SyncExtensionV1>()
        val installedExtensions = LinkedHashMap<String, Extension.Installed>()
        for (ext in extensionManager.getLoadedExtensions()) {
            val key = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            if (key.isNotEmpty()) installedExtensions[key] = ext
        }
        for (ext in extensionManager.getNotLoadedExtensions()) {
            val key = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            if (key.isNotEmpty()) installedExtensions.putIfAbsent(key, ext)
        }

        val prevExtSnapshots = snapshotByType[SyncEntityType.EXTENSION].orEmpty()
        for ((pkgName, ext) in installedExtensions) {
            val repoUrl = ext.store?.indexUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() }
            val lang = ext.lang.orEmpty()
            val currentHash = computeExtensionHash(
                name = ext.name,
                lang = lang,
                repoUrl = repoUrl,
                versionCode = ext.versionCode,
            )
            val updatedAt = resolveEntityUpdatedAt(
                prevUpdatedAt = prevExtSnapshots[pkgName],
                prevHash = extensionMetaHashes[pkgName],
                currentHash = currentHash,
                now = now,
            )
            syncExtensions.add(
                SyncExtensionV1(
                    pkgName = pkgName,
                    name = ext.name,
                    lang = lang,
                    repoUrl = repoUrl,
                    versionCode = ext.versionCode,
                    updatedAt = updatedAt,
                ),
            )
        }

        if (!isApplyingSync) {
            for (prevKey in prevExtSnapshots.keys) {
                if (prevKey !in installedExtensions.keys) {
                    newlyDetectedTombstones.add(
                        SyncTombstoneRecord(
                            entityType = SyncEntityType.EXTENSION,
                            entityKey = prevKey,
                            deletedAt = now,
                        ),
                    )
                }
            }
        }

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
                val updatedAt = resolveEntityUpdatedAt(
                    prevUpdatedAt = prevCatSnapshots[category.name],
                    prevHash = categoryMetaHashes[category.name],
                    currentHash = currentHash,
                    now = now,
                )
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
        } else if (syncLibrary) {
            // Option B Vault boundary: even when syncShelves is false, preserve hidden Vault category
            // metadata so Vault favorites are never exported without their Vault protection.
            val localCategories = getCategories.await().filterNot { it.isSystemCategory }
            val shelfMetaById = metaDatabase.getAllShelfCategoryMeta()
            val prevCatSnapshots = snapshotByType[SyncEntityType.CATEGORY].orEmpty()
            syncCategories.addAll(
                collectVaultProtectedCategories(
                    localCategories = localCategories,
                    shelfMetaById = shelfMetaById,
                    prevCatSnapshots = prevCatSnapshots,
                    categoryMetaHashes = categoryMetaHashes,
                    now = now,
                ),
            )
        }

        // 2. Favorite Manga, Chapters, History, Tracks, Sources
        val syncMangaList = mutableListOf<SyncMangaV1>()
        val syncSources = mutableListOf<SyncSourceV1>()
        if (syncLibrary) {
            val favoriteMangas = getFavorites.await()
                .filterNot { MeowmiSampleDataManager.isSampleManga(it) }
            val mangaIds = favoriteMangas.map { it.id }
            val excludedScanlatorsByManga = if (mangaIds.isNotEmpty()) {
                mangaRepository.getExcludedScanlatorsByMangaIds(mangaIds)
            } else {
                emptyMap()
            }
            val chaptersByManga = if (mangaIds.isNotEmpty()) {
                chapterRepository.getChaptersByMangaIds(mangaIds)
            } else {
                emptyMap()
            }
            val chapterGroupChoicesByManga = if (mangaIds.isNotEmpty()) {
                mangaRepository.getChapterGroupChoicesByMangaIds(mangaIds)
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
                val excludedScanlators = excludedScanlatorsByManga[manga.id]
                    .orEmpty()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .sorted()
                val notes = manga.notes.takeIf { it.isNotEmpty() }
                val updateStrategyOrdinal = manga.updateStrategy.ordinal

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
                    notes = notes,
                    excludedScanlators = excludedScanlators,
                    updateStrategy = updateStrategyOrdinal,
                    initialized = manga.initialized,
                )

                val mangaUpdatedAt = resolveMangaUpdatedAt(
                    prevUpdatedAt = prevMangaSnapshots[mangaKey],
                    prevMetaHash = mangaMetaHashes[mangaKey],
                    currentMetaHash = currentMetaHash,
                    dateAddedMs = dateAddedMs,
                    now = now,
                    reviveRestoredEntries = reviveRestoredEntries,
                )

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
                    val lastModifiedAt = resolveChapterLastModifiedAt(
                        prevFp = prevFp,
                        currentHash = chHash,
                        hasProgress = ch.read || ch.bookmark || ch.lastPageRead > 0,
                        now = now,
                    )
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
                        val trackUpdatedAt = resolveTrackUpdatedAt(
                            prevFp = prevFp,
                            currentHash = trackHash,
                            now = now,
                        )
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

                val hiddenIds = meowmiShelfRepository.hiddenCategoryIds()
                val inVault = categoriesByManga[manga.id].orEmpty().any { it.id in hiddenIds }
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
                        // A cover address only another device understands is never uploaded.
                        thumbnailUrl = MeowmiCoverSync.portableCoverUrl(manga.thumbnailUrl),
                        favorite = manga.favorite,
                        dateAdded = dateAddedMs,
                        viewerFlags = manga.viewerFlags,
                        chapterFlags = manga.chapterFlags,
                        categories = categoryNames,
                        updatedAt = mangaUpdatedAt,
                        chapters = syncChapters,
                        history = syncHistory,
                        tracks = syncTracks,
                        notes = notes,
                        excludedScanlators = excludedScanlators,
                        updateStrategy = updateStrategyOrdinal,
                        initialized = manga.initialized,
                        chapterGroupChoice = chapterGroupChoicesByManga[manga.id]?.choice,
                        chapterGroupChoiceUpdatedAt = chapterGroupChoicesByManga[manga.id]?.updatedAt ?: 0L,
                        readingAnchor = MeowmiReadingAnchor.exportRaw(appContext, manga.id),
                        activityV1 = if (!inVault && canSyncActivity(manga.source)) {
                            MeowmiReadingActivity.exportRaw(appContext, manga.id)
                        } else {
                            null
                        },
                    ),
                )
            }

            val sourceIds = favoriteMangas.mapTo(LinkedHashSet()) { it.source }
            for (sourceId in sourceIds) {
                val resolvedName = runCatching {
                    val live = sourceManager.get(sourceId)
                    when {
                        live != null && live.name.isNotBlank() -> live.name
                        else -> stubSourceRepository.getStubSource(sourceId)?.name
                            ?.takeIf { it.isNotBlank() }
                            ?: sourceManager.getOrStub(sourceId).name
                    }
                }.getOrNull().orEmpty()
                val cleanName = if (resolvedName == sourceId.toString()) "" else resolvedName
                syncSources.add(
                    SyncSourceV1(
                        sourceId = sourceId,
                        name = cleanName,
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
                        title = linkedManga.title.takeIf { it.isNotBlank() },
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
        val deletedExtensionRepos = mutableListOf<SyncExtensionRepoTombstoneV1>()
        val deletedExtensions = mutableListOf<SyncExtensionTombstoneV1>()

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
                SyncEntityType.EXTENSION_REPO -> {
                    deletedExtensionRepos.add(
                        SyncExtensionRepoTombstoneV1(indexUrl = rawKey, deletedAt = deletedAt),
                    )
                }
                SyncEntityType.EXTENSION -> {
                    deletedExtensions.add(
                        SyncExtensionTombstoneV1(pkgName = rawKey, deletedAt = deletedAt),
                    )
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
            extensionRepos = syncExtensionRepos,
            deletedExtensionRepos = deletedExtensionRepos,
            extensions = syncExtensions,
            deletedExtensions = deletedExtensions,
            extensionStorePriority = localStorePriority,
            extensionStorePriorityUpdatedAt = storePriorityUpdatedAt,
            sources = syncSources.sortedBy { it.sourceId },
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
    ): SyncEnvelopeV1 = Companion.applyScopePreservation(
        merged = merged,
        remote = remote,
        syncLibrary = syncLibrary,
        syncShelves = syncShelves,
        syncWorks = syncWorks,
        syncBookmarks = syncBookmarks,
    )

    private suspend fun applyMergedToLocal(
        merged: SyncEnvelopeV1,
        accessToken: String,
        now: Long,
        syncLibrary: Boolean,
        syncShelves: Boolean,
        syncWorks: Boolean,
        syncBookmarks: Boolean,
    ): List<PendingMissingExtension> {
        isApplyingSync = true
        try {
            // 0. Apply Extension Repos, Store Priority, and Installed Extensions
            applyExtensionReposAndPriority(merged)
            val extensionApplyResult = applyExtensions(merged)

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

            // 5. Persist snapshots ONLY for entities actually present locally after apply
            persistPostSyncMetadata(
                merged = merged,
                newlyInstalledPkgNames = extensionApplyResult.newlyInstalledPkgNames,
                syncLibrary = syncLibrary,
                syncShelves = syncShelves,
                syncWorks = syncWorks,
                syncBookmarks = syncBookmarks,
            )

            return extensionApplyResult.pendingMissing
        } finally {
            isApplyingSync = false
        }
    }

    private suspend fun applyExtensionReposAndPriority(merged: SyncEnvelopeV1) {
        val deletedNormalized = merged.deletedExtensionRepos
            .map { MeowmiSyncCodec.normalizeRepoUrl(it.indexUrl) }
            .filter { it.isNotEmpty() }
            .toSet()

        if (deletedNormalized.isNotEmpty()) {
            val currentStores = extensionStoreRepository.getAll()
            for (store in currentStores) {
                if (MeowmiSyncCodec.normalizeRepoUrl(store.indexUrl) in deletedNormalized) {
                    runCatching { extensionStoreRepository.remove(store.indexUrl) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            logcat(LogPriority.WARN, e) {
                                "Failed to remove tombstoned extension repo: ${store.indexUrl}"
                            }
                        }
                }
            }
        }

        val existingNormalized = extensionStoreRepository.getAll()
            .mapTo(HashSet()) { MeowmiSyncCodec.normalizeRepoUrl(it.indexUrl) }

        for (repo in merged.extensionRepos) {
            val normalizedUrl = MeowmiSyncCodec.normalizeRepoUrl(repo.indexUrl)
            if (normalizedUrl.isEmpty() || normalizedUrl in existingNormalized) continue
            runCatching {
                extensionStoreRepository.insert(repo.indexUrl).getOrThrow()
                existingNormalized.add(normalizedUrl)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "Failed to add synced extension repo: ${repo.indexUrl}" }
            }
        }

        if (merged.extensionStorePriority.isNotEmpty()) {
            val currentPriority = sourcePreferences.extensionStorePriority.get()
            val shouldApplyPriority = merged.extensionStorePriorityUpdatedAt >
                preferences.extensionStorePriorityUpdatedAt ||
                (currentPriority.isEmpty() && merged.extensionStorePriority.isNotEmpty())
            if (shouldApplyPriority) {
                val normalizedPriority = merged.extensionStorePriority
                    .map { it.trim().lowercase(Locale.ROOT) }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (normalizedPriority.isNotEmpty() && normalizedPriority != currentPriority) {
                    sourcePreferences.extensionStorePriority.set(normalizedPriority)
                    sourcePreferences.extensionStorePriorityCustomized.set(true)
                }
            }
        }
    }

    private suspend fun applyExtensions(merged: SyncEnvelopeV1): ExtensionApplyResult {
        val deletedPkgNames = merged.deletedExtensions
            .map { MeowmiSyncCodec.normalizePkgName(it.pkgName) }
            .filter { it.isNotEmpty() }
            .toSet()

        if (deletedPkgNames.isNotEmpty()) {
            val installed = extensionManager.getLoadedExtensions() + extensionManager.getNotLoadedExtensions()
            for (ext in installed) {
                val pkg = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
                if (pkg in deletedPkgNames && !ext.isShared) {
                    runCatching { extensionManager.uninstallExtension(ext) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            logcat(LogPriority.WARN, e) {
                                "Failed to uninstall tombstoned private extension: $pkg"
                            }
                        }
                }
            }
        }

        val installedPkgNames = (extensionManager.getLoadedExtensions() + extensionManager.getNotLoadedExtensions())
            .mapTo(HashSet()) { MeowmiSyncCodec.normalizePkgName(it.pkgName) }

        val missing = merged.extensions.filter { ext ->
            val pkg = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            pkg.isNotEmpty() && pkg !in installedPkgNames
        }

        if (missing.isEmpty()) {
            return ExtensionApplyResult(
                newlyInstalledPkgNames = emptySet(),
                pendingMissing = emptyList(),
            )
        }

        _state.update { it.copy(statusDetail = "Refreshing extension listings") }
        runCatching { extensionManager.findAvailableExtensions() }
            .onFailure { e ->
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "Failed to refresh available extensions during cloud sync" }
            }
        val available = runCatching { extensionStoreRepository.fetchExtensions() }
            .onFailure { e -> if (e is CancellationException) throw e }
            .getOrDefault(emptyList())

        val isPrivateInstaller = basePreferences.extensionInstaller.get() == BasePreferences.ExtensionInstaller.PRIVATE
        val priorityOrder = sourcePreferences.extensionStorePriority.get()
        val newlyInstalled = HashSet<String>()
        val pendingMissing = mutableListOf<PendingMissingExtension>()

        for (syncExt in missing) {
            val normalizedPkg = MeowmiSyncCodec.normalizePkgName(syncExt.pkgName)
            val offer = selectAvailableExtensionOffer(syncExt, available, priorityOrder)
            if (offer == null) {
                pendingMissing.add(
                    PendingMissingExtension(
                        pkgName = normalizedPkg,
                        name = syncExt.name.ifBlank { normalizedPkg },
                        lang = syncExt.lang,
                        repoUrl = syncExt.repoUrl,
                        versionCode = syncExt.versionCode,
                        reason = "Not found in configured extension stores",
                    ),
                )
                continue
            }

            if (!isPrivateInstaller) {
                pendingMissing.add(
                    PendingMissingExtension(
                        pkgName = normalizedPkg,
                        name = syncExt.name.ifBlank { offer.name },
                        lang = syncExt.lang.ifBlank { offer.lang },
                        repoUrl = syncExt.repoUrl ?: MeowmiSyncCodec.normalizeRepoUrl(offer.store.indexUrl),
                        versionCode = maxOf(syncExt.versionCode, offer.versionCode),
                        reason = "Requires confirmation with current installer",
                    ),
                )
                continue
            }

            _state.update {
                it.copy(statusDetail = "Installing ${syncExt.name.ifBlank { offer.name }}")
            }
            val installedOk = installExtensionWithTimeout(offer)
            if (installedOk) {
                newlyInstalled.add(normalizedPkg)
            } else {
                pendingMissing.add(
                    PendingMissingExtension(
                        pkgName = normalizedPkg,
                        name = syncExt.name.ifBlank { offer.name },
                        lang = syncExt.lang.ifBlank { offer.lang },
                        repoUrl = syncExt.repoUrl ?: MeowmiSyncCodec.normalizeRepoUrl(offer.store.indexUrl),
                        versionCode = maxOf(syncExt.versionCode, offer.versionCode),
                        reason = "Automatic install failed",
                    ),
                )
            }
        }

        return ExtensionApplyResult(
            newlyInstalledPkgNames = newlyInstalled,
            pendingMissing = pendingMissing,
        )
    }

    private suspend fun installExtensionWithTimeout(
        offer: Extension.Available,
        timeoutMs: Long = EXTENSION_INSTALL_TIMEOUT_MS,
    ): Boolean {
        return try {
            val terminalStep = withTimeoutOrNull(timeoutMs) {
                extensionManager.installExtension(offer)
                    .firstOrNull { step ->
                        step == InstallStep.Installed || step == InstallStep.Error
                    }
            }
            if (terminalStep == null) {
                logcat(LogPriority.WARN) { "Timed out installing synced extension ${offer.pkgName}" }
            }
            terminalStep == InstallStep.Installed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed installing synced extension ${offer.pkgName}" }
            false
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

    private suspend fun canSyncActivity(sourceId: Long): Boolean {
        if (basePreferences.incognitoMode.get()) return false
        val privateExtensions = sourcePreferences.incognitoExtensions.get()
        return privateExtensions.isEmpty() || extensionManager.getExtensionPackage(sourceId) !in privateExtensions
    }

    private suspend fun applyMangaLibrary(merged: SyncEnvelopeV1, now: Long) {
        for (syncSource in merged.sources) {
            if (syncSource.name.isBlank()) continue
            runCatching {
                val installed = sourceManager.get(syncSource.sourceId)
                val existingStub = if (installed == null) {
                    stubSourceRepository.getStubSource(syncSource.sourceId)
                } else {
                    null
                }
                if (installed == null && (existingStub == null || existingStub.name.isBlank())) {
                    stubSourceRepository.upsertStubSource(
                        id = syncSource.sourceId,
                        lang = existingStub?.lang.orEmpty(),
                        name = syncSource.name,
                    )
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "Failed to upsert synced stub source ${syncSource.sourceId}" }
            }
        }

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
            val targetUpdateStrategy = UpdateStrategy.entries
                .getOrElse(syncManga.updateStrategy) { UpdateStrategy.ALWAYS_UPDATE }
            val targetInitialized = syncManga.initialized ||
                syncManga.description != null ||
                syncManga.author != null ||
                syncManga.genre.isNotEmpty()
            val targetNotes = syncManga.notes.orEmpty()

            val existing = mangaRepository.getMangaByUrlAndSourceId(syncManga.url, syncManga.source)
            if (existing == null && !syncManga.favorite) {
                continue
            }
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
                        thumbnailUrl = MeowmiCoverSync.portableCoverUrl(syncManga.thumbnailUrl),
                        updateStrategy = targetUpdateStrategy,
                        initialized = targetInitialized,
                        notes = targetNotes,
                        memo = JsonObject.EMPTY,
                    ),
                )
                if (inserted.favorite != syncManga.favorite ||
                    inserted.viewerFlags != syncManga.viewerFlags ||
                    inserted.chapterFlags != syncManga.chapterFlags ||
                    inserted.notes != targetNotes
                ) {
                    updateManga.await(
                        MangaUpdate(inserted.id) {
                            favoriteAt = targetFavoriteAt
                            viewerFlags = syncManga.viewerFlags
                            chapterFlags = syncManga.chapterFlags
                            if (inserted.notes != targetNotes) {
                                notes = targetNotes
                            }
                        },
                    )
                }
                inserted
            } else {
                val favoriteChanged = existing.favorite != syncManga.favorite ||
                    (syncManga.favorite && existing.favoriteAt != targetFavoriteAt && syncManga.dateAdded > 0L)
                val notesChanged = existing.notes != targetNotes
                if (favoriteChanged ||
                    existing.viewerFlags != syncManga.viewerFlags ||
                    existing.chapterFlags != syncManga.chapterFlags ||
                    notesChanged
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
                            if (notesChanged) {
                                notes = targetNotes
                            }
                        },
                    )
                }

                // The desktop engine reports covers as a path on its own local server. Saving that here
                // blanked the cover until the title was refreshed by hand, so only web addresses are kept.
                val incomingCoverUrl = MeowmiCoverSync.portableCoverUrl(syncManga.thumbnailUrl)
                val desiredGenres = syncManga.genre.takeIf { it.isNotEmpty() } ?: existing.genre
                val desiredTitle = syncManga.title.ifBlank { existing.title }
                val desiredInitialized = existing.initialized || targetInitialized
                val remoteChanged = desiredTitle != existing.title ||
                    syncManga.author != existing.author ||
                    syncManga.artist != existing.artist ||
                    syncManga.description != existing.description ||
                    desiredGenres != existing.genre ||
                    syncManga.status != existing.status ||
                    (incomingCoverUrl != null && incomingCoverUrl != existing.thumbnailUrl) ||
                    targetUpdateStrategy != existing.updateStrategy ||
                    desiredInitialized != existing.initialized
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
                            thumbnailUrl = incomingCoverUrl ?: existing.thumbnailUrl,
                            updateStrategy = targetUpdateStrategy,
                            memo = existing.memo,
                            initialized = desiredInitialized,
                            coverLastModified = existing.coverLastModified,
                        ),
                    )
                }
                existing
            }

            // Excluded scanlators
            val targetExcludedScanlators = syncManga.excludedScanlators
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            val currentExcludedScanlators = mangaRepository.getExcludedScanlators(localManga.id)
            if (targetExcludedScanlators != currentExcludedScanlators) {
                mangaRepository.setExcludedScanlators(localManga.id, targetExcludedScanlators)
            }

            // Translation group shown where several groups upload the same chapter. A choice made on this
            // device while the sync was running is newer than the merged one and is left alone.
            val targetGroupChoice = syncManga.chapterGroupChoice
            if (targetGroupChoice != null) {
                val targetChosenAt = syncManga.chapterGroupChoiceUpdatedAt
                val currentGroupChoice = mangaRepository
                    .getChapterGroupChoicesByMangaIds(listOf(localManga.id))[localManga.id]
                val mergedIsNewer = currentGroupChoice == null || targetChosenAt > currentGroupChoice.updatedAt
                val mergedSettledTie = currentGroupChoice != null &&
                    targetChosenAt == currentGroupChoice.updatedAt &&
                    targetGroupChoice != currentGroupChoice.choice
                if (mergedIsNewer || mergedSettledTie) {
                    mangaRepository.setChapterGroupChoice(
                        mangaId = localManga.id,
                        choice = targetGroupChoice,
                        updatedAt = targetChosenAt,
                    )
                }
            }

            // Precise scroll/page resume position. An anchor saved locally while sync was running
            // carries a newer timestamp and is left untouched.
            syncManga.readingAnchor?.let { rawAnchor ->
                MeowmiReadingAnchor.importRaw(appContext, localManga.id, rawAnchor)
            }

            // Categories assignment
            val targetCategoryIds = syncManga.categories
                .mapNotNull { categoriesByName[it]?.id }
                .distinct()
            val currentCategoryIds = categoryRepository.getCategoriesByMangaId(localManga.id)
                .filterNot { it.isSystemCategory }
                .map { it.id }
                .distinct()
            val hiddenIds = meowmiShelfRepository.hiddenCategoryIds()
            if (syncManga.favorite &&
                syncManga.activityV1 != null &&
                currentCategoryIds.none { it in hiddenIds } &&
                targetCategoryIds.none { it in hiddenIds } &&
                canSyncActivity(syncManga.source)
            ) {
                MeowmiReadingActivity.importRaw(appContext, localManga.id, syncManga.activityV1)
            }
            if (targetCategoryIds.toSet() != currentCategoryIds.toSet()) {
                setMangaCategories.await(localManga.id, targetCategoryIds)
            }

            // Chapters
            val existingChapters = chapterRepository.getChapterByMangaId(localManga.id)
            val existingChaptersByUrl = existingChapters.associateBy { it.url }
            val chapterUpdates = mutableListOf<ChapterUpdate>()
            val chapterRemoteUpdates = mutableListOf<ChapterRemoteUpdate>()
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
                    val desiredName = syncCh.name.ifBlank { existingCh.name }
                    val desiredScanlator = syncCh.scanlator?.takeIf { it.isNotBlank() } ?: existingCh.scanlator
                    val desiredChapterNumber = if (syncCh.chapterNumber >= 0.0) {
                        syncCh.chapterNumber
                    } else {
                        existingCh.chapterNumber
                    }
                    // The synced position may be in the desktop's numbering; overwriting with it scrambled
                    // the chapter list and produced false "Missing chapters" gaps.
                    val desiredSourceOrder = MeowmiChapterOrder.orderForExistingChapter(
                        ownOrder = existingCh.sourceOrder,
                        syncedOrder = syncCh.sourceOrder,
                    )
                    val desiredDateUpload = syncCh.dateUpload.takeIf { it > 0L }
                        ?.let { Instant.fromEpochMilliseconds(it) }
                        ?: existingCh.dateUpload
                    if (desiredName != existingCh.name ||
                        desiredScanlator != existingCh.scanlator ||
                        desiredChapterNumber != existingCh.chapterNumber ||
                        desiredSourceOrder != existingCh.sourceOrder ||
                        desiredDateUpload != existingCh.dateUpload
                    ) {
                        chapterRemoteUpdates.add(
                            ChapterRemoteUpdate(
                                id = existingCh.id,
                                name = desiredName,
                                scanlator = desiredScanlator,
                                chapterNumber = desiredChapterNumber,
                                dateUpload = desiredDateUpload,
                                sourceOrder = desiredSourceOrder,
                                memo = existingCh.memo,
                            ),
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
            val insertedChapters = if (chaptersToInsert.isNotEmpty() || chapterRemoteUpdates.isNotEmpty()) {
                chapterRepository.updateFromRemote(
                    removedIds = emptyList(),
                    added = chaptersToInsert,
                    updated = chapterRemoteUpdates,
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
        val plan = MeowmiSyncedWorks.plan(merged.unifiedWorks)

        // Links that ended on another device. A title promoted or migrated elsewhere leaves the same
        // marker for the source that used to lead it, while that source lives on inside the new work;
        // such a work is rearranged below, not taken apart here.
        for (tomb in merged.deletedUnifiedWorks) {
            if ((tomb.primarySource to tomb.primaryUrl) in plan.linkedKeys) continue
            val primaryManga = mangaRepository.getMangaByUrlAndSourceId(tomb.primaryUrl, tomb.primarySource)
                ?: continue
            meowmiMultiSourceRepository.dissolveWork(primaryManga.id, tomb.deletedAt)
        }

        for (planned in plan.works) {
            val syncWork = planned.work
            val primaryManga = mangaRepository.getMangaByUrlAndSourceId(
                syncWork.primaryUrl,
                syncWork.primarySource,
            ) ?: continue
            if (MeowmiSampleDataManager.isSampleManga(primaryManga)) continue

            val backups = ArrayList<SyncedWorkSource>(planned.backups.size)
            for (src in planned.backups) {
                val linkedManga = mangaRepository.getMangaByUrlAndSourceId(src.url, src.source)
                    ?: insertLinkedSourceManga(src, primaryManga)
                    ?: continue
                if (linkedManga.id == primaryManga.id || MeowmiSampleDataManager.isSampleManga(linkedManga)) continue
                backups.add(SyncedWorkSource(mangaId = linkedManga.id, sourceId = linkedManga.source))
            }

            val parsedMode = DownloadMode.entries.firstOrNull { it.name == syncWork.downloadMode }
                ?: DownloadMode.WATERFALL_FAILOVER
            meowmiMultiSourceRepository.applySyncedWork(
                primary = SyncedWorkSource(mangaId = primaryManga.id, sourceId = primaryManga.source),
                backups = backups,
                downloadMode = parsedMode,
                checkAllSources = syncWork.checkAllSources,
                updatedAt = syncWork.updatedAt,
                // Sample titles are never part of a sync file, so their absence from it says nothing.
                keepLinked = { link ->
                    getMangaOrNull(link.mangaId)?.let { MeowmiSampleDataManager.isSampleManga(it) } == true
                },
            )
        }
    }

    /**
     * A source linked on another device can be a title this device has never opened. It is added as a
     * bare entry outside the library so the link can exist here too; its details and chapters are read
     * from the source the first time the linked title is opened. A title of the local source is a folder
     * on one device and cannot be added from another.
     */
    private suspend fun insertLinkedSourceManga(src: SyncWorkSourceV1, primaryManga: Manga): Manga? {
        if (src.source == LocalSource.ID || src.url.isBlank()) return null
        return networkToLocalManga(
            Manga.create().copy(
                source = src.source,
                url = src.url,
                title = src.title?.takeIf { it.isNotBlank() } ?: primaryManga.title,
            ),
        )
    }

    private suspend fun applyPanelBookmarks(
        merged: SyncEnvelopeV1,
        accessToken: String,
    ) {
        val localBookmarks = metaDatabase.getAllPanelBookmarks()
        val localByKey = HashMap<String, PanelBookmarkRecord>(localBookmarks.size)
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
            localByKey[key] = record
        }

        // Delete tombstoned bookmarks
        for (tomb in merged.deletedPanelBookmarks) {
            val existingRecord = localByKey[tomb.bookmarkKey] ?: continue
            meowmiPanelBookmarkRepository.deleteBookmark(existingRecord.bookmarkId)
            localByKey.remove(tomb.bookmarkKey)
        }

        // Insert missing remote bookmarks or retry downloading missing snapshot blobs
        var mutatedAny = false
        for (syncBookmark in merged.panelBookmarks) {
            if (isSampleKey(syncBookmark.source, syncBookmark.mangaUrl)) continue

            val existingRecord = localByKey[syncBookmark.bookmarkKey]
            if (existingRecord != null) {
                val localPath = existingRecord.snapshotPath
                val missingLocalBlob = localPath.isNullOrBlank() || !File(localPath).exists()
                val remoteFileName = syncBookmark.snapshotFileName
                if (missingLocalBlob && !remoteFileName.isNullOrBlank()) {
                    val savedPath = downloadAndSavePanelSnapshot(
                        accessToken = accessToken,
                        remoteFileName = remoteFileName,
                        expectedSha256 = syncBookmark.snapshotSha256,
                        mangaId = existingRecord.mangaId,
                        chapterId = existingRecord.chapterId,
                        pageIndex = existingRecord.pageIndex,
                        createdAt = existingRecord.createdAt,
                    )
                    if (savedPath != null) {
                        metaDatabase.updatePanelBookmarkSnapshotPath(existingRecord.bookmarkId, savedPath)
                        mutatedAny = true
                    }
                }
                continue
            }

            val manga = mangaRepository.getMangaByUrlAndSourceId(syncBookmark.mangaUrl, syncBookmark.source)
                ?: continue
            val chapter = chapterRepository.getChapterByUrlAndMangaId(syncBookmark.chapterUrl, manga.id)
                ?: continue

            val savedSnapshotPath = syncBookmark.snapshotFileName?.takeIf { it.isNotBlank() }?.let { remoteFileName ->
                downloadAndSavePanelSnapshot(
                    accessToken = accessToken,
                    remoteFileName = remoteFileName,
                    expectedSha256 = syncBookmark.snapshotSha256,
                    mangaId = manga.id,
                    chapterId = chapter.id,
                    pageIndex = syncBookmark.pageIndex,
                    createdAt = syncBookmark.createdAt,
                )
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
            mutatedAny = true
        }

        if (mutatedAny) {
            // Reloads MeowmiPanelBookmarkRepository StateFlow after direct DB mutations.
            meowmiPanelBookmarkRepository.deleteBookmark(-1L)
        }
    }

    private suspend fun downloadAndSavePanelSnapshot(
        accessToken: String,
        remoteFileName: String,
        expectedSha256: String?,
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        createdAt: Long,
    ): String? {
        val blobResult = runCatching {
            driveClient.downloadPanelBlob(accessToken, remoteFileName).getOrNull()
        }.getOrNull()
        if (blobResult == null || blobResult.isEmpty()) return null
        val normalizedExpected = expectedSha256?.lowercase()
        val actualSha = MeowmiSyncCodec.sha256Hex(blobResult)
        if (!normalizedExpected.isNullOrBlank() && actualSha != normalizedExpected) {
            return null
        }
        return writeSyncedPanelSnapshot(
            mangaId = mangaId,
            chapterId = chapterId,
            pageIndex = pageIndex,
            createdAt = createdAt,
            bytes = blobResult,
        )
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
            val file = File(dir, "panel_${mangaId}_${chapterId}_${pageIndex}_$createdAt.jpg")
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.flush()
            }
            file.absolutePath
        }.getOrNull()
    }

    private suspend fun persistPostSyncMetadata(
        merged: SyncEnvelopeV1,
        newlyInstalledPkgNames: Set<String>,
        syncLibrary: Boolean,
        syncShelves: Boolean,
        syncWorks: Boolean,
        syncBookmarks: Boolean,
    ) {
        val existingTombstones = metaDatabase.getSyncTombstones()
        val finalTombstones = mutableListOf<SyncTombstoneRecord>()

        // Extension Repos — snapshot ONLY repos actually stored locally
        merged.deletedExtensionRepos.forEach {
            val key = MeowmiSyncCodec.normalizeRepoUrl(it.indexUrl)
            if (key.isNotEmpty()) {
                finalTombstones.add(SyncTombstoneRecord(SyncEntityType.EXTENSION_REPO, key, it.deletedAt))
            }
        }
        val mergedRepoUpdatedAt = merged.extensionRepos.associate {
            MeowmiSyncCodec.normalizeRepoUrl(it.indexUrl) to it.updatedAt
        }
        val actualLocalStores = extensionStoreRepository.getAll()
        val repoSnapshots = mutableListOf<SyncSnapshotRecord>()
        val repoHashes = HashMap<String, String>(actualLocalStores.size)
        val seenRepos = HashSet<String>(actualLocalStores.size)
        for (store in actualLocalStores) {
            val key = MeowmiSyncCodec.normalizeRepoUrl(store.indexUrl)
            if (key.isEmpty() || !seenRepos.add(key)) continue
            val updatedAt = mergedRepoUpdatedAt[key] ?: merged.updatedAt
            repoSnapshots.add(SyncSnapshotRecord(SyncEntityType.EXTENSION_REPO, key, updatedAt))
            repoHashes[key] = computeExtensionRepoHash(
                name = store.name,
                signingKey = store.signingKey.takeIf { it.isNotBlank() },
                isLegacy = store.isLegacy,
                extensionListUrl = store.extensionListUrl,
            )
        }
        metaDatabase.replaceSyncSnapshots(SyncEntityType.EXTENSION_REPO, repoSnapshots)
        preferences.setExtensionRepoMetaHashes(repoHashes)

        val actualPriority = sourcePreferences.extensionStorePriority.get()
        preferences.extensionStorePriorityHash = MeowmiSyncCodec.sha256Hex(actualPriority.joinToString(","))
        if (actualPriority == merged.extensionStorePriority) {
            preferences.extensionStorePriorityUpdatedAt = merged.extensionStorePriorityUpdatedAt
        }

        // Installed Extensions — snapshot ONLY extensions actually installed locally
        merged.deletedExtensions.forEach {
            val key = MeowmiSyncCodec.normalizePkgName(it.pkgName)
            if (key.isNotEmpty()) {
                finalTombstones.add(SyncTombstoneRecord(SyncEntityType.EXTENSION, key, it.deletedAt))
            }
        }
        val mergedExtByPkg = merged.extensions.associateBy { MeowmiSyncCodec.normalizePkgName(it.pkgName) }
        val actualInstalled = LinkedHashMap<String, Extension.Installed>()
        for (ext in extensionManager.getLoadedExtensions()) {
            val key = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            if (key.isNotEmpty()) actualInstalled[key] = ext
        }
        for (ext in extensionManager.getNotLoadedExtensions()) {
            val key = MeowmiSyncCodec.normalizePkgName(ext.pkgName)
            if (key.isNotEmpty()) actualInstalled.putIfAbsent(key, ext)
        }
        val extSnapshots = mutableListOf<SyncSnapshotRecord>()
        val extHashes = HashMap<String, String>(actualInstalled.size + newlyInstalledPkgNames.size)
        for ((pkg, ext) in actualInstalled) {
            val mergedExt = mergedExtByPkg[pkg]
            val updatedAt = mergedExt?.updatedAt ?: merged.updatedAt
            extSnapshots.add(SyncSnapshotRecord(SyncEntityType.EXTENSION, pkg, updatedAt))
            extHashes[pkg] = computeExtensionHash(
                name = ext.name,
                lang = ext.lang.orEmpty(),
                repoUrl = ext.store?.indexUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() },
                versionCode = ext.versionCode,
            )
        }
        for (pkg in newlyInstalledPkgNames) {
            if (pkg in actualInstalled) continue
            val mergedExt = mergedExtByPkg[pkg] ?: continue
            extSnapshots.add(SyncSnapshotRecord(SyncEntityType.EXTENSION, pkg, mergedExt.updatedAt))
            extHashes[pkg] = computeExtensionHash(
                name = mergedExt.name,
                lang = mergedExt.lang,
                repoUrl = mergedExt.repoUrl,
                versionCode = mergedExt.versionCode,
            )
        }
        metaDatabase.replaceSyncSnapshots(SyncEntityType.EXTENSION, extSnapshots)
        preferences.setExtensionMetaHashes(extHashes)

        if (syncShelves) {
            merged.deletedCategories.forEach {
                finalTombstones.add(SyncTombstoneRecord(SyncEntityType.CATEGORY, it.name, it.deletedAt))
            }
            val mergedCatUpdatedAt = merged.categories.associate { it.name to it.updatedAt }
            val actualCategories = getCategories.await().filterNot { it.isSystemCategory }
            val actualShelfMeta = metaDatabase.getAllShelfCategoryMeta()
            val catSnapshots = mutableListOf<SyncSnapshotRecord>()
            val catHashes = HashMap<String, String>(actualCategories.size)
            for (cat in actualCategories) {
                val shelfMeta = actualShelfMeta[cat.id]
                val updatedAt = mergedCatUpdatedAt[cat.name] ?: merged.updatedAt
                catSnapshots.add(SyncSnapshotRecord(SyncEntityType.CATEGORY, cat.name, updatedAt))
                catHashes[cat.name] = computeCategoryHash(
                    order = cat.order,
                    flags = cat.flags,
                    shelfKind = shelfMeta?.shelfKind?.name,
                    isHiddenVault = shelfMeta?.isHiddenVault,
                )
            }
            metaDatabase.replaceSyncSnapshots(SyncEntityType.CATEGORY, catSnapshots)
            preferences.setCategoryMetaHashes(catHashes)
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
            val mergedMangaByKey = merged.manga.associateBy {
                MeowmiSyncCodec.mangaSyncKey(it.source, it.url)
            }
            val actualFavorites = getFavorites.await()
                .filterNot { MeowmiSampleDataManager.isSampleManga(it) }
            val actualMangaIds = actualFavorites.map { it.id }
            val actualExcludedScanlatorsByManga = if (actualMangaIds.isNotEmpty()) {
                mangaRepository.getExcludedScanlatorsByMangaIds(actualMangaIds)
            } else {
                emptyMap()
            }
            val actualCategoriesByManga = if (actualMangaIds.isNotEmpty()) {
                categoryRepository.getCategoriesByMangaIds(actualMangaIds)
            } else {
                emptyMap()
            }
            val actualChaptersByManga = if (actualMangaIds.isNotEmpty()) {
                chapterRepository.getChaptersByMangaIds(actualMangaIds)
            } else {
                emptyMap()
            }
            val actualTracksByManga = if (actualMangaIds.isNotEmpty()) {
                trackRepository.getTracksByMangaIds(actualMangaIds)
            } else {
                emptyMap()
            }

            val mangaSnapshots = mutableListOf<SyncSnapshotRecord>()
            val newMangaHashes = HashMap<String, String>(actualFavorites.size)
            val newChapterFps = HashMap<String, SyncStateFingerprint>()
            val newTrackFps = HashMap<String, SyncStateFingerprint>()
            for (manga in actualFavorites) {
                val mangaKey = MeowmiSyncCodec.mangaSyncKey(manga.source, manga.url)
                val mergedManga = mergedMangaByKey[mangaKey]
                mangaSnapshots.add(
                    SyncSnapshotRecord(
                        SyncEntityType.MANGA,
                        mangaKey,
                        mergedManga?.updatedAt ?: merged.updatedAt,
                    ),
                )
                val categoryNames = actualCategoriesByManga[manga.id]
                    .orEmpty()
                    .filterNot { it.isSystemCategory }
                    .map { it.name }
                    .distinct()
                    .sorted()
                val excludedScanlators = actualExcludedScanlatorsByManga[manga.id]
                    .orEmpty()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .sorted()
                newMangaHashes[mangaKey] = computeMangaMetaHash(
                    title = manga.title,
                    artist = manga.artist,
                    author = manga.author,
                    description = manga.description,
                    genre = manga.genre.orEmpty(),
                    status = manga.status,
                    thumbnailUrl = manga.thumbnailUrl,
                    favorite = manga.favorite,
                    viewerFlags = manga.viewerFlags,
                    chapterFlags = manga.chapterFlags,
                    categories = categoryNames,
                    notes = manga.notes.takeIf { it.isNotEmpty() },
                    excludedScanlators = excludedScanlators,
                    updateStrategy = manga.updateStrategy.ordinal,
                    initialized = manga.initialized,
                )
                val mergedChapterModifiedByUrl = mergedManga?.chapters
                    ?.associate { it.url to it.lastModifiedAt }
                    .orEmpty()
                for (ch in actualChaptersByManga[manga.id].orEmpty()) {
                    newChapterFps["$mangaKey|${ch.url}"] = SyncStateFingerprint(
                        hash = computeChapterStateHash(ch.read, ch.bookmark, ch.lastPageRead.toLong()),
                        modifiedAt = mergedChapterModifiedByUrl[ch.url] ?: 0L,
                    )
                }
                val mergedTrackUpdatedById = mergedManga?.tracks
                    ?.associate { it.trackerId to it.updatedAt }
                    .orEmpty()
                for (tr in actualTracksByManga[manga.id].orEmpty()) {
                    newTrackFps["$mangaKey|${tr.trackerId}"] = SyncStateFingerprint(
                        hash = computeTrackHash(tr),
                        modifiedAt = mergedTrackUpdatedById[tr.trackerId] ?: 0L,
                    )
                }
            }
            metaDatabase.replaceSyncSnapshots(SyncEntityType.MANGA, mangaSnapshots)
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
            val mergedWorkUpdatedAt = merged.unifiedWorks.associate {
                MeowmiSyncCodec.workSyncKey(it.primarySource, it.primaryUrl) to it.updatedAt
            }
            val actualWorkSnapshots = mutableListOf<SyncSnapshotRecord>()
            for (work in metaDatabase.getAllWorks().values) {
                val primaryManga = getMangaOrNull(work.primaryMangaId) ?: continue
                if (MeowmiSampleDataManager.isSampleManga(primaryManga)) continue
                val key = MeowmiSyncCodec.workSyncKey(primaryManga.source, primaryManga.url)
                actualWorkSnapshots.add(
                    SyncSnapshotRecord(
                        SyncEntityType.UNIFIED_WORK,
                        key,
                        mergedWorkUpdatedAt[key] ?: merged.updatedAt,
                    ),
                )
            }
            metaDatabase.replaceSyncSnapshots(SyncEntityType.UNIFIED_WORK, actualWorkSnapshots)
        } else {
            finalTombstones.addAll(existingTombstones.filter { it.entityType == SyncEntityType.UNIFIED_WORK })
        }

        if (syncBookmarks) {
            merged.deletedPanelBookmarks.forEach {
                finalTombstones.add(
                    SyncTombstoneRecord(SyncEntityType.PANEL_BOOKMARK, it.bookmarkKey, it.deletedAt),
                )
            }
            val actualBookmarkSnapshots = mutableListOf<SyncSnapshotRecord>()
            for (record in metaDatabase.getAllPanelBookmarks()) {
                val manga = getMangaOrNull(record.mangaId) ?: continue
                if (MeowmiSampleDataManager.isSampleManga(manga)) continue
                val chapter = chapterRepository.getChapterById(record.chapterId) ?: continue
                val key = MeowmiSyncCodec.bookmarkSyncKey(
                    source = manga.source,
                    mangaUrl = manga.url,
                    chapterUrl = chapter.url,
                    pageIndex = record.pageIndex,
                    createdAt = record.createdAt,
                )
                actualBookmarkSnapshots.add(
                    SyncSnapshotRecord(SyncEntityType.PANEL_BOOKMARK, key, record.createdAt),
                )
            }
            metaDatabase.replaceSyncSnapshots(SyncEntityType.PANEL_BOOKMARK, actualBookmarkSnapshots)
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
            extensionRepoCount = envelope.extensionRepos.size,
            extensionCount = envelope.extensions.size,
        )
    }

    private fun computeExtensionRepoHash(
        name: String,
        signingKey: String?,
        isLegacy: Boolean?,
        extensionListUrl: String?,
    ): String {
        return MeowmiSyncCodec.sha256Hex(
            "$name|${signingKey.orEmpty()}|${isLegacy ?: ""}|${extensionListUrl.orEmpty()}",
        )
    }

    private fun computeExtensionHash(
        name: String,
        lang: String,
        repoUrl: String?,
        versionCode: Long,
    ): String {
        return MeowmiSyncCodec.sha256Hex("$name|$lang|${repoUrl.orEmpty()}|$versionCode")
    }

    private fun computeCategoryHash(
        order: Long,
        flags: Long,
        shelfKind: String?,
        isHiddenVault: Boolean?,
    ): String = Companion.computeCategoryHash(
        order = order,
        flags = flags,
        shelfKind = shelfKind,
        isHiddenVault = isHiddenVault,
    )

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
        notes: String?,
        excludedScanlators: List<String>,
        updateStrategy: Int,
        initialized: Boolean,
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
            append(categories.joinToString(",")).append('\u001F')
            append(notes.orEmpty()).append('\u001F')
            append(excludedScanlators.joinToString(",")).append('\u001F')
            append(updateStrategy).append('\u001F')
            append(initialized)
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
        if (current.isSignedIn && current.autoSyncEnabled && current.autoSyncIntervalMinutes > 0) {
            MeowmiSyncWorker.setupTaskMinutes(
                context = appContext,
                enabled = true,
                intervalMinutes = current.autoSyncIntervalMinutes,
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
            oldWriterWarning = preferences.oldWriterWarning,
            autoSyncEnabled = preferences.autoSyncEnabled,
            autoSyncIntervalHours = preferences.autoSyncIntervalHours,
            autoSyncIntervalMinutes = preferences.autoSyncIntervalMinutes,
            autoSyncOnOpen = preferences.autoSyncOnOpen,
            syncLibraryAndProgress = preferences.syncLibraryAndProgress,
            syncShelvesAndVault = preferences.syncShelvesAndVault,
            syncMultiSourceLinks = preferences.syncMultiSourceLinks,
            syncPanelBookmarks = preferences.syncPanelBookmarks,
            backupDownloadedChapters = preferences.backupDownloadedChapters,
            deleteDriveBackupOnLocalDelete = preferences.deleteDriveBackupOnLocalDelete,
            backupWifiOnly = preferences.backupWifiOnly,
            hasDriveFileAccess = preferences.hasDriveFileAccess,
            lastCounts = preferences.lastCounts,
            liveSyncConnected = realtimeClient.isConnected.value,
            liveSyncConfigured = supabaseClient.isConfigured,
        )
    }

    private data class ExtensionApplyResult(
        val newlyInstalledPkgNames: Set<String>,
        val pendingMissing: List<PendingMissingExtension>,
    )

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
        const val STALE_SYNC_THRESHOLD_MS = 2L * 60L * 1000L
        const val FOREGROUND_SYNC_INTERVAL_MS = 5L * 60L * 1000L
        const val FOREGROUND_SYNC_MIN_GAP_MS = 4L * 60L * 1000L
        const val POST_READING_DEBOUNCE_MS = 15_000L
        const val READING_PULSE_MIN_GAP_MS = 5_000L
        const val REALTIME_SYNC_COOLDOWN_MS = 10_000L
        private const val EXTENSION_INSTALL_TIMEOUT_MS = 60_000L
        private const val INTERACTIVE_EXTENSION_INSTALL_TIMEOUT_MS = 90_000L

        internal fun computeCategoryHash(
            order: Long,
            flags: Long,
            shelfKind: String?,
            isHiddenVault: Boolean?,
        ): String {
            return MeowmiSyncCodec.sha256Hex("$order|$flags|${shelfKind.orEmpty()}|${isHiddenVault ?: ""}")
        }

        internal fun collectVaultProtectedCategories(
            localCategories: List<Category>,
            shelfMetaById: Map<Long, ShelfCategoryMeta>,
            prevCatSnapshots: Map<String, Long>,
            categoryMetaHashes: Map<String, String>,
            now: Long,
        ): List<SyncCategoryV1> {
            val protected = mutableListOf<SyncCategoryV1>()
            for (category in localCategories) {
                val shelfMeta = shelfMetaById[category.id] ?: continue
                if (!shelfMeta.isHiddenVault) continue
                val shelfKindName = shelfMeta.shelfKind.name
                val currentHash = computeCategoryHash(
                    order = category.order,
                    flags = category.flags,
                    shelfKind = shelfKindName,
                    isHiddenVault = true,
                )
                val updatedAt = resolveEntityUpdatedAt(
                    prevUpdatedAt = prevCatSnapshots[category.name],
                    prevHash = categoryMetaHashes[category.name],
                    currentHash = currentHash,
                    now = now,
                )
                protected.add(
                    SyncCategoryV1(
                        name = category.name,
                        order = category.order,
                        flags = category.flags,
                        shelfKind = shelfKindName,
                        isHiddenVault = true,
                        updatedAt = updatedAt,
                    ),
                )
            }
            return protected.sortedBy { it.name }
        }

        internal fun applyScopePreservation(
            merged: SyncEnvelopeV1,
            remote: SyncEnvelopeV1,
            syncLibrary: Boolean,
            syncShelves: Boolean,
            syncWorks: Boolean,
            syncBookmarks: Boolean,
        ): SyncEnvelopeV1 {
            val preservedCategories = if (syncShelves) {
                merged.categories
            } else {
                // Keep remote categories and also preserve any Vault-flagged category metadata
                // emitted when syncLibrary is enabled with syncShelves disabled.
                val byName = LinkedHashMap<String, SyncCategoryV1>()
                for (cat in remote.categories) {
                    byName[cat.name] = cat
                }
                if (syncLibrary) {
                    for (cat in merged.categories) {
                        if (cat.isHiddenVault == true) {
                            byName[cat.name] = cat
                        }
                    }
                }
                byName.values.sortedBy { it.name }
            }
            // A remote shelf change can put a previously visible local title in the Vault.
            // Enforce that boundary after merge, without altering disabled scopes or other progress fields.
            val scopedManga = if (syncLibrary) {
                val hidden = preservedCategories.filter { it.isHiddenVault == true }.mapTo(hashSetOf()) { it.name }
                merged.manga.map { manga ->
                    if (manga.activityV1 != null && (!manga.favorite || manga.categories.any { it in hidden })) {
                        manga.copy(activityV1 = null)
                    } else {
                        manga
                    }
                }
            } else {
                remote.manga
            }
            return merged.copy(
                categories = preservedCategories,
                deletedCategories = if (syncShelves) merged.deletedCategories else remote.deletedCategories,
                manga = scopedManga,
                deletedManga = if (syncLibrary) merged.deletedManga else remote.deletedManga,
                sources = if (syncLibrary) merged.sources else remote.sources,
                unifiedWorks = if (syncWorks) merged.unifiedWorks else remote.unifiedWorks,
                deletedUnifiedWorks = if (syncWorks) merged.deletedUnifiedWorks else remote.deletedUnifiedWorks,
                panelBookmarks = if (syncBookmarks) merged.panelBookmarks else remote.panelBookmarks,
                deletedPanelBookmarks = if (syncBookmarks) {
                    merged.deletedPanelBookmarks
                } else {
                    remote.deletedPanelBookmarks
                },
            )
        }

        internal fun resolveEntityUpdatedAt(
            prevUpdatedAt: Long?,
            prevHash: String?,
            currentHash: String,
            now: Long,
        ): Long {
            return if (prevUpdatedAt != null && prevHash == currentHash) prevUpdatedAt else now
        }

        internal fun resolveMangaUpdatedAt(
            prevUpdatedAt: Long?,
            prevMetaHash: String?,
            currentMetaHash: String,
            dateAddedMs: Long,
            now: Long,
            reviveRestoredEntries: Boolean = false,
        ): Long {
            return when {
                prevUpdatedAt != null && prevMetaHash == currentMetaHash -> prevUpdatedAt
                prevMetaHash != null && prevMetaHash != currentMetaHash -> now
                reviveRestoredEntries -> now
                dateAddedMs > 0L -> dateAddedMs
                else -> now
            }
        }

        internal fun resolveChapterLastModifiedAt(
            prevFp: SyncStateFingerprint?,
            currentHash: String,
            hasProgress: Boolean,
            now: Long,
        ): Long {
            return when {
                prevFp == null -> if (hasProgress) now else 0L
                prevFp.hash == currentHash -> prevFp.modifiedAt
                else -> now
            }
        }

        internal fun resolveTrackUpdatedAt(
            prevFp: SyncStateFingerprint?,
            currentHash: String,
            now: Long,
        ): Long {
            return when {
                prevFp == null -> now
                prevFp.hash == currentHash -> prevFp.modifiedAt
                else -> now
            }
        }

        internal fun selectAvailableExtensionOffer(
            syncExt: SyncExtensionV1,
            available: List<Extension.Available>,
            priorityOrder: List<String> = emptyList(),
        ): Extension.Available? {
            val targetPkg = MeowmiSyncCodec.normalizePkgName(syncExt.pkgName)
            if (targetPkg.isEmpty()) return null
            val candidates = available.filter { MeowmiSyncCodec.normalizePkgName(it.pkgName) == targetPkg }
            if (candidates.isEmpty()) return null

            val targetRepo = syncExt.repoUrl?.let(MeowmiSyncCodec::normalizeRepoUrl)?.takeIf { it.isNotBlank() }
            if (targetRepo != null) {
                val repoMatches = candidates.filter {
                    MeowmiSyncCodec.normalizeRepoUrl(it.store.indexUrl) == targetRepo
                }
                if (repoMatches.isNotEmpty()) {
                    return repoMatches.maxWith(
                        compareBy<Extension.Available> { it.versionCode }.thenBy { it.libVersion },
                    )
                }
            }

            val rankByKey = priorityOrder
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .distinct()
                .withIndex()
                .associate { (idx, key) -> key to idx }

            return candidates.minWith(
                compareBy<Extension.Available> { offer ->
                    rankByKey[offer.store.signingKey.trim().lowercase(Locale.ROOT)] ?: Int.MAX_VALUE
                }.thenByDescending { it.versionCode }
                    .thenByDescending { it.libVersion },
            )
        }
    }
}
