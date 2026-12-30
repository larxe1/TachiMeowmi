package app.tachimeowmi.chapters

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class DecimalChapterFilterTest {

    @Test
    fun `whole numeric chapters are not decimal`() {
        DecimalChapterFilter.isDecimalChapter(1.0) shouldBe false
        DecimalChapterFilter.isDecimalChapter(2.0) shouldBe false
        DecimalChapterFilter.isDecimalChapter(0.0) shouldBe false
    }

    @Test
    fun `fractional numeric chapters are decimal`() {
        DecimalChapterFilter.isDecimalChapter(1.1) shouldBe true
        DecimalChapterFilter.isDecimalChapter(1.5) shouldBe true
        DecimalChapterFilter.isDecimalChapter(2.9) shouldBe true
        DecimalChapterFilter.isDecimalChapter(0.5) shouldBe true
    }

    @Test
    fun `negative chapter number falls back to chapter name`() {
        DecimalChapterFilter.isDecimalChapter(-1.0, "Chapter 1.2") shouldBe true
        DecimalChapterFilter.isDecimalChapter(-1.0, "Ch. 2.5") shouldBe true
        DecimalChapterFilter.isDecimalChapter(-1.0, "Ep. 3.1") shouldBe true
        DecimalChapterFilter.isDecimalChapter(-1.0, "Chapter 2") shouldBe false
        DecimalChapterFilter.isDecimalChapter(-1.0, "Vol. 1.5 Extra") shouldBe false
        DecimalChapterFilter.isDecimalChapter(-1.0, "Prologue") shouldBe false
    }
}
