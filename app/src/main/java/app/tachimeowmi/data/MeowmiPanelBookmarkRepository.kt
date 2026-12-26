package app.tachimeowmi.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * Manages permanent app-private panel bookmark snapshots stored under `filesDir/panel_bookmarks`
 * and synchronized with `meowmi_meta.db`.
 */
@Inject
@SingleIn(AppScope::class)
class MeowmiPanelBookmarkRepository(
    private val database: MeowmiMetaDatabase,
    private val context: Context,
) {
    private val _bookmarksFlow = MutableStateFlow(database.getAllPanelBookmarks())
    val bookmarksFlow: StateFlow<List<PanelBookmarkRecord>> = _bookmarksFlow.asStateFlow()

    fun getForManga(mangaId: Long): List<PanelBookmarkRecord> {
        return database.getPanelBookmarks(mangaId)
    }

    fun getAll(): List<PanelBookmarkRecord> {
        return database.getAllPanelBookmarks()
    }

    suspend fun savePanelSnapshot(
        mangaId: Long,
        mangaTitle: String,
        chapterId: Long,
        chapterTitle: String,
        pageIndex: Int,
        streamProvider: () -> InputStream,
        note: String? = null,
    ): PanelBookmarkRecord = withContext(Dispatchers.IO) {
        val rawBytes = streamProvider().use { it.readBytes() }
        require(rawBytes.isNotEmpty()) { "Panel image stream was empty" }

        val createdAt = System.currentTimeMillis()
        val snapshotDir = snapshotDirectory()
        val snapshotFile = writeSnapshotFile(
            snapshotDir = snapshotDir,
            mangaId = mangaId,
            chapterId = chapterId,
            pageIndex = pageIndex,
            createdAt = createdAt,
            rawBytes = rawBytes,
        )

        val bookmarkId = try {
            database.insertPanelBookmark(
                mangaId = mangaId,
                chapterId = chapterId,
                pageIndex = pageIndex,
                note = note,
                createdAt = createdAt,
                snapshotPath = snapshotFile.absolutePath,
                mangaTitle = mangaTitle,
                chapterTitle = chapterTitle,
            )
        } catch (e: Throwable) {
            runCatching { snapshotFile.delete() }
            throw e
        }

        val record = PanelBookmarkRecord(
            bookmarkId = bookmarkId,
            mangaId = mangaId,
            chapterId = chapterId,
            pageIndex = pageIndex,
            note = note,
            createdAt = createdAt,
            snapshotPath = snapshotFile.absolutePath,
            mangaTitle = mangaTitle,
            chapterTitle = chapterTitle,
        )
        _bookmarksFlow.value = database.getAllPanelBookmarks()
        record
    }

    suspend fun deleteBookmark(bookmarkId: Long) = withContext(Dispatchers.IO) {
        val existing = database.getAllPanelBookmarks().firstOrNull { it.bookmarkId == bookmarkId }
            ?: _bookmarksFlow.value.firstOrNull { it.bookmarkId == bookmarkId }
        val path = existing?.snapshotPath
        if (!path.isNullOrBlank()) {
            deleteSnapshotFileSafely(path)
        }
        database.deletePanelBookmark(bookmarkId)
        _bookmarksFlow.value = database.getAllPanelBookmarks()
    }

    private fun snapshotDirectory(): File {
        val dir = File(context.filesDir, SNAPSHOT_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun writeSnapshotFile(
        snapshotDir: File,
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        createdAt: Long,
        rawBytes: ByteArray,
    ): File {
        val baseName = "panel_${mangaId}_${chapterId}_${pageIndex}_${createdAt}"
        val decoded = decodeSampledBitmap(rawBytes)
        if (decoded != null) {
            val targetFile = File(snapshotDir, "$baseName.jpg")
            val tempFile = File(snapshotDir, "$baseName.tmp")
            var scaled: Bitmap? = null
            try {
                scaled = if (decoded.width > MAX_SNAPSHOT_WIDTH_PX) {
                    val ratio = MAX_SNAPSHOT_WIDTH_PX.toFloat() / decoded.width.toFloat()
                    val targetHeight = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(decoded, MAX_SNAPSHOT_WIDTH_PX, targetHeight, true)
                } else {
                    decoded
                }
                FileOutputStream(tempFile).use { output ->
                    check(scaled.compress(Bitmap.CompressFormat.JPEG, SNAPSHOT_JPEG_QUALITY, output)) {
                        "Failed to compress panel snapshot"
                    }
                    output.flush()
                }
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                return targetFile
            } catch (_: Throwable) {
                runCatching { tempFile.delete() }
                runCatching { targetFile.delete() }
                // Fall back to writing original bytes below.
            } finally {
                if (scaled != null && scaled !== decoded) {
                    scaled.recycle()
                }
                decoded.recycle()
            }
        }

        val extension = detectImageExtension(rawBytes)
        val fallbackFile = File(snapshotDir, "$baseName.$extension")
        val tempFile = File(snapshotDir, "$baseName.tmp")
        try {
            FileOutputStream(tempFile).use { output ->
                output.write(rawBytes)
                output.flush()
            }
            if (!tempFile.renameTo(fallbackFile)) {
                tempFile.copyTo(fallbackFile, overwrite = true)
                tempFile.delete()
            }
            return fallbackFile
        } catch (e: Throwable) {
            runCatching { tempFile.delete() }
            runCatching { fallbackFile.delete() }
            throw e
        }
    }

    private fun decodeSampledBitmap(rawBytes: ByteArray): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, MAX_SNAPSHOT_WIDTH_PX)
            }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, options)
        }.getOrNull()
    }

    private fun calculateInSampleSize(width: Int, maxWidth: Int): Int {
        if (width <= maxWidth || maxWidth <= 0) return 1
        var sampleSize = 1
        var halfWidth = width / 2
        while (halfWidth >= maxWidth) {
            sampleSize *= 2
            halfWidth /= 2
        }
        return sampleSize
    }

    private fun detectImageExtension(bytes: ByteArray): String {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) {
            return "png"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte()
        ) {
            return "gif"
        }
        return "jpg"
    }

    private fun deleteSnapshotFileSafely(path: String) {
        runCatching {
            val baseDir = File(context.filesDir, SNAPSHOT_DIR_NAME).canonicalPath + File.separator
            val file = File(path)
            if (file.canonicalPath.startsWith(baseDir) && file.exists()) {
                file.delete()
            }
        }
    }

    companion object {
        const val SNAPSHOT_DIR_NAME = "panel_bookmarks"
        const val MAX_SNAPSHOT_WIDTH_PX = 1200
        const val SNAPSHOT_JPEG_QUALITY = 88
    }
}
