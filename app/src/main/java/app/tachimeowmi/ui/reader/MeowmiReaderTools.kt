package app.tachimeowmi.ui.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.EpubPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal data class ReaderPosition(
    val chapterId: Long,
    val page: Int,
    val pageCount: Int,
    val fraction: Float = 0f,
) {
    fun matches(id: Long, count: Int): Boolean =
        chapterId == id && pageCount == count && page in 0 until count && fraction in 0f..1f
}

private val previewDispatcher = Dispatchers.IO.limitedParallelism(2)

// Called from a visible grid cell on Main. Only these loaders vend fresh, local input streams
// when Ready. Never call loadPage, probe an extension URL or open an unknown stream factory.
internal suspend fun ReaderPage.localPreview(): Bitmap? {
    if (status != Page.State.Ready) return null
    val owner = chapter
    when (owner.pageLoader) {
        is HttpPageLoader,
        is DownloadPageLoader,
        is DirectoryPageLoader,
        is ArchivePageLoader,
        is EpubPageLoader,
        -> Unit
        else -> return null
    }
    val open = stream ?: return null
    // Keep memory-mapped archives alive until the decoder and both streams have closed.
    owner.ref()
    return try {
        withContext(previewDispatcher) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open().use { BitmapFactory.decodeStream(it, null, options) }
            ensureActive()
            options.inSampleSize = MeowmiReaderTools.sampleSize(options.outWidth, options.outHeight)
                ?: return@withContext null
            options.inJustDecodeBounds = false
            options.inPreferredConfig = Bitmap.Config.RGB_565
            open().use { BitmapFactory.decodeStream(it, null, options) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // An evicted cache entry or unreadable image still has a selectable page number.
        null
    } catch (_: OutOfMemoryError) {
        null
    } finally {
        owner.unref()
    }
}

internal object MeowmiReaderTools {
    val sleepMinutes = listOf(0, 15, 30, 60)

    fun initialPage(saved: Int, requested: Int, count: Int): Int =
        saved.takeIf { it in 0 until count } ?: requested.coerceIn(0, (count - 1).coerceAtLeast(0))

    fun endVisible(bottom: Int, viewportHeight: Int): Boolean = bottom in 1..viewportHeight

    fun sleepDeadline(minutes: Int, now: Long): Long? =
        if (minutes in sleepMinutes && minutes > 0) now + minutes * 60_000L else null

    fun minutesLeft(deadline: Long, now: Long): Int =
        ((deadline - now).coerceAtLeast(0L) + 59_999L).div(60_000L).toInt()

    // Only the image intersecting the top edge has a meaningful within-page offset.
    fun imageFraction(top: Int, height: Int): Float? {
        if (height <= 0 || top > 0 || top <= -height) return null
        return (-top).toFloat() / height
    }

    fun imageOffset(fraction: Float, height: Int): Int? {
        if (height <= 0 || fraction !in 0f..1f) return null
        return -(fraction * height).roundToInt().coerceAtMost(height - 1)
    }

    // Bound both dimensions, even for a very tall single-image chapter.
    fun sampleSize(width: Int, height: Int): Int? {
        if (width <= 0 || height <= 0) return null
        var sample = 1
        while (maxOf(width, height) / sample > 384) sample *= 2
        return sample
    }
}
