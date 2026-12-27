package app.tachimeowmi.ui.migration

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import mihon.domain.migration.models.MigrationFlag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.chapter.model.Chapter

@Execution(ExecutionMode.CONCURRENT)
class MeowmiMigratePreviewLogicTest {

    private fun chapter(
        id: Long,
        number: Double,
        sourceOrder: Long = 0L,
        name: String = "Chapter $number",
    ): Chapter {
        return Chapter.create().copy(
            id = id,
            mangaId = 42L,
            chapterNumber = number,
            sourceOrder = sourceOrder,
            name = name,
            url = "/c/$id",
        )
    }

    @Test
    fun `sortPreviewChapters orders recognized descending then unrecognized by sourceOrder`() {
        val chapters = listOf(
            chapter(id = 1L, number = 10.0, sourceOrder = 3L),
            chapter(id = 2L, number = -1.0, sourceOrder = 2L, name = "Special B"),
            chapter(id = 3L, number = 12.5, sourceOrder = 0L),
            chapter(id = 4L, number = 12.0, sourceOrder = 1L),
            chapter(id = 5L, number = -1.0, sourceOrder = 0L, name = "Special A"),
        )

        val sorted = sortPreviewChapters(chapters, descending = true)

        sorted.map { it.id } shouldContainExactly listOf(3L, 4L, 1L, 5L, 2L)
    }

    @Test
    fun `sortPreviewChapters orders recognized ascending then unrecognized reversed by sourceOrder`() {
        val chapters = listOf(
            chapter(id = 1L, number = 12.5, sourceOrder = 0L),
            chapter(id = 2L, number = -1.0, sourceOrder = 0L, name = "Extra Latest"),
            chapter(id = 3L, number = 1.0, sourceOrder = 3L),
            chapter(id = 4L, number = 12.0, sourceOrder = 1L),
            chapter(id = 5L, number = -1.0, sourceOrder = 2L, name = "Extra Oldest"),
        )

        val sorted = sortPreviewChapters(chapters, descending = false)

        sorted.map { it.id } shouldContainExactly listOf(3L, 4L, 1L, 5L, 2L)
    }

    @Test
    fun `sortPreviewChapters tie-breaks duplicate chapter numbers deterministically`() {
        val chapters = listOf(
            chapter(id = 20L, number = 5.0, sourceOrder = 2L),
            chapter(id = 10L, number = 5.0, sourceOrder = 1L),
            chapter(id = 30L, number = 5.0, sourceOrder = 1L),
        )

        sortPreviewChapters(chapters, descending = true).map { it.id } shouldContainExactly listOf(10L, 30L, 20L)
        sortPreviewChapters(chapters, descending = false).map { it.id } shouldContainExactly listOf(20L, 10L, 30L)
    }

    @Test
    fun `latestRecognizedChapterNumber returns highest recognized number including decimals and zero`() {
        latestRecognizedChapterNumber(emptyList()) shouldBe null

        val unrecognizedOnly = listOf(
            chapter(id = 1L, number = -1.0),
            chapter(id = 2L, number = -2.0),
        )
        latestRecognizedChapterNumber(unrecognizedOnly) shouldBe null

        val prologueOnly = listOf(
            chapter(id = 1L, number = 0.0),
            chapter(id = 2L, number = -1.0),
        )
        latestRecognizedChapterNumber(prologueOnly) shouldBe 0.0

        val mixed = listOf(
            chapter(id = 1L, number = 10.0),
            chapter(id = 2L, number = 10.5),
            chapter(id = 3L, number = -1.0),
            chapter(id = 4L, number = 9.0),
        )
        latestRecognizedChapterNumber(mixed) shouldBe 10.5
    }

    @Test
    fun `computeApplicableMigrationFlags always includes CHAPTER and CATEGORY and gates optional flags`() {
        computeApplicableMigrationFlags(
            hasCustomCover = false,
            hasNotes = false,
            hasDownloads = false,
        ) shouldContainExactly listOf(
            MigrationFlag.CHAPTER,
            MigrationFlag.CATEGORY,
        )

        computeApplicableMigrationFlags(
            hasCustomCover = true,
            hasNotes = false,
            hasDownloads = true,
        ) shouldContainExactly listOf(
            MigrationFlag.CHAPTER,
            MigrationFlag.CATEGORY,
            MigrationFlag.CUSTOM_COVER,
            MigrationFlag.REMOVE_DOWNLOAD,
        )

        computeApplicableMigrationFlags(
            hasCustomCover = true,
            hasNotes = true,
            hasDownloads = true,
        ) shouldContainExactly listOf(
            MigrationFlag.CHAPTER,
            MigrationFlag.CATEGORY,
            MigrationFlag.CUSTOM_COVER,
            MigrationFlag.NOTES,
            MigrationFlag.REMOVE_DOWNLOAD,
        )
    }
}
