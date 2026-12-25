package app.tachimeowmi.data

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.chapter.model.Chapter

@Execution(ExecutionMode.CONCURRENT)
class MeowmiMultiSourceMergeTest {

    private fun chapter(
        id: Long,
        mangaId: Long,
        number: Double,
        name: String = "Chapter $number",
        sourceOrder: Long = 0L,
    ): Chapter {
        return Chapter.create().copy(
            id = id,
            mangaId = mangaId,
            chapterNumber = number,
            name = name,
            url = "/m/$mangaId/c/$id",
            sourceOrder = sourceOrder,
        )
    }

    @Test
    fun `merges matching chapter numbers and prefers priority #1 when none downloaded`() {
        val links = listOf(
            WorkSourceLink(workId = 1L, mangaId = 100L, sourceId = 10L, priority = 0),
            WorkSourceLink(workId = 1L, mangaId = 200L, sourceId = 20L, priority = 1),
        )
        val chPrimary = chapter(id = 1L, mangaId = 100L, number = 12.0, name = "Ch. 12 Primary")
        val chBackup = chapter(id = 2L, mangaId = 200L, number = 12.0, name = "Ch. 12 Backup")

        val merged = MeowmiMultiSourceRepository.mergeChapters(
            orderedLinks = links,
            chaptersByMangaId = mapOf(
                100L to listOf(chPrimary),
                200L to listOf(chBackup),
            ),
        )

        merged shouldHaveSize 1
        val item = merged.single()
        item.chapterNumber shouldBe 12.0
        item.displayChapter shouldBe chPrimary
        item.activeMangaId shouldBe 100L
        item.activeSourceId shouldBe 10L
        item.isDownloadedAnywhere shouldBe false
        item.downloadedChapterId shouldBe null
        item.variants.map { it.sourceId } shouldContainExactly listOf(10L, 20L)
    }

    @Test
    fun `downloaded variant on backup source #2 wins over undownloaded primary #1`() {
        val links = listOf(
            WorkSourceLink(workId = 1L, mangaId = 100L, sourceId = 10L, priority = 0),
            WorkSourceLink(workId = 1L, mangaId = 200L, sourceId = 20L, priority = 1),
        )
        val chPrimary = chapter(id = 1L, mangaId = 100L, number = 12.0, name = "Ch. 12 Primary")
        val chBackup = chapter(id = 2L, mangaId = 200L, number = 12.0, name = "Ch. 12 Backup")

        val merged = MeowmiMultiSourceRepository.mergeChapters(
            orderedLinks = links,
            chaptersByMangaId = mapOf(
                100L to listOf(chPrimary),
                200L to listOf(chBackup),
            ),
            downloadedChapterIdsByMangaId = mapOf(
                200L to setOf(2L),
            ),
        )

        merged shouldHaveSize 1
        val item = merged.single()
        item.displayChapter shouldBe chBackup
        item.activeMangaId shouldBe 200L
        item.activeSourceId shouldBe 20L
        item.isDownloadedAnywhere shouldBe true
        item.downloadedMangaId shouldBe 200L
        item.downloadedChapterId shouldBe 2L
        item.downloadedSourceId shouldBe 20L
        item.variants.map { it.sourceId } shouldContainExactly listOf(10L, 20L)
    }

    @Test
    fun `preserves decimal and split chapters 12_5, 12_1, 12_2 as distinct entries`() {
        val links = listOf(
            WorkSourceLink(workId = 1L, mangaId = 100L, sourceId = 10L, priority = 0),
            WorkSourceLink(workId = 1L, mangaId = 200L, sourceId = 20L, priority = 1),
        )
        val primaryChapters = listOf(
            chapter(id = 1L, mangaId = 100L, number = 12.0),
            chapter(id = 2L, mangaId = 100L, number = 12.1),
            chapter(id = 3L, mangaId = 100L, number = 12.2),
        )
        val backupChapters = listOf(
            chapter(id = 4L, mangaId = 200L, number = 12.0),
            chapter(id = 5L, mangaId = 200L, number = 12.5),
        )

        val merged = MeowmiMultiSourceRepository.mergeChapters(
            orderedLinks = links,
            chaptersByMangaId = mapOf(
                100L to primaryChapters,
                200L to backupChapters,
            ),
        )

        merged.map { it.chapterNumber } shouldContainExactly listOf(12.5, 12.2, 12.1, 12.0)
        merged.first { it.chapterNumber == 12.5 }.activeSourceId shouldBe 20L
        merged.first { it.chapterNumber == 12.2 }.activeSourceId shouldBe 10L
        merged.first { it.chapterNumber == 12.1 }.activeSourceId shouldBe 10L
        merged.first { it.chapterNumber == 12.0 }.variants shouldHaveSize 2
    }

    @Test
    fun `preserves unrecognized negative chapter numbers from each source without collapsing`() {
        val links = listOf(
            WorkSourceLink(workId = 1L, mangaId = 100L, sourceId = 10L, priority = 0),
            WorkSourceLink(workId = 1L, mangaId = 200L, sourceId = 20L, priority = 1),
        )
        val extraPrimary = chapter(id = 10L, mangaId = 100L, number = -1.0, name = "Omake A", sourceOrder = 1L)
        val extraBackup = chapter(id = 20L, mangaId = 200L, number = -1.0, name = "Special B", sourceOrder = 1L)

        val merged = MeowmiMultiSourceRepository.mergeChapters(
            orderedLinks = links,
            chaptersByMangaId = mapOf(
                100L to listOf(extraPrimary),
                200L to listOf(extraBackup),
            ),
            downloadedChapterIdsByMangaId = mapOf(200L to setOf(20L)),
        )

        merged shouldHaveSize 2
        merged[0].activeSourceId shouldBe 10L
        merged[0].displayChapter shouldBe extraPrimary
        merged[0].isDownloadedAnywhere shouldBe false

        merged[1].activeSourceId shouldBe 20L
        merged[1].displayChapter shouldBe extraBackup
        merged[1].isDownloadedAnywhere shouldBe true
        merged[1].downloadedChapterId shouldBe 20L
    }

    @Test
    fun `when multiple variants are downloaded, highest-priority downloaded variant wins`() {
        val links = listOf(
            WorkSourceLink(workId = 1L, mangaId = 100L, sourceId = 10L, priority = 0),
            WorkSourceLink(workId = 1L, mangaId = 200L, sourceId = 20L, priority = 1),
        )
        val chPrimary = chapter(id = 1L, mangaId = 100L, number = 5.0)
        val chBackup = chapter(id = 2L, mangaId = 200L, number = 5.0)

        val merged = MeowmiMultiSourceRepository.mergeChapters(
            orderedLinks = links,
            chaptersByMangaId = mapOf(
                100L to listOf(chPrimary),
                200L to listOf(chBackup),
            ),
            downloadedChapterIdsByMangaId = mapOf(
                100L to setOf(1L),
                200L to setOf(2L),
            ),
        )

        merged shouldHaveSize 1
        merged.single().activeSourceId shouldBe 10L
        merged.single().downloadedChapterId shouldBe 1L
    }
}
