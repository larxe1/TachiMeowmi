package app.tachimeowmi.ui.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class MeowmiReaderToolsTest {

    @Test
    fun `process restoration uses a valid saved page before the normal requested page`() {
        MeowmiReaderTools.initialPage(7, 2, 10) shouldBe 7
        MeowmiReaderTools.initialPage(0, 2, 10) shouldBe 0
        MeowmiReaderTools.initialPage(10, 2, 10) shouldBe 2
        MeowmiReaderTools.initialPage(-1, 13, 10) shouldBe 9
        MeowmiReaderTools.initialPage(-1, -1, 10) shouldBe 0
    }

    @Test
    fun `jumping to a tall final strip is not completion until its end enters the viewport`() {
        MeowmiReaderTools.endVisible(12000, 1920) shouldBe false
        MeowmiReaderTools.endVisible(1921, 1920) shouldBe false
        MeowmiReaderTools.endVisible(1920, 1920) shouldBe true
        MeowmiReaderTools.endVisible(600, 1920) shouldBe true
        MeowmiReaderTools.endVisible(0, 1920) shouldBe false
        MeowmiReaderTools.endVisible(100, 0) shouldBe false
    }

    @Test
    fun `timer uses elapsed time and rounds up until expiry`() {
        val now = 1_234L
        MeowmiReaderTools.sleepMinutes shouldBe listOf(0, 15, 30, 60)
        for (minutes in listOf(15, 30, 60)) {
            val deadline = requireNotNull(MeowmiReaderTools.sleepDeadline(minutes, now))
            deadline shouldBe now + minutes * 60_000L
            MeowmiReaderTools.minutesLeft(deadline, now) shouldBe minutes
            MeowmiReaderTools.minutesLeft(deadline, now + 60_000L) shouldBe minutes - 1
            MeowmiReaderTools.minutesLeft(deadline, deadline - 1) shouldBe 1
            MeowmiReaderTools.minutesLeft(deadline, deadline) shouldBe 0
            MeowmiReaderTools.minutesLeft(deadline, deadline + 90_000L) shouldBe 0
        }
        for (minutes in listOf(-1, 0, 20, Int.MAX_VALUE)) {
            MeowmiReaderTools.sleepDeadline(minutes, now) shouldBe null
        }
    }

    @Test
    fun `return is invalid outside the original chapter and page range`() {
        val position = ReaderPosition(9L, 0, 12, 0.65f)
        position.matches(9L, 12) shouldBe true
        position.matches(10L, 12) shouldBe false
        position.matches(9L, 13) shouldBe false
        position.copy(page = -1).matches(9L, 12) shouldBe false
        position.copy(page = 12).matches(9L, 12) shouldBe false
        position.copy(fraction = Float.NaN).matches(9L, 12) shouldBe false
    }

    @Test
    fun `fraction survives a viewport resize and stays inside the image`() {
        val fraction = requireNotNull(MeowmiReaderTools.imageFraction(-3000, 12000))
        fraction shouldBe 0.25f
        MeowmiReaderTools.imageOffset(fraction, 8000) shouldBe -2000
        MeowmiReaderTools.imageOffset(1f, 8000) shouldBe -7999
        MeowmiReaderTools.imageOffset(0f, 8000) shouldBe 0
    }

    @Test
    fun `unmeasured and offscreen pages cannot replace a real offset`() {
        MeowmiReaderTools.imageFraction(0, 0) shouldBe null
        MeowmiReaderTools.imageFraction(1, 100) shouldBe null
        MeowmiReaderTools.imageFraction(-100, 100) shouldBe null
        MeowmiReaderTools.imageOffset(0.5f, 0) shouldBe null
        MeowmiReaderTools.imageOffset(Float.NaN, 100) shouldBe null
        MeowmiReaderTools.imageOffset(-0.1f, 100) shouldBe null
        MeowmiReaderTools.imageOffset(1.1f, 100) shouldBe null
    }

    @Test
    fun `preview rejects malformed dimensions and bounds tall strips`() {
        MeowmiReaderTools.sampleSize(0, 1200) shouldBe null
        MeowmiReaderTools.sampleSize(100, -1) shouldBe null
        MeowmiReaderTools.sampleSize(320, 384) shouldBe 1
        MeowmiReaderTools.sampleSize(1200, 32000) shouldBe 128
        MeowmiReaderTools.sampleSize(32000, 1200) shouldBe 128
    }

    @Test
    fun `unloaded and unknown one shot factories are never opened by the picker`() = runTest {
        var opened = 0
        val page = ReaderPage(0) {
            opened++
            error("one shot")
        }
        page.chapter = ReaderChapter(Chapter.create()).apply {
            pageLoader = object : PageLoader() {
                override var isLocal = true
                override suspend fun getPages() = listOf(page)
            }
        }
        page.localPreview() shouldBe null
        page.status = Page.State.Ready
        page.localPreview() shouldBe null
        opened shouldBe 0
    }

    @Test
    fun `reader back opens manga screen only when launched outside manga screen with valid id`() {
        ReaderActivity.resolveReaderBackTarget(fromMangaScreen = true, mangaId = 42L) shouldBe
            ReaderActivity.ReaderBackTarget.Finish
        ReaderActivity.resolveReaderBackTarget(fromMangaScreen = false, mangaId = 42L) shouldBe
            ReaderActivity.ReaderBackTarget.OpenManga(42L)
        ReaderActivity.resolveReaderBackTarget(fromMangaScreen = false, mangaId = null) shouldBe
            ReaderActivity.ReaderBackTarget.Finish
        ReaderActivity.resolveReaderBackTarget(fromMangaScreen = false, mangaId = 0L) shouldBe
            ReaderActivity.ReaderBackTarget.Finish
        ReaderActivity.resolveReaderBackTarget(fromMangaScreen = false, mangaId = -5L) shouldBe
            ReaderActivity.ReaderBackTarget.Finish
    }
}
