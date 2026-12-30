package app.tachimeowmi.ui.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.graphics.scale
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.EpubPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal enum class VisionTool { Guided, Lens }

internal data class BoundarySkip(val chapterId: Long, val page: Int, val recap: Boolean)

internal data class VisionReturn(val destination: Long, val landingPage: Int, val origin: ReaderPosition) {
    fun originAt(chapterId: Long, page: Int): ReaderPosition? =
        origin.takeIf { chapterId == destination && page == landingPage }
}

internal class BoundaryPages(val count: Int) {
    val profiles = mutableMapOf<Int, PageProfile>()

    fun isEdge(index: Int) = index in 0 until count && (index < EDGE || index >= count - EDGE)

    // Missing pages break the run. Never compress a gap into an apparent match.
    fun edge(tail: Boolean): List<PageProfile> {
        val range = 0 until minOf(count, EDGE)
        val pages = range.map { profiles[if (tail) count - 1 - it else it] }.takeWhile { it != null }.filterNotNull()
        return if (tail) pages.reversed() else pages
    }

    companion object {
        const val EDGE = 3
    }
}

// One reader session only. Keep profiles, never bitmaps, streams or ReaderChapter references.
internal class ReaderVision {
    private val chapters = linkedMapOf<Long, BoundaryPages>()
    var adaptive by mutableStateOf(false)
    var returnTo by mutableStateOf<VisionReturn?>(null)

    private fun boundary(chapter: ReaderChapter): BoundaryPages? {
        val id = chapter.chapter.id
        val count = chapter.pages?.size ?: return chapters[id]
        val known = chapters[id]
        if (known?.count == count) return known
        if (chapters.size >= 4) chapters.remove(chapters.keys.first())
        return BoundaryPages(count).also { chapters[id] = it }
    }

    private suspend fun BoundaryPages.add(page: ReaderPage): PageProfile? {
        profiles[page.index]?.let { return it }
        val preview = page.localPreview() ?: return null
        val profile = withContext(Dispatchers.Default) { preview.profile(false) }
        if (isEdge(page.index)) profiles[page.index] = profile
        return profile
    }

    @Composable
    fun observe(
        viewer: ViewerChapters?,
        page: ReaderPage?,
        menuOpen: Boolean,
        webtoon: Boolean,
    ): Pair<PageProfile?, BoundarySkip?> {
        if (viewer == null || page == null) return null to null
        val status by page.statusFlow.collectAsState()
        var profile by remember(page) { mutableStateOf<PageProfile?>(null) }
        var skip by remember(page, viewer) { mutableStateOf<BoundarySkip?>(null) }
        val adaptiveEnabled = adaptive && webtoon
        LaunchedEffect(page, status, viewer, adaptiveEnabled, menuOpen) {
            val current = boundary(viewer.currChapter) ?: return@LaunchedEffect
            if (status != Page.State.Ready) {
                profile = null
                skip = null
                return@LaunchedEffect
            }
            val edge = current.isEdge(page.index)
            if (!edge && !adaptiveEnabled) return@LaunchedEffect
            if (profile == null) profile = current.add(page)
            if (!edge || !menuOpen || profile == null) return@LaunchedEffect

            val previousChapter = viewer.prevChapter ?: return@LaunchedEffect
            val previous = boundary(previousChapter) ?: return@LaunchedEffect
            // A previous chapter can already be recycled. In that case use only observed edges.
            val former = previousChapter.pages
            if (page.index < BoundaryPages.EDGE) {
                viewer.currChapter.pages?.take(BoundaryPages.EDGE)?.forEach { current.add(it) }
                former?.firstOrNull()?.let { previous.add(it) }
                former?.takeLast(BoundaryPages.EDGE)?.forEach { previous.add(it) }
            } else {
                former?.lastOrNull()?.let { previous.add(it) }
            }
            skip = suggestSkip(
                current,
                previous,
                page.index,
                viewer.currChapter.chapter.id,
                viewer.nextChapter?.chapter?.id,
            )
        }
        return profile.takeIf { adaptiveEnabled } to skip
    }

    companion object {
        fun suggestSkip(
            current: BoundaryPages,
            previous: BoundaryPages,
            index: Int,
            chapterId: Long,
            nextId: Long?,
        ): BoundarySkip? {
            if (!current.isEdge(index) || current.count < 2) return null
            val active = current.profiles[index] ?: return null
            val overlap = PageAnalysis.recapOverlap(previous.edge(tail = true), current.edge(tail = false))
            if (index < overlap && overlap < current.count) return BoundarySkip(chapterId, overlap, true)
            val other = when (index) {
                0 -> previous.profiles[0]
                current.count - 1 -> previous.profiles[previous.count - 1]
                else -> null
            } ?: return null
            if (!PageAnalysis.sameContent(active, other)) return null
            return if (index == 0) BoundarySkip(chapterId, 1, false) else nextId?.let { BoundarySkip(it, 0, false) }
        }

        fun speed(density: Float): Float = 1.12f - density.coerceIn(0f, 1f) * 0.44f

        fun sampleSize(width: Int, height: Int): Int? {
            if (width <= 0 || height <= 0) return null
            var sample = 1
            while (true) {
                val w = (width.toLong() + sample - 1) / sample
                val h = (height.toLong() + sample - 1) / sample
                if (maxOf(w, h) <= 4096 && w * h <= 3_200_000) return sample
                sample *= 2
            }
        }
    }
}

private val visionIO = Dispatchers.IO.limitedParallelism(1)

internal fun Bitmap.profile(rtl: Boolean): PageProfile {
    val ratio = minOf(192f / width, 512f / height, 1f)
    val w = (width * ratio).roundToInt().coerceAtLeast(32)
    val h = (height * ratio).roundToInt().coerceAtLeast(1)
    val small = scale(w, h, filter = true)
    val pixels = IntArray(w * h)
    small.getPixels(pixels, 0, w, 0, 0, w, h)
    return PageAnalysis.analyze(pixels, w, h, rtl)
}

// Main owns chapter references; only the decoder runs on IO. As in localPreview, the HTTP
// loader's Ready stream is an existing cache file. Do not trigger a load or query an extension.
internal suspend fun ReaderPage.visionBitmap(): Bitmap? {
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
    owner.ref()
    return try {
        withContext(visionIO) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open().use { BitmapFactory.decodeStream(it, null, options) }
            ensureActive()
            options.inSampleSize = ReaderVision.sampleSize(options.outWidth, options.outHeight)
                ?: return@withContext null
            options.inJustDecodeBounds = false
            open().use { BitmapFactory.decodeStream(it, null, options) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    } finally {
        owner.unref()
    }
}
