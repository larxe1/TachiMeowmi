package app.tachimeowmi.widget

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.updates.model.UpdatesWithRelations
import tachiyomi.presentation.widget.UpdatesWidgetDisplayMode
import tachiyomi.presentation.widget.formatChapterCountLabel
import tachiyomi.presentation.widget.groupUpdatesForWidget
import kotlin.time.Instant

@Execution(ExecutionMode.CONCURRENT)
class UpdatesWidgetFormatterTest {

    @Test
    fun `display mode fromPrefValue handles valid values null and unknown fallback`() {
        UpdatesWidgetDisplayMode.fromPrefValue("manga_only") shouldBe UpdatesWidgetDisplayMode.MANGA_ONLY
        UpdatesWidgetDisplayMode.fromPrefValue("manga_and_chapters") shouldBe
            UpdatesWidgetDisplayMode.MANGA_AND_CHAPTERS
        UpdatesWidgetDisplayMode.fromPrefValue(null) shouldBe UpdatesWidgetDisplayMode.MANGA_AND_CHAPTERS
        UpdatesWidgetDisplayMode.fromPrefValue("unknown_mode") shouldBe UpdatesWidgetDisplayMode.MANGA_AND_CHAPTERS
        UpdatesWidgetDisplayMode.fromPrefValue("") shouldBe UpdatesWidgetDisplayMode.MANGA_AND_CHAPTERS
    }

    @Test
    fun `groupUpdatesForWidget returns empty list for empty input or non-positive maxSeries`() {
        groupUpdatesForWidget(emptyList()).shouldBeEmpty()
        groupUpdatesForWidget(
            updates = listOf(update(mangaId = 1L, chapterId = 1L, fetchMs = 1_000L)),
            maxSeries = 0,
        ).shouldBeEmpty()
    }

    @Test
    fun `groupUpdatesForWidget preserves recency order and groups chapters without duplicating series`() {
        val updates = listOf(
            update(mangaId = 10L, mangaTitle = "Series A", chapterId = 103L, chapterName = "Ch. 3", fetchMs = 5_000L),
            update(mangaId = 20L, mangaTitle = "Series B", chapterId = 201L, chapterName = "Ch. 1", fetchMs = 4_000L),
            update(mangaId = 10L, mangaTitle = "Series A", chapterId = 102L, chapterName = "Ch. 2", fetchMs = 3_000L),
            update(mangaId = 10L, mangaTitle = "Series A", chapterId = 101L, chapterName = "Ch. 1", fetchMs = 2_000L),
            update(mangaId = 30L, mangaTitle = "Series C", chapterId = 301L, chapterName = "Ch. 9", fetchMs = 1_000L),
        )

        val grouped = groupUpdatesForWidget(updates)

        grouped.map { it.mangaId } shouldContainExactly listOf(10L, 20L, 30L)
        grouped[0].mangaTitle shouldBe "Series A"
        grouped[0].chapterNames shouldContainExactly listOf("Ch. 3", "Ch. 2", "Ch. 1")
        grouped[0].totalUpdatedChapters shouldBe 3
        grouped[0].latestFetchEpochMs shouldBe 5_000L
        grouped[1].totalUpdatedChapters shouldBe 1
        grouped[1].latestFetchEpochMs shouldBe 4_000L
        grouped[2].chapterNames shouldContainExactly listOf("Ch. 9")
    }

    @Test
    fun `groupUpdatesForWidget caps series at 20 and chapters per series at 4 while tracking total count`() {
        val updates = buildList {
            for (chapter in 6 downTo 1) {
                add(
                    update(
                        mangaId = 1L,
                        mangaTitle = "Series 1",
                        chapterId = 100L + chapter,
                        chapterName = "Ch. $chapter",
                        fetchMs = 10_000L + chapter,
                    ),
                )
            }
            for (series in 2L..25L) {
                add(
                    update(
                        mangaId = series,
                        mangaTitle = "Series $series",
                        chapterId = series * 100L,
                        chapterName = "Ch. 1",
                        fetchMs = 5_000L - series,
                    ),
                )
            }
        }

        val grouped = groupUpdatesForWidget(updates)

        grouped shouldHaveSize 20
        grouped.first().mangaId shouldBe 1L
        grouped.first().chapterNames shouldContainExactly listOf("Ch. 6", "Ch. 5", "Ch. 4", "Ch. 3")
        grouped.first().totalUpdatedChapters shouldBe 6
        grouped.last().mangaId shouldBe 20L
    }

    @Test
    fun `groupUpdatesForWidget skips blank and duplicate chapter names and deduplicates chapterIds`() {
        val updates = listOf(
            update(mangaId = 7L, chapterId = 1L, chapterName = "  Ch. 5  ", fetchMs = 5_000L),
            update(mangaId = 7L, chapterId = 1L, chapterName = "Ch. 5", fetchMs = 5_000L),
            update(mangaId = 7L, chapterId = 2L, chapterName = "   ", fetchMs = 4_000L),
            update(mangaId = 7L, chapterId = 3L, chapterName = "", fetchMs = 3_000L),
            update(mangaId = 7L, chapterId = 4L, chapterName = "Ch. 5", fetchMs = 2_000L),
            update(mangaId = 7L, chapterId = 5L, chapterName = "Ch. 4", fetchMs = 1_000L),
        )

        val entry = groupUpdatesForWidget(updates).single()

        entry.chapterNames shouldContainExactly listOf("Ch. 5", "Ch. 4")
        entry.totalUpdatedChapters shouldBe 5
        entry.latestFetchEpochMs shouldBe 5_000L
    }

    @Test
    fun `formatChapterCountLabel formats singular and plural properly`() {
        formatChapterCountLabel(1) shouldBe "1 new chapter"
        formatChapterCountLabel(0) shouldBe "0 new chapters"
        formatChapterCountLabel(2) shouldBe "2 new chapters"
        formatChapterCountLabel(12) shouldBe "12 new chapters"
    }

    private fun update(
        mangaId: Long,
        mangaTitle: String = "Manga $mangaId",
        chapterId: Long,
        chapterName: String = "Chapter $chapterId",
        fetchMs: Long,
    ): UpdatesWithRelations {
        return UpdatesWithRelations(
            mangaId = mangaId,
            mangaTitle = mangaTitle,
            chapterId = chapterId,
            chapterName = chapterName,
            scanlator = null,
            chapterUrl = "/manga/$mangaId/chapter/$chapterId",
            read = false,
            bookmark = false,
            lastPageRead = 0,
            sourceId = 1L,
            dateFetch = Instant.fromEpochMilliseconds(fetchMs),
            coverData = MangaCover(
                mangaId = mangaId,
                sourceId = 1L,
                isMangaFavorite = true,
                url = null,
                lastModified = null,
            ),
        )
    }
}
