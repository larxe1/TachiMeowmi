package app.tachimeowmi.ui.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class ReaderVisionTest {

    private fun profile(value: Int): PageProfile {
        val pixels = IntArray(64 * 64) { i ->
            // Vary both the average tone of each fingerprint cell and the detail within it.
            val x = i % 64
            val y = i / 64
            val gray = value + ((x / 4 + y / 4) % 2) * 64 + ((x + y) % 2) * 40
            (0xff shl 24) or (0x010101 * gray)
        }
        return PageAnalysis.analyze(pixels, 64, 64).also { checkNotNull(it.fingerprint) }
    }

    @Test
    fun `return is offered only at the landing page so later credits can still be skipped`() {
        val origin = ReaderPosition(2, 0, 7, 0.25f)
        val action = VisionReturn(2, 1, origin)
        action.originAt(2, 1) shouldBe origin
        action.originAt(2, 6) shouldBe null
        action.originAt(3, 1) shouldBe null
        val nextChapter = VisionReturn(3, 0, ReaderPosition(2, 6, 7))
        nextChapter.originAt(3, 0) shouldBe ReaderPosition(2, 6, 7)
        nextChapter.originAt(3, 1) shouldBe null
    }

    @Test
    fun `recap skips only the matching ordered prefix and never jumps over a missing frame`() {
        val previous = BoundaryPages(9)
        val current = BoundaryPages(6)
        previous.profiles[6] = profile(0)
        previous.profiles[7] = profile(70)
        previous.profiles[8] = profile(140)
        current.profiles[0] = profile(70)
        current.profiles[1] = profile(140)
        current.profiles[2] = profile(0)
        val skip = BoundarySkip(2, 2, recap = true)
        ReaderVision.suggestSkip(current, previous, 0, 2, 3) shouldBe skip
        ReaderVision.suggestSkip(current, previous, 1, 2, 3) shouldBe skip
        ReaderVision.suggestSkip(current, previous, 2, 2, 3) shouldBe null
        previous.profiles.remove(7)
        ReaderVision.suggestSkip(current, previous, 0, 2, 3) shouldBe null
        previous.profiles[7] = profile(70)
        current.profiles.remove(1)
        ReaderVision.suggestSkip(current, previous, 0, 2, 3) shouldBe null
    }

    @Test
    fun `repeated title and credit pages require a real destination and the same edge`() {
        val previous = BoundaryPages(10)
        val current = BoundaryPages(7)
        previous.profiles[0] = profile(0)
        previous.profiles[9] = profile(140)
        current.profiles[0] = profile(0)
        current.profiles[3] = profile(140)
        current.profiles[6] = profile(140)
        ReaderVision.suggestSkip(current, previous, 0, 2, 3) shouldBe BoundarySkip(2, 1, false)
        ReaderVision.suggestSkip(current, previous, 3, 2, 3) shouldBe null
        ReaderVision.suggestSkip(current, previous, 6, 2, null) shouldBe null
        ReaderVision.suggestSkip(current, previous, 6, 2, 3) shouldBe BoundarySkip(3, 0, false)
        current.profiles[6] = profile(0)
        ReaderVision.suggestSkip(current, previous, 6, 2, 3) shouldBe null
        val single = BoundaryPages(1).apply { profiles[0] = profile(140) }
        ReaderVision.suggestSkip(single, previous, 0, 2, 3) shouldBe null
    }

    @Test
    fun `manual selections map back to the panel in either direction without leaving the page`() {
        val panel = PanelRect(0.5f, 0f, 1f, 0.5f)
        panel.select(1.5f, 0.5f, 0.5f, -1f) shouldBe PanelRect(0.75f, 0f, 1f, 0.25f)
        panel.select(0f, 0f, 1f, 1f) shouldBe panel
        panel.select(0f, 0f, 0.001f, 1f) shouldBe null
        panel.select(Float.NaN, 0f, 1f, 1f) shouldBe null
    }

    @Test
    fun `decode sample bounds image area as well as long edges without integer overflow`() {
        ReaderVision.sampleSize(0, 10) shouldBe null
        ReaderVision.sampleSize(10, -1) shouldBe null
        ReaderVision.sampleSize(1200, 2400) shouldBe 1
        ReaderVision.sampleSize(2000, 2000) shouldBe 2
        ReaderVision.sampleSize(1200, 32000) shouldBe 8
        ReaderVision.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE) shouldBe 2_097_152
    }

    @Test
    fun `adaptive speed stays bounded and slows down for dense frames`() {
        (ReaderVision.speed(0f) > ReaderVision.speed(1f)) shouldBe true
        ReaderVision.speed(-1f) shouldBe ReaderVision.speed(0f)
        ReaderVision.speed(2f) shouldBe ReaderVision.speed(1f)
    }

    @Test
    fun `cancelled OCR waits for native completion before granting the next client`() = runTest {
        val gate = LensTaskGate()
        lateinit var finish: (String?) -> Unit
        val first = async(start = CoroutineStart.UNDISPATCHED) { gate.read { finish = it } }
        first.cancelAndJoin()
        val abandoned = async(start = CoroutineStart.UNDISPATCHED) {
            gate.read { error("cancelled queued request must not start") }
        }
        abandoned.cancelAndJoin()
        var started = false
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            gate.read { done ->
                started = true
                done("new")
            }
        }
        started shouldBe false
        finish("stale")
        next.await() shouldBe "new"
        first.isCancelled shouldBe true
    }

    @Test
    fun `synchronous OCR client failure frees the permit`() = runTest {
        val gate = LensTaskGate()
        runCatching { gate.read { error("initialization failed") } }.isFailure shouldBe true
        gate.read { it("retry") } shouldBe "retry"
    }

    @Test
    fun `a queued page or unknown loader cannot supply lens pixels`() = runTest {
        var opened = false
        val page = ReaderPage(0) {
            opened = true
            error("untrusted stream")
        }
        page.visionBitmap() shouldBe null
        page.chapter = ReaderChapter(Chapter.create()).apply {
            pageLoader = object : PageLoader() {
                override var isLocal = true
                override suspend fun getPages() = listOf(page)
            }
        }
        page.status = Page.State.Ready
        page.visionBitmap() shouldBe null
        opened shouldBe false
    }
}
