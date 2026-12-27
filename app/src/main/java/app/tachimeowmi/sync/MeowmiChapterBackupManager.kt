package app.tachimeowmi.sync

import android.content.Context
import app.tachimeowmi.data.DriveChapterBackupRecord
import app.tachimeowmi.data.DriveTrashIntentItemRecord
import app.tachimeowmi.data.DriveTrashIntentRecord
import app.tachimeowmi.data.MeowmiMetaDatabase
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalSource
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ChapterBackupUiState(
    val backedUpCount: Int = 0,
    val isRunning: Boolean = false,
    val statusText: String? = null,
    val lastError: String? = null,
    val needsDriveFilePermission: Boolean = false,
)

@Inject
@SingleIn(AppScope::class)
class MeowmiChapterBackupManager(
    private val context: Context,
    private val preferences: MeowmiSyncPreferences,
    private val authManager: MeowmiDriveAuthManager,
    private val driveClient: MeowmiDriveClient,
    private val metaDatabase: MeowmiMetaDatabase,
    private val downloadProvider: DownloadProvider,
    private val downloadCache: DownloadCache,
    private val storageManager: StorageManager,
    private val sourceManager: SourceManager,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val getFavorites: GetFavorites,
) {
    private val appContext = context.applicationContext
    private val bulkMutex = Mutex()
    private val folderIdCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var cachedRootFolderId: String? = null

    private val _chapterBackupState = MutableStateFlow(loadInitialUiState())
    val chapterBackupState: StateFlow<ChapterBackupUiState> = _chapterBackupState.asStateFlow()

    fun refreshState() {
        val count = runCatching { metaDatabase.countDriveChapterBackups() }.getOrDefault(0)
        val needsPerm = preferences.isSignedIn &&
            preferences.backupDownloadedChapters &&
            !preferences.hasDriveFileAccess
        _chapterBackupState.update { current ->
            current.copy(
                backedUpCount = count,
                needsDriveFilePermission = needsPerm,
                lastError = if (!needsPerm && current.needsDriveFilePermission) null else current.lastError,
            )
        }
    }

    fun clearSessionCache() {
        cachedRootFolderId = null
        folderIdCache.clear()
        _chapterBackupState.value = ChapterBackupUiState(
            backedUpCount = 0,
            isRunning = false,
            statusText = null,
            lastError = null,
            needsDriveFilePermission = false,
        )
    }

    fun onChapterDownloaded(manga: Manga, chapter: Chapter) {
        if (!preferences.backupDownloadedChapters || !preferences.isSignedIn) return
        if (manga.source == LocalSource.ID) return
        MeowmiChapterBackupWorker.enqueueUploadChapter(
            context = appContext,
            mangaId = manga.id,
            chapterId = chapter.id,
            wifiOnly = preferences.backupWifiOnly,
        )
    }

    @Suppress("UNUSED_PARAMETER")
    fun onChaptersDeletedLocally(manga: Manga, chapters: List<Chapter>) {
        // Automatic local-to-cloud deletion is disabled by policy (cloudDeletePolicyVersion = 2).
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun onMangaDeletedLocally(manga: Manga) {
        // Automatic local-to-cloud deletion is disabled by policy (cloudDeletePolicyVersion = 2).
    }

    suspend fun enqueueExplicitTrashIntent(chapterHashes: List<String>): Result<String> = withContext(Dispatchers.IO) {
        if (!preferences.isSignedIn) {
            return@withContext Result.failure(
                IllegalStateException("Sign in with Google Drive before trashing backups."),
            )
        }
        if (!preferences.hasDriveFileAccess) {
            return@withContext Result.failure(
                DriveUnauthorizedException("Grant Google Drive file access before trashing backups."),
            )
        }
        val activeEmail = MeowmiSyncCodec.normalizeAccountEmail(preferences.accountEmail)
            ?: return@withContext Result.failure(
                IllegalStateException("Active Google account email is unavailable."),
            )

        val items = mutableListOf<DriveTrashIntentItemRecord>()
        val intentId = UUID.randomUUID().toString().lowercase(Locale.ROOT)
        for (hash in chapterHashes.distinct()) {
            if (hash.isBlank()) continue
            val record = metaDatabase.getDriveChapterBackup(hash) ?: continue
            if (record.driveFileId.isBlank() || record.mangaKey.isBlank()) continue
            items.add(
                DriveTrashIntentItemRecord(
                    intentId = intentId,
                    driveFileId = record.driveFileId,
                    chapterHash = record.chapterHash,
                    mangaKey = record.mangaKey,
                    status = MeowmiMetaDatabase.TRASH_ITEM_STATUS_PENDING,
                ),
            )
        }
        if (items.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("No backed-up Drive chapters matched."))
        }

        val intent = DriveTrashIntentRecord(
            intentId = intentId,
            accountEmail = activeEmail,
            status = MeowmiMetaDatabase.TRASH_INTENT_STATUS_PENDING,
            createdAt = System.currentTimeMillis(),
        )
        metaDatabase.createDriveTrashIntent(intent, items)
        MeowmiChapterBackupWorker.enqueueTrashIntent(context = appContext, intentId = intentId)
        Result.success(intentId)
    }

    suspend fun executeExplicitTrashIntentNow(intentId: String): Result<Int> = withContext(Dispatchers.IO) {
        val result = executeExplicitTrashIntent(
            intentId = intentId,
            activeAccountEmail = preferences.accountEmail,
            hasDriveFileAccess = preferences.hasDriveFileAccess,
            metaDatabase = metaDatabase,
            driveClient = driveClient,
            acquireToken = { acquireDriveFileAccessToken() },
            onError = ::handleDriveError,
        )
        if (result.isSuccess) {
            refreshState()
        }
        result
    }

    fun backupAllExistingDownloads() {
        if (!preferences.isSignedIn) {
            _chapterBackupState.update {
                it.copy(lastError = "Sign in with Google Drive before backing up chapters.")
            }
            return
        }
        if (!preferences.backupDownloadedChapters) {
            _chapterBackupState.update {
                it.copy(lastError = "Enable chapter backup before backing up existing downloads.")
            }
            return
        }
        _chapterBackupState.update {
            it.copy(
                lastError = null,
                statusText = "Queued backup of downloaded chapters",
            )
        }
        MeowmiChapterBackupWorker.enqueueBackupAll(
            context = appContext,
            wifiOnly = preferences.backupWifiOnly,
        )
    }

    fun restoreMissingDownloadsFromDrive() {
        if (!preferences.isSignedIn) {
            _chapterBackupState.update {
                it.copy(lastError = "Sign in with Google Drive before restoring chapters.")
            }
            return
        }
        _chapterBackupState.update {
            it.copy(
                lastError = null,
                statusText = "Queued chapter restore from Google Drive",
            )
        }
        MeowmiChapterBackupWorker.enqueueRestoreAll(
            context = appContext,
            wifiOnly = preferences.backupWifiOnly,
        )
    }

    suspend fun backupSingleChapterNow(mangaId: Long, chapterId: Long): Result<Boolean> = withContext(Dispatchers.IO) {
        if (!preferences.backupDownloadedChapters || !preferences.isSignedIn) {
            return@withContext Result.success(false)
        }
        val manga = runCatching { mangaRepository.getMangaById(mangaId) }.getOrNull()
            ?: return@withContext Result.success(false)
        val chapter = chapterRepository.getChapterById(chapterId)
            ?: return@withContext Result.success(false)
        if (manga.source == LocalSource.ID) {
            return@withContext Result.success(false)
        }

        val chapterHash = computeChapterHash(manga.source, manga.url, chapter.url)
        if (metaDatabase.getDriveChapterBackup(chapterHash) != null) {
            return@withContext Result.success(false)
        }

        val tokenResult = acquireDriveFileAccessToken()
        val token = tokenResult.getOrElse { error -> return@withContext Result.failure(error) }

        val rootFolderId = resolveLibraryRootFolderId(token).getOrElse { error ->
            handleDriveError(error)
            return@withContext Result.failure(error)
        }

        val source = sourceManager.get(manga.source) ?: sourceManager.getOrStub(manga.source)
        backupChapterWithToken(
            accessToken = token,
            rootFolderId = rootFolderId,
            manga = manga,
            chapter = chapter,
            source = source,
        )
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun deleteChaptersFromDriveNow(chapterHashes: List<String>): Result<Int> {
        // Legacy automatic HTTP DELETE path is retired. Use enqueueExplicitTrashIntent instead.
        return Result.success(0)
    }

    suspend fun backupAllExistingDownloadsNow(): Result<Int> = withContext(Dispatchers.IO) {
        if (!preferences.backupDownloadedChapters || !preferences.isSignedIn) {
            return@withContext Result.success(0)
        }

        bulkMutex.withLock {
            _chapterBackupState.update {
                it.copy(
                    isRunning = true,
                    lastError = null,
                    statusText = "Scanning downloaded chapters...",
                )
            }

            try {
                val token = acquireDriveFileAccessToken().getOrElse { error ->
                    _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                    return@withLock Result.failure(error)
                }

                val rootFolderId = resolveLibraryRootFolderId(token).getOrElse { error ->
                    handleDriveError(error)
                    _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                    return@withLock Result.failure(error)
                }

                val libraryManga = getFavorites.await()
                var uploadedCount = 0
                var skippedCount = 0

                for (manga in libraryManga) {
                    if (manga.source == LocalSource.ID) continue
                    val source = sourceManager.get(manga.source) ?: sourceManager.getOrStub(manga.source)
                    val chapters = chapterRepository.getChapterByMangaId(manga.id)
                    if (chapters.isEmpty()) continue

                    val downloadedIds = downloadProvider.findDownloadedChapterIds(chapters, manga, source)
                    if (downloadedIds.isEmpty()) continue

                    val downloadedChapters = chapters
                        .filter { it.id in downloadedIds }
                        .sortedBy { it.chapterNumber }

                    for (chapter in downloadedChapters) {
                        val hash = computeChapterHash(manga.source, manga.url, chapter.url)
                        if (metaDatabase.getDriveChapterBackup(hash) != null) {
                            skippedCount++
                            continue
                        }

                        _chapterBackupState.update {
                            it.copy(
                                statusText = "Backing up ${manga.title} (${uploadedCount + 1})...",
                            )
                        }

                        val uploadResult = backupChapterWithToken(
                            accessToken = token,
                            rootFolderId = rootFolderId,
                            manga = manga,
                            chapter = chapter,
                            source = source,
                        )
                        val uploadError = uploadResult.exceptionOrNull()
                        if (uploadError != null) {
                            if (uploadError is CancellationException) throw uploadError
                            if (uploadError is DriveUnauthorizedException ||
                                uploadError is DriveApiDisabledException ||
                                uploadError is DriveRateLimitException
                            ) {
                                handleDriveError(uploadError)
                                _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                                return@withLock Result.failure(uploadError)
                            }
                            logcat(LogPriority.WARN, uploadError) {
                                "Skipping chapter backup for ${manga.title} / ${chapter.name}"
                            }
                            continue
                        }
                        if (uploadResult.getOrDefault(false)) {
                            uploadedCount++
                        } else {
                            skippedCount++
                        }
                    }
                }

                val summary = when {
                    uploadedCount > 0 -> "Backed up $uploadedCount chapter(s) to Google Drive"
                    skippedCount > 0 -> "All downloaded chapters are already backed up"
                    else -> "No downloaded chapters found to back up"
                }
                _chapterBackupState.update {
                    it.copy(
                        isRunning = false,
                        backedUpCount = metaDatabase.countDriveChapterBackups(),
                        statusText = summary,
                        lastError = null,
                        needsDriveFilePermission = false,
                    )
                }
                Result.success(uploadedCount)
            } catch (e: CancellationException) {
                _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                throw e
            } catch (e: Exception) {
                handleDriveError(e)
                _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                Result.failure(e)
            }
        }
    }

    suspend fun restoreMissingDownloadsFromDriveNow(): Result<Int> = withContext(Dispatchers.IO) {
        if (!preferences.isSignedIn) {
            return@withContext Result.success(0)
        }

        bulkMutex.withLock {
            _chapterBackupState.update {
                it.copy(
                    isRunning = true,
                    lastError = null,
                    statusText = "Checking TachiMeowmi Library on Google Drive...",
                )
            }

            try {
                val token = acquireDriveFileAccessToken().getOrElse { error ->
                    _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                    return@withLock Result.failure(error)
                }

                val rootFolderId = resolveLibraryRootFolderId(token).getOrElse { error ->
                    handleDriveError(error)
                    _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                    return@withLock Result.failure(error)
                }

                val mangaFolders = driveClient.listDriveFilesInFolder(
                    accessToken = token,
                    folderId = rootFolderId,
                    mimeTypeFilter = MeowmiDriveClient.FOLDER_MIME_TYPE,
                ).getOrElse { error ->
                    handleDriveError(error)
                    _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                    return@withLock Result.failure(error)
                }

                val libraryManga = getFavorites.await()
                val mangaByKeyProp = libraryManga.associateBy { computeMangaKeyProp(it.source, it.url) }
                val mangaBySanitizedTitle = libraryManga.associateBy {
                    sanitizeDriveName(it.title, MAX_MANGA_FOLDER_NAME_LEN).lowercase(Locale.ROOT)
                }

                var restoredToDownloads = 0
                var restoredToLocalSource = 0

                for (mangaFolder in mangaFolders) {
                    val folderFiles = driveClient.listDriveFilesInFolder(
                        accessToken = token,
                        folderId = mangaFolder.id,
                    ).getOrElse { error ->
                        if (error is DriveUnauthorizedException ||
                            error is DriveApiDisabledException ||
                            error is DriveRateLimitException
                        ) {
                            handleDriveError(error)
                            _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                            return@withLock Result.failure(error)
                        }
                        logcat(LogPriority.WARN, error) { "Failed listing Drive folder ${mangaFolder.name}" }
                        continue
                    }

                    val cbzFiles = folderFiles.filter { file ->
                        file.mimeType == MeowmiDriveClient.CBZ_MIME_TYPE ||
                            file.name.endsWith(".cbz", ignoreCase = true)
                    }
                    if (cbzFiles.isEmpty()) continue

                    val folderMangaKey = mangaFolder.appProperties[PROP_MANGA_KEY]
                    val matchedManga = folderMangaKey?.let { mangaByKeyProp[it] }
                        ?: mangaBySanitizedTitle[mangaFolder.name.lowercase(Locale.ROOT)]

                    val installedSource = matchedManga?.let { manga ->
                        sourceManager.get(manga.source)
                            ?.takeIf { src -> src !is StubSource && src.id != LocalSource.ID }
                    }

                    if (matchedManga != null && installedSource != null) {
                        val chapters = chapterRepository.getChapterByMangaId(matchedManga.id)
                        val chaptersByHash = chapters.associateBy { chapter ->
                            computeChapterHash(matchedManga.source, matchedManga.url, chapter.url)
                        }
                        val chaptersByCbzName = chapters.associateBy { chapter ->
                            formatChapterCbzName(chapter.chapterNumber, chapter.name).lowercase(Locale.ROOT)
                        }
                        val mangaDir = downloadProvider.getMangaDir(matchedManga.title, installedSource).getOrNull()

                        for (driveFile in cbzFiles) {
                            val fileHash = driveFile.appProperties[PROP_CHAPTER_HASH]
                            val matchedChapter = fileHash?.let { chaptersByHash[it] }
                                ?: chaptersByCbzName[driveFile.name.lowercase(Locale.ROOT)]

                            if (matchedChapter != null && mangaDir != null) {
                                val resolvedHash = fileHash
                                    ?: computeChapterHash(matchedManga.source, matchedManga.url, matchedChapter.url)
                                val existingLocal = downloadProvider.findChapterDir(
                                    chapterName = matchedChapter.name,
                                    chapterScanlator = matchedChapter.scanlator,
                                    chapterUrl = matchedChapter.url,
                                    mangaTitle = matchedManga.title,
                                    source = installedSource,
                                )
                                if (existingLocal != null && existingLocal.exists()) {
                                    recordDriveBackupMetadata(
                                        chapterHash = resolvedHash,
                                        mangaKey = folderMangaKey
                                            ?: computeMangaKeyProp(matchedManga.source, matchedManga.url),
                                        chapterUrl = matchedChapter.url,
                                        folderId = mangaFolder.id,
                                        driveFile = driveFile,
                                    )
                                    continue
                                }

                                _chapterBackupState.update {
                                    it.copy(
                                        statusText = "Restoring ${matchedManga.title}: ${driveFile.name}...",
                                    )
                                }

                                val chapterDirname = downloadProvider.getChapterDirName(
                                    chapterName = matchedChapter.name,
                                    chapterScanlator = matchedChapter.scanlator,
                                    chapterUrl = matchedChapter.url,
                                )
                                val saved = downloadDriveCbzIntoUniDir(
                                    accessToken = token,
                                    driveFile = driveFile,
                                    targetDir = mangaDir,
                                    targetFileName = "$chapterDirname.cbz",
                                )
                                val saveErr = saved.exceptionOrNull()
                                if (saveErr != null) {
                                    if (saveErr is CancellationException) throw saveErr
                                    if (saveErr is DriveUnauthorizedException ||
                                        saveErr is DriveApiDisabledException ||
                                        saveErr is DriveRateLimitException
                                    ) {
                                        handleDriveError(saveErr)
                                        _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                                        return@withLock Result.failure(saveErr)
                                    }
                                    logcat(LogPriority.WARN, saveErr) {
                                        "Failed restoring ${driveFile.name} to downloads"
                                    }
                                    continue
                                }
                                if (saved.getOrDefault(false)) {
                                    downloadCache.addChapter(chapterDirname, mangaDir, matchedManga)
                                    recordDriveBackupMetadata(
                                        chapterHash = resolvedHash,
                                        mangaKey = folderMangaKey
                                            ?: computeMangaKeyProp(matchedManga.source, matchedManga.url),
                                        chapterUrl = matchedChapter.url,
                                        folderId = mangaFolder.id,
                                        driveFile = driveFile,
                                    )
                                    restoredToDownloads++
                                }
                            } else {
                                val fallbackSaved = restoreCbzToLocalSource(
                                    accessToken = token,
                                    mangaFolderName = matchedManga.title,
                                    driveFile = driveFile,
                                )
                                val fallbackErr = fallbackSaved.exceptionOrNull()
                                if (fallbackErr != null) {
                                    if (fallbackErr is CancellationException) throw fallbackErr
                                    if (fallbackErr is DriveUnauthorizedException ||
                                        fallbackErr is DriveApiDisabledException ||
                                        fallbackErr is DriveRateLimitException
                                    ) {
                                        handleDriveError(fallbackErr)
                                        _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                                        return@withLock Result.failure(fallbackErr)
                                    }
                                    logcat(LogPriority.WARN, fallbackErr) {
                                        "Failed restoring ${driveFile.name} to Local Source"
                                    }
                                    continue
                                }
                                if (fallbackSaved.getOrDefault(false)) {
                                    restoredToLocalSource++
                                }
                            }
                        }
                    } else {
                        val fallbackTitle = matchedManga?.title ?: mangaFolder.name
                        for (driveFile in cbzFiles) {
                            _chapterBackupState.update {
                                it.copy(
                                    statusText = "Restoring to Local Source: $fallbackTitle / ${driveFile.name}...",
                                )
                            }
                            val fallbackSaved = restoreCbzToLocalSource(
                                accessToken = token,
                                mangaFolderName = fallbackTitle,
                                driveFile = driveFile,
                            )
                            val fallbackErr = fallbackSaved.exceptionOrNull()
                            if (fallbackErr != null) {
                                if (fallbackErr is CancellationException) throw fallbackErr
                                if (fallbackErr is DriveUnauthorizedException ||
                                    fallbackErr is DriveApiDisabledException ||
                                    fallbackErr is DriveRateLimitException
                                ) {
                                    handleDriveError(fallbackErr)
                                    _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                                    return@withLock Result.failure(fallbackErr)
                                }
                                logcat(LogPriority.WARN, fallbackErr) {
                                    "Failed restoring ${driveFile.name} to Local Source"
                                }
                                continue
                            }
                            if (fallbackSaved.getOrDefault(false)) {
                                restoredToLocalSource++
                            }
                        }
                    }
                }

                val totalRestored = restoredToDownloads + restoredToLocalSource
                val summary = when {
                    totalRestored == 0 -> "All Drive chapters are already available locally"
                    restoredToLocalSource > 0 && restoredToDownloads > 0 ->
                        "Restored $restoredToDownloads chapter(s) and $restoredToLocalSource to Local Source"
                    restoredToLocalSource > 0 ->
                        "Restored $restoredToLocalSource chapter(s) to Local Source"
                    else -> "Restored $restoredToDownloads chapter(s) from Google Drive"
                }
                _chapterBackupState.update {
                    it.copy(
                        isRunning = false,
                        backedUpCount = metaDatabase.countDriveChapterBackups(),
                        statusText = summary,
                        lastError = null,
                        needsDriveFilePermission = false,
                    )
                }
                Result.success(totalRestored)
            } catch (e: CancellationException) {
                _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                throw e
            } catch (e: Exception) {
                handleDriveError(e)
                _chapterBackupState.update { it.copy(isRunning = false, statusText = null) }
                Result.failure(e)
            }
        }
    }

    private suspend fun backupChapterWithToken(
        accessToken: String,
        rootFolderId: String,
        manga: Manga,
        chapter: Chapter,
        source: Source,
    ): Result<Boolean> {
        val chapterHash = computeChapterHash(manga.source, manga.url, chapter.url)
        val mangaKeyProp = computeMangaKeyProp(manga.source, manga.url)
        if (metaDatabase.getDriveChapterBackup(chapterHash) != null) {
            return Result.success(false)
        }

        val chapterUniFile = downloadProvider.findChapterDir(
            chapterName = chapter.name,
            chapterScanlator = chapter.scanlator,
            chapterUrl = chapter.url,
            mangaTitle = manga.title,
            source = source,
        )
        if (chapterUniFile == null || !chapterUniFile.exists()) {
            return Result.success(false)
        }

        val remoteExisting = driveClient.findDriveFileByAppProperty(
            accessToken = accessToken,
            key = PROP_CHAPTER_HASH,
            value = chapterHash,
        )
        val remoteErr = remoteExisting.exceptionOrNull()
        if (remoteErr != null) {
            handleDriveError(remoteErr)
            return Result.failure(remoteErr)
        }
        val existingFile = remoteExisting.getOrNull()
        if (existingFile != null) {
            recordDriveBackupMetadata(
                chapterHash = chapterHash,
                mangaKey = mangaKeyProp,
                chapterUrl = chapter.url,
                folderId = existingFile.parents.firstOrNull().orEmpty(),
                driveFile = existingFile,
            )
            refreshState()
            return Result.success(false)
        }

        val mangaFolderId = resolveMangaFolderId(
            accessToken = accessToken,
            rootFolderId = rootFolderId,
            manga = manga,
            mangaKeyProp = mangaKeyProp,
        ).getOrElse { error ->
            handleDriveError(error)
            return Result.failure(error)
        }

        val tempDir = File(appContext.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val tempCbzFile = File.createTempFile("upload_${chapterHash}_", ".cbz", tempDir)
        return try {
            val prepared = prepareCbzTempFile(chapterUniFile, tempCbzFile)
            if (!prepared) {
                return Result.success(false)
            }

            val cbzFileName = formatChapterCbzName(chapter.chapterNumber, chapter.name)
            val appProperties = mapOf(
                PROP_ROLE to ROLE_CHAPTER_CBZ,
                PROP_MANGA_KEY to mangaKeyProp,
                PROP_CHAPTER_HASH to chapterHash,
                PROP_CHAPTER_NUM to formatChapterNumberProp(chapter.chapterNumber),
            )
            val uploadResult = driveClient.uploadCbzResumable(
                accessToken = accessToken,
                parentFolderId = mangaFolderId,
                fileName = cbzFileName,
                cbzFile = tempCbzFile,
                appProperties = appProperties,
            )
            val uploadErr = uploadResult.exceptionOrNull()
            if (uploadErr != null) {
                handleDriveError(uploadErr)
                return Result.failure(uploadErr)
            }
            val uploadedFile = uploadResult.getOrThrow()
            metaDatabase.upsertDriveChapterBackup(
                DriveChapterBackupRecord(
                    chapterHash = chapterHash,
                    mangaKey = mangaKeyProp,
                    chapterUrl = chapter.url,
                    driveFileId = uploadedFile.id,
                    folderId = mangaFolderId,
                    fileName = uploadedFile.name.ifBlank { cbzFileName },
                    sizeBytes = uploadedFile.size ?: tempCbzFile.length(),
                    uploadedAt = System.currentTimeMillis(),
                ),
            )
            refreshState()
            Result.success(true)
        } finally {
            tempCbzFile.delete()
        }
    }

    private suspend fun restoreCbzToLocalSource(
        accessToken: String,
        mangaFolderName: String,
        driveFile: DriveLibraryFile,
    ): Result<Boolean> {
        val localSourceRoot = storageManager.getLocalSourceDirectory()
            ?: return Result.failure(IllegalStateException("Local Source storage directory is unavailable."))
        val sanitizedFolder = sanitizeDriveName(mangaFolderName, MAX_MANGA_FOLDER_NAME_LEN)
        val mangaLocalDir = localSourceRoot.createDirectory(sanitizedFolder)
            ?: return Result.failure(
                IllegalStateException("Could not create Local Source directory for $sanitizedFolder."),
            )

        val safeCbzName = sanitizeCbzFileName(driveFile.name)
        if (mangaLocalDir.findFile(safeCbzName) != null) {
            return Result.success(false)
        }

        return downloadDriveCbzIntoUniDir(
            accessToken = accessToken,
            driveFile = driveFile,
            targetDir = mangaLocalDir,
            targetFileName = safeCbzName,
        )
    }

    private suspend fun downloadDriveCbzIntoUniDir(
        accessToken: String,
        driveFile: DriveLibraryFile,
        targetDir: UniFile,
        targetFileName: String,
    ): Result<Boolean> {
        val tempDir = File(appContext.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val tempFile = File.createTempFile("restore_${driveFile.id}_", ".cbz", tempDir)
        return try {
            val downloadResult = driveClient.downloadDriveFileToFile(
                accessToken = accessToken,
                fileId = driveFile.id,
                destFile = tempFile,
            )
            val downloadErr = downloadResult.exceptionOrNull()
            if (downloadErr != null) {
                return Result.failure(downloadErr)
            }

            val destUniFile = targetDir.createFile(targetFileName)
                ?: return Result.failure(
                    IllegalStateException("Could not create local file $targetFileName."),
                )
            try {
                FileInputStream(tempFile).use { input ->
                    destUniFile.openOutputStream().use { output ->
                        input.copyTo(output, bufferSize = STREAM_BUFFER_BYTES)
                    }
                }
            } catch (e: Exception) {
                destUniFile.delete()
                throw e
            }
            Result.success(true)
        } finally {
            tempFile.delete()
        }
    }

    private fun prepareCbzTempFile(sourceUniFile: UniFile, destCbzFile: File): Boolean {
        if (sourceUniFile.isFile && sourceUniFile.name?.endsWith(".cbz", ignoreCase = true) == true) {
            sourceUniFile.openInputStream().use { input ->
                FileOutputStream(destCbzFile).use { output ->
                    input.copyTo(output, bufferSize = STREAM_BUFFER_BYTES)
                }
            }
            return destCbzFile.length() > 0L
        }

        if (sourceUniFile.isDirectory) {
            val childFiles = sourceUniFile.listFiles()
                .orEmpty()
                .filter { file ->
                    val name = file.name
                    file.isFile &&
                        !name.isNullOrBlank() &&
                        name != ".nomedia" &&
                        !name.endsWith(".tmp", ignoreCase = true)
                }
                .sortedBy { it.name.orEmpty() }
            if (childFiles.isEmpty()) return false

            var entriesWritten = 0
            ZipOutputStream(BufferedOutputStream(FileOutputStream(destCbzFile))).use { zos ->
                zos.setLevel(Deflater.NO_COMPRESSION)
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                for (child in childFiles) {
                    val entryName = child.name ?: continue
                    zos.putNextEntry(ZipEntry(entryName))
                    child.openInputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            zos.write(buffer, 0, read)
                        }
                    }
                    zos.closeEntry()
                    entriesWritten++
                }
            }
            return entriesWritten > 0 && destCbzFile.length() > 0L
        }

        return false
    }

    private suspend fun resolveLibraryRootFolderId(accessToken: String): Result<String> {
        cachedRootFolderId?.takeIf { it.isNotBlank() }?.let { return Result.success(it) }
        val result = driveClient.findOrCreateDriveFolder(
            accessToken = accessToken,
            name = LIBRARY_ROOT_FOLDER_NAME,
            parentId = null,
            appProperties = mapOf(PROP_ROLE to ROLE_LIBRARY_ROOT),
        )
        result.getOrNull()?.let { cachedRootFolderId = it }
        return result
    }

    private suspend fun resolveMangaFolderId(
        accessToken: String,
        rootFolderId: String,
        manga: Manga,
        mangaKeyProp: String,
    ): Result<String> {
        folderIdCache[mangaKeyProp]?.takeIf { it.isNotBlank() }?.let { return Result.success(it) }
        val sanitizedTitle = sanitizeDriveName(manga.title, MAX_MANGA_FOLDER_NAME_LEN)
        val result = driveClient.findOrCreateDriveFolder(
            accessToken = accessToken,
            name = sanitizedTitle,
            parentId = rootFolderId,
            appProperties = mapOf(
                PROP_ROLE to ROLE_MANGA_FOLDER,
                PROP_MANGA_KEY to mangaKeyProp,
            ),
        )
        result.getOrNull()?.let { folderIdCache[mangaKeyProp] = it }
        return result
    }

    private suspend fun acquireDriveFileAccessToken(): Result<String> {
        return when (val authResult = authManager.authorizeDriveAppData(activity = null, includeDriveFile = true)) {
            is DriveAuthResult.Authorized -> {
                preferences.hasDriveFileAccess = true
                _chapterBackupState.update { it.copy(needsDriveFilePermission = false) }
                Result.success(authResult.accessToken)
            }
            is DriveAuthResult.NeedsResolution -> {
                preferences.hasDriveFileAccess = false
                val message = "Grant Google Drive file access to back up or restore chapters."
                _chapterBackupState.update {
                    it.copy(
                        needsDriveFilePermission = true,
                        lastError = message,
                    )
                }
                Result.failure(DriveUnauthorizedException(message))
            }
            is DriveAuthResult.Unavailable -> {
                _chapterBackupState.update { it.copy(lastError = authResult.message) }
                Result.failure(IllegalStateException(authResult.message))
            }
            is DriveAuthResult.Failed -> {
                _chapterBackupState.update { it.copy(lastError = authResult.message) }
                Result.failure(authResult.cause ?: IllegalStateException(authResult.message))
            }
        }
    }

    private fun handleDriveError(error: Throwable) {
        if (error is DriveUnauthorizedException) {
            preferences.hasDriveFileAccess = false
            cachedRootFolderId = null
            folderIdCache.clear()
            _chapterBackupState.update {
                it.copy(
                    needsDriveFilePermission = true,
                    lastError = error.message ?: "Google Drive file permission is required.",
                )
            }
        } else {
            _chapterBackupState.update {
                it.copy(
                    lastError = error.message?.takeIf { msg -> msg.isNotBlank() }
                        ?: "Chapter backup failed.",
                )
            }
        }
    }

    private fun recordDriveBackupMetadata(
        chapterHash: String,
        mangaKey: String,
        chapterUrl: String,
        folderId: String,
        driveFile: DriveLibraryFile,
    ) {
        metaDatabase.upsertDriveChapterBackup(
            DriveChapterBackupRecord(
                chapterHash = chapterHash,
                mangaKey = mangaKey,
                chapterUrl = chapterUrl,
                driveFileId = driveFile.id,
                folderId = folderId,
                fileName = driveFile.name,
                sizeBytes = driveFile.size ?: 0L,
                uploadedAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun loadInitialUiState(): ChapterBackupUiState {
        val count = runCatching { metaDatabase.countDriveChapterBackups() }.getOrDefault(0)
        val needsPerm = preferences.isSignedIn &&
            preferences.backupDownloadedChapters &&
            !preferences.hasDriveFileAccess
        return ChapterBackupUiState(
            backedUpCount = count,
            needsDriveFilePermission = needsPerm,
        )
    }

    companion object {
        const val LIBRARY_ROOT_FOLDER_NAME = "TachiMeowmi Library"
        const val MAX_MANGA_FOLDER_NAME_LEN = 100
        const val MAX_CHAPTER_BASE_NAME_LEN = 115

        const val PROP_ROLE = "tachimeowmiRole"
        const val PROP_MANGA_KEY = "tachimeowmiMangaKey"
        const val PROP_CHAPTER_HASH = "tachimeowmiChapterHash"
        const val PROP_CHAPTER_NUM = "tachimeowmiChapterNum"

        const val ROLE_LIBRARY_ROOT = "library_root"
        const val ROLE_MANGA_FOLDER = "manga_folder"
        const val ROLE_CHAPTER_CBZ = "chapter_cbz"

        private const val CACHE_SUBDIR = "meowmi_cbz_backup"
        private const val STREAM_BUFFER_BYTES = 64 * 1024

        private val INVALID_DRIVE_CHARS_REGEX = Regex("[<>:\"/\\\\|?*]")
        private val WHITESPACE_RUN_REGEX = Regex("\\s+")
        private val CHAPTER_PREFIX_REGEX = Regex("^(?:chapter|ch)(?:[.\\s\\d_-]|$)", RegexOption.IGNORE_CASE)

        fun sanitizeDriveName(raw: String, maxLen: Int = MAX_MANGA_FOLDER_NAME_LEN): String {
            val cleaned = cleanDriveNameRaw(raw)
            val safe = cleaned.ifEmpty { "Untitled" }
            if (maxLen <= 0) return ""
            return if (safe.length <= maxLen) {
                safe
            } else {
                safe.take(maxLen)
                    .trimEnd { it == ' ' || it == '.' }
                    .ifEmpty { "Untitled".take(maxLen) }
            }
        }

        fun formatChapterCbzName(chapterNumber: Double, chapterName: String): String {
            val baseName = if (chapterNumber.isFinite() && chapterNumber >= 0.0) {
                val formattedNumber = formatPaddedChapterNumber(chapterNumber)
                val cleanedName = cleanDriveNameRaw(chapterName)
                val prefix = "Ch. $formattedNumber"
                val combined = if (cleanedName.isNotEmpty() && !CHAPTER_PREFIX_REGEX.containsMatchIn(cleanedName)) {
                    "$prefix - $cleanedName"
                } else {
                    prefix
                }
                sanitizeDriveName(combined, MAX_CHAPTER_BASE_NAME_LEN)
            } else {
                sanitizeDriveName(chapterName, MAX_CHAPTER_BASE_NAME_LEN)
            }
            return "$baseName.cbz"
        }

        fun computeChapterHash(sourceId: Long, mangaUrl: String, chapterUrl: String): String {
            return MeowmiSyncCodec.sha256Hex("$sourceId|$mangaUrl|$chapterUrl").take(32)
        }

        fun computeMangaKeyProp(sourceId: Long, mangaUrl: String): String {
            val raw = "$sourceId|$mangaUrl"
            return if (raw.toByteArray(Charsets.UTF_8).size <= 90) {
                raw
            } else {
                MeowmiSyncCodec.sha256Hex(raw).take(32)
            }
        }

        fun formatChapterNumberProp(chapterNumber: Double): String {
            if (!chapterNumber.isFinite()) return "-1"
            val normalized = BigDecimal.valueOf(chapterNumber)
                .setScale(4, RoundingMode.HALF_UP)
                .stripTrailingZeros()
            return if (normalized.compareTo(BigDecimal.ZERO) == 0) {
                "0"
            } else {
                normalized.toPlainString()
            }
        }

        private fun formatPaddedChapterNumber(chapterNumber: Double): String {
            val plain = formatChapterNumberProp(chapterNumber)
            val dotIdx = plain.indexOf('.')
            return if (dotIdx < 0) {
                plain.padStart(3, '0')
            } else {
                val intPart = plain.substring(0, dotIdx).padStart(3, '0')
                val fracPart = plain.substring(dotIdx)
                "$intPart$fracPart"
            }
        }

        private fun cleanDriveNameRaw(raw: String): String {
            val withoutControl = buildString(raw.length) {
                for (ch in raw) {
                    if (ch.code >= 0x20) {
                        append(ch)
                    }
                }
            }
            val replaced = INVALID_DRIVE_CHARS_REGEX.replace(withoutControl, "_")
            val collapsed = WHITESPACE_RUN_REGEX.replace(replaced, " ")
            return collapsed.trim { it == ' ' || it == '.' }
        }

        private fun sanitizeCbzFileName(rawName: String): String {
            val withoutExt = if (rawName.endsWith(".cbz", ignoreCase = true)) {
                rawName.dropLast(4)
            } else {
                rawName
            }
            return "${sanitizeDriveName(withoutExt, MAX_CHAPTER_BASE_NAME_LEN)}.cbz"
        }

        internal suspend fun executeExplicitTrashIntent(
            intentId: String,
            activeAccountEmail: String?,
            hasDriveFileAccess: Boolean,
            metaDatabase: MeowmiMetaDatabase,
            driveClient: MeowmiDriveClient,
            acquireToken: suspend () -> Result<String>,
            onError: (Throwable) -> Unit = {},
            now: Long = System.currentTimeMillis(),
        ): Result<Int> {
            val intent = metaDatabase.getDriveTrashIntent(intentId) ?: return Result.success(0)
            if (intent.status != MeowmiMetaDatabase.TRASH_INTENT_STATUS_PENDING || intent.completedAt != null) {
                return Result.success(0)
            }

            val normalizedActive = MeowmiSyncCodec.normalizeAccountEmail(activeAccountEmail)
            val normalizedIntentEmail = MeowmiSyncCodec.normalizeAccountEmail(intent.accountEmail)
            if (normalizedActive == null || normalizedActive != normalizedIntentEmail) {
                val error = IllegalStateException(
                    "Active Google account does not match the account for this Trash request.",
                )
                onError(error)
                return Result.failure(error)
            }

            if (!hasDriveFileAccess) {
                val error = DriveUnauthorizedException(
                    "Grant Google Drive file access before trashing chapter backups.",
                )
                onError(error)
                return Result.failure(error)
            }

            val token = acquireToken().getOrElse { error ->
                onError(error)
                return Result.failure(error)
            }

            val items = metaDatabase.getDriveTrashIntentItems(intentId)
            var trashedCount = 0
            var deniedCount = 0
            var failedCount = 0

            for (item in items) {
                if (item.status != MeowmiMetaDatabase.TRASH_ITEM_STATUS_PENDING) {
                    continue
                }
                when (
                    val trashResult = driveClient.trashDriveFile(
                        accessToken = token,
                        fileId = item.driveFileId,
                        expectedMangaKey = item.mangaKey,
                        expectedChapterHash = item.chapterHash,
                    )
                ) {
                    is DriveTrashResult.Trashed -> {
                        metaDatabase.markTrashItemTrashedAndDeleteBackup(
                            intentId = intentId,
                            driveFileId = item.driveFileId,
                            chapterHash = item.chapterHash,
                        )
                        trashedCount++
                    }
                    is DriveTrashResult.AlreadyTrashed -> {
                        metaDatabase.markTrashItemTrashedAndDeleteBackup(
                            intentId = intentId,
                            driveFileId = item.driveFileId,
                            chapterHash = item.chapterHash,
                            errorMessage = "Already in Google Drive Trash",
                        )
                        trashedCount++
                    }
                    DriveTrashResult.NotFound -> {
                        metaDatabase.markTrashItemTrashedAndDeleteBackup(
                            intentId = intentId,
                            driveFileId = item.driveFileId,
                            chapterHash = item.chapterHash,
                            errorMessage = "File no longer exists on Google Drive",
                        )
                        trashedCount++
                    }
                    is DriveTrashResult.Denied -> {
                        // Preserve local drive_chapter_backups record intact on denial or mismatch.
                        metaDatabase.updateDriveTrashIntentItemStatus(
                            intentId = intentId,
                            driveFileId = item.driveFileId,
                            status = MeowmiMetaDatabase.TRASH_ITEM_STATUS_DENIED,
                            errorMessage = trashResult.reason,
                        )
                        deniedCount++
                    }
                    DriveTrashResult.Unauthorized -> {
                        val error = DriveUnauthorizedException(
                            "Google Drive authorization expired while trashing backup.",
                        )
                        onError(error)
                        return Result.failure(error)
                    }
                    is DriveTrashResult.Failed -> {
                        // Preserve local drive_chapter_backups record intact on failure.
                        metaDatabase.updateDriveTrashIntentItemStatus(
                            intentId = intentId,
                            driveFileId = item.driveFileId,
                            status = MeowmiMetaDatabase.TRASH_ITEM_STATUS_FAILED,
                            errorMessage = trashResult.message,
                        )
                        failedCount++
                    }
                }
            }

            val finalStatus = when {
                deniedCount == 0 && failedCount == 0 -> MeowmiMetaDatabase.TRASH_INTENT_STATUS_COMPLETED
                trashedCount > 0 -> MeowmiMetaDatabase.TRASH_INTENT_STATUS_PARTIAL
                deniedCount > 0 && failedCount == 0 -> MeowmiMetaDatabase.TRASH_INTENT_STATUS_DENIED
                else -> MeowmiMetaDatabase.TRASH_INTENT_STATUS_FAILED
            }
            metaDatabase.completeDriveTrashIntent(
                intentId = intentId,
                status = finalStatus,
                completedAt = now,
            )
            return Result.success(trashedCount)
        }
    }
}
