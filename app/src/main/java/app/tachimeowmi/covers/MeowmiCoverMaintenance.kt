package app.tachimeowmi.covers

import android.content.Context
import app.tachimeowmi.covers.MeowmiCoverSync.CoverState
import app.tachimeowmi.sync.DriveAuthResult
import app.tachimeowmi.sync.DriveUploadResult
import app.tachimeowmi.sync.MeowmiDriveAuthManager
import app.tachimeowmi.sync.MeowmiDriveClient
import app.tachimeowmi.sync.MeowmiSyncPreferences
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.domain.source.interactor.UpdateMangaFromRemote
import okhttp3.CacheControl
import okhttp3.Request
import okio.buffer
import okio.sink
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps library covers healthy and shares them with the desktop app.
 *
 * Repair only looks at library titles that have no usable cover file. It first retries the saved cover
 * address, then asks the source for fresh details (the same thing the manga page refresh does) and tries
 * the new address. Custom covers and covers that already work are never touched.
 *
 * Upload copies each library cover to the hidden Drive app folder once, so the desktop app can show a
 * cover its own engine failed to download.
 */
@Inject
@SingleIn(AppScope::class)
class MeowmiCoverMaintenance(
    context: Context,
    private val getLibraryManga: GetLibraryManga,
    private val mangaRepository: MangaRepository,
    private val coverCache: CoverCache,
    private val sourceManager: SourceManager,
    private val networkHelper: NetworkHelper,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val updateManga: UpdateManga,
    private val syncPreferences: MeowmiSyncPreferences,
    private val authManager: MeowmiDriveAuthManager,
    private val driveClient: MeowmiDriveClient,
) {
    data class RepairSummary(
        val missing: Int,
        val fixed: Int,
        val skippedRecentlyTried: Int,
    ) {
        val stillMissing: Int
            get() = (missing - fixed).coerceAtLeast(0)
    }

    private val appContext = context.applicationContext
    private val repairMutex = Mutex()
    private val uploadMutex = Mutex()

    private val attemptPrefs by lazy {
        appContext.getSharedPreferences(ATTEMPT_PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val uploadPrefs by lazy {
        appContext.getSharedPreferences(UPLOAD_PREFS_NAME, Context.MODE_PRIVATE)
    }

    suspend fun repairMissingCovers(manual: Boolean): RepairSummary = withContext(Dispatchers.IO) {
        repairMutex.withLock {
            val now = System.currentTimeMillis()
            val missing = libraryManga().filter { coverState(it) == CoverState.MISSING }
            forgetAttemptsExcept(missing.mapTo(HashSet()) { it.id })

            val due = missing.filter { manga ->
                MeowmiCoverSync.shouldAttempt(manual, attemptPrefs.getLong(attemptKey(manga.id), 0L), now)
            }
            val fixed = AtomicInteger(0)
            val semaphore = Semaphore(MAX_PARALLEL_SOURCES)

            coroutineScope {
                due.groupBy { it.source }
                    .values
                    .map { mangaInSource ->
                        async {
                            semaphore.withPermit {
                                // One title at a time per source, so a source is never flooded.
                                for (manga in mangaInSource) {
                                    ensureActive()
                                    val repaired = try {
                                        repairOne(manga)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        logcat(LogPriority.WARN, e) { "Cover repair failed for manga ${manga.id}" }
                                        false
                                    }
                                    if (repaired) {
                                        fixed.incrementAndGet()
                                        attemptPrefs.edit().remove(attemptKey(manga.id)).apply()
                                    } else {
                                        attemptPrefs.edit().putLong(attemptKey(manga.id), now).apply()
                                    }
                                }
                            }
                        }
                    }
                    .awaitAll()
            }

            RepairSummary(
                missing = missing.size,
                fixed = fixed.get(),
                skippedRecentlyTried = missing.size - due.size,
            ).also {
                logcat(LogPriority.INFO) { "Cover repair (manual=$manual): $it" }
            }
        }
    }

    /**
     * Uploads library covers that Drive does not have yet. Returns the number uploaded, or null when
     * nothing could be checked (signed out, library sync off, or Drive needs the user to reconnect).
     */
    suspend fun uploadCoversToDrive(): Int? = withContext(Dispatchers.IO) {
        if (!syncPreferences.isSignedIn || !syncPreferences.syncLibraryAndProgress) return@withContext null

        uploadMutex.withLock {
            val uploadedKey = uploadedSetKey(syncPreferences.accountEmail)
            val knownOnDrive = uploadPrefs.getStringSet(uploadedKey, emptySet()).orEmpty().toMutableSet()

            val files = LinkedHashMap<String, File>()
            for (manga in libraryManga()) {
                if (manga.source == LocalSource.ID) continue
                val file = uploadableCoverFile(manga) ?: continue
                files.putIfAbsent(MeowmiCoverSync.coverBlobFileName(manga.source, manga.url), file)
            }
            val candidates = files.map { (name, file) -> MeowmiCoverSync.UploadCandidate(name, file.length()) }
            if (MeowmiCoverSync.planUploads(candidates, knownOnDrive).isEmpty()) return@withLock 0

            val accessToken = when (val auth = authManager.authorizeDriveAppData(includeDriveFile = false)) {
                is DriveAuthResult.Authorized -> auth.accessToken
                else -> return@withLock null
            }
            val remoteNames = driveClient.listAppDataFileNames(accessToken, MeowmiCoverSync.COVER_BLOB_PREFIX)
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    logcat(LogPriority.WARN, e) { "Cover upload skipped: could not list Drive covers" }
                    return@withLock null
                }
            // Drive is the truth: forget names that are no longer there, remember the ones that are.
            knownOnDrive.clear()
            knownOnDrive.addAll(remoteNames)

            var uploaded = 0
            var failures = 0
            for (candidate in MeowmiCoverSync.planUploads(candidates, knownOnDrive)) {
                ensureActive()
                val bytes = runCatching { files.getValue(candidate.blobName).readBytes() }.getOrNull() ?: continue
                if (bytes.isEmpty() || bytes.size > MeowmiCoverSync.MAX_COVER_BLOB_BYTES) continue
                val result = driveClient.createAppDataFile(
                    accessToken = accessToken,
                    fileName = candidate.blobName,
                    mimeType = MeowmiCoverSync.COVER_BLOB_MIME_TYPE,
                    bytes = bytes,
                )
                when (result) {
                    is DriveUploadResult.Success -> {
                        knownOnDrive.add(candidate.blobName)
                        uploaded++
                    }
                    DriveUploadResult.Unauthorized -> break
                    DriveUploadResult.PreconditionFailed -> Unit
                    is DriveUploadResult.HttpError -> {
                        logcat(LogPriority.WARN) { "Cover upload failed (HTTP ${result.code})" }
                        if (++failures >= MAX_UPLOAD_FAILURES) break
                    }
                }
            }
            uploadPrefs.edit().putStringSet(uploadedKey, knownOnDrive).apply()
            logcat(LogPriority.INFO) { "Cover upload: uploaded=$uploaded, onDrive=${knownOnDrive.size}" }
            uploaded
        }
    }

    private suspend fun libraryManga(): List<Manga> {
        return getLibraryManga.await().map { it.manga }.distinctBy { it.id }
    }

    private fun coverState(manga: Manga): CoverState {
        val hasCustomCover = coverCache.hasCustomCover(manga.id)
        val header = if (hasCustomCover) null else coverCache.getCoverFile(manga.thumbnailUrl)?.let(::readHeader)
        return MeowmiCoverSync.classify(
            hasCustomCover = hasCustomCover,
            thumbnailUrl = manga.thumbnailUrl,
            cachedHeader = header,
            coverIsOnThisDevice = manga.source == LocalSource.ID || isExistingDeviceCover(manga.thumbnailUrl),
        )
    }

    /** True when a non-web cover address is a real file or media item on this phone. */
    private fun isExistingDeviceCover(url: String?): Boolean {
        val address = url?.trim().orEmpty()
        return when {
            address.startsWith("content://", ignoreCase = true) -> true
            address.startsWith("file://", ignoreCase = true) -> File(address.substring("file://".length)).isFile
            address.startsWith("/") -> File(address).isFile
            else -> false
        }
    }

    private fun uploadableCoverFile(manga: Manga): File? {
        val file = if (coverCache.hasCustomCover(manga.id)) {
            coverCache.getCustomCoverFile(manga.id)
        } else {
            coverCache.getCoverFile(manga.thumbnailUrl)
        } ?: return null
        val header = readHeader(file) ?: return null
        return file.takeIf { MeowmiCoverSync.sniffImageExtension(header) != null }
    }

    private suspend fun repairOne(manga: Manga): Boolean {
        val source = sourceManager.get(manga.source)
        val httpSource = source as? HttpSource

        // 1. The saved address may simply have failed last time.
        if (downloadCover(manga.thumbnailUrl, httpSource)) {
            updateManga.awaitUpdateCoverLastModified(manga.id)
            return true
        }

        // 2. Ask the source again. A changed address is stored and the old cover file is cleared.
        if (source == null) return false
        updateMangaFromRemote(source = source, manga = manga, fetchDetails = true)
        val refreshed = mangaRepository.getMangaById(manga.id)
        if (coverState(refreshed) == CoverState.USABLE) return true
        if (refreshed.thumbnailUrl == manga.thumbnailUrl) return false
        if (downloadCover(refreshed.thumbnailUrl, httpSource)) {
            updateManga.awaitUpdateCoverLastModified(manga.id)
            return true
        }
        return false
    }

    private suspend fun downloadCover(url: String?, source: HttpSource?): Boolean {
        if (url.isNullOrBlank() || !MeowmiCoverSync.isRemoteUrl(url.trim())) return false
        val target = coverCache.getCoverFile(url) ?: return false
        val request = try {
            Request.Builder().apply {
                url(url)
                runCatching { source?.headers }.getOrNull()?.let { headers(it) }
                cacheControl(CACHE_CONTROL_NO_STORE)
            }.build()
        } catch (_: IllegalArgumentException) {
            return false
        }
        val client = runCatching { source?.client }.getOrNull() ?: networkHelper.client
        val response = try {
            client.newCall(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }

        return response.use {
            if (!it.isSuccessful) return@use false
            val declaredLength = it.body.contentLength()
            if (declaredLength > MAX_DOWNLOAD_BYTES) return@use false

            target.parentFile?.mkdirs()
            val partial = File(target.parentFile, "${target.name}.part")
            try {
                partial.sink().buffer().use { output -> output.writeAll(it.body.source()) }
                val header = readHeader(partial)
                if (header == null || MeowmiCoverSync.sniffImageExtension(header) == null) return@use false
                if (target.exists()) target.delete()
                if (!partial.renameTo(target)) {
                    partial.copyTo(target, overwrite = true)
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                partial.delete()
            }
        }
    }

    /** First bytes of [file], or null when it is absent, empty or unreadable. */
    private fun readHeader(file: File): ByteArray? {
        return try {
            if (!file.isFile || file.length() == 0L) return null
            file.inputStream().use { input ->
                val buffer = ByteArray(MeowmiCoverSync.SNIFF_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                buffer.copyOf(total)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun forgetAttemptsExcept(stillMissingIds: Set<Long>) {
        val stale = attemptPrefs.all.keys.filter { key ->
            key.startsWith(ATTEMPT_KEY_PREFIX) &&
                key.removePrefix(ATTEMPT_KEY_PREFIX).toLongOrNull() !in stillMissingIds
        }
        if (stale.isEmpty()) return
        val editor = attemptPrefs.edit()
        stale.forEach { editor.remove(it) }
        editor.apply()
    }

    private fun attemptKey(mangaId: Long): String = "$ATTEMPT_KEY_PREFIX$mangaId"

    /** One list per Google account, so switching accounts uploads the covers again. */
    private fun uploadedSetKey(accountEmail: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(accountEmail.orEmpty().trim().lowercase().toByteArray(Charsets.UTF_8))
        return UPLOADED_KEY_PREFIX + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val ATTEMPT_PREFS_NAME = "meowmi_cover_repair"
        const val ATTEMPT_KEY_PREFIX = "attempt_"
        const val UPLOAD_PREFS_NAME = "meowmi_cover_upload"
        const val UPLOADED_KEY_PREFIX = "uploaded_"
        const val MAX_PARALLEL_SOURCES = 3
        const val MAX_UPLOAD_FAILURES = 3
        const val MAX_DOWNLOAD_BYTES = 16L * 1024L * 1024L

        val CACHE_CONTROL_NO_STORE: CacheControl = CacheControl.Builder().noStore().build()
    }
}
