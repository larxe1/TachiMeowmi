package app.tachimeowmi.sync

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiChapterOrderTest {

    // Regression: the desktop engine's numbering (1 = first chapter) was written over the phone's
    // (0 = latest chapter), so one title listed Chapter 1, Chapter 51, "Missing 48 chapters", Chapter 2...
    @Test
    fun `a chapter the phone already has keeps the phone's own position`() {
        MeowmiChapterOrder.orderForExistingChapter(ownOrder = 51L, syncedOrder = 1L) shouldBe 51L
        MeowmiChapterOrder.orderForExistingChapter(ownOrder = 0L, syncedOrder = 52L) shouldBe 0L
        MeowmiChapterOrder.orderForExistingChapter(ownOrder = 7L, syncedOrder = 0L) shouldBe 7L
    }

    @Test
    fun `two chapters sharing a position mark a scrambled title`() {
        // Chapter 1..4 carrying 1..4 from the desktop, chapter 51..48 carrying 1..4 from the phone.
        MeowmiChapterOrder.isScrambled(listOf(1L, 1L, 2L, 2L, 3L, 3L, 4L, 4L)) shouldBe true
        MeowmiChapterOrder.isScrambled(listOf(0L, 1L, 2L, 2L)) shouldBe true
    }

    @Test
    fun `a clean list is not scrambled`() {
        MeowmiChapterOrder.isScrambled((0L..51L).toList()) shouldBe false
        MeowmiChapterOrder.isScrambled(listOf(0L, 2L, 5L)) shouldBe false
        MeowmiChapterOrder.isScrambled(listOf(0L)) shouldBe false
        MeowmiChapterOrder.isScrambled(emptyList()) shouldBe false
    }
}
