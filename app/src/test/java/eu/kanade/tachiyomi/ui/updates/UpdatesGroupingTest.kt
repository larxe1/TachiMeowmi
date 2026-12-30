package eu.kanade.tachiyomi.ui.updates

import eu.kanade.presentation.updates.UpdatesUiModel
import eu.kanade.tachiyomi.data.download.model.Download
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.updates.model.UpdatesWithRelations
import kotlin.time.Instant

@Execution(ExecutionMode.CONCURRENT)
class UpdatesGroupingTest {

    @Test
    fun `effectiveDate prefers positive dateUpload and falls back to dateFetch`() {
        val fetch = Instant.parse("2026-12-30T12:00:00Z")
        val upload = Instant.parse("2026-12-20T08:00:00Z")

        item(mangaId = 1L, chapterId = 1L, dateFetch = fetch, dateUpload = upload)
            .update.effectiveDate shouldBe upload
        item(mangaId = 1L, chapterId = 2L, dateFetch = fetch, dateUpload = null)
            .update.effectiveDate shouldBe fetch
        item(mangaId = 1L, chapterId = 3L, dateFetch = fetch, dateUpload = Instant.fromEpochMilliseconds(0L))
            .update.effectiveDate shouldBe fetch
        item(mangaId = 1L, chapterId = 4L, dateFetch = fetch, dateUpload = Instant.fromEpochMilliseconds(-100L))
            .update.effectiveDate shouldBe fetch
    }

    @Test
    fun `buildUpdatesUiModels returns empty list for empty input`() {
        buildUpdatesUiModels(emptyList(), TimeZone.UTC).shouldBeEmpty()
    }

    @Test
    fun `buildUpdatesUiModels sorts by effectiveDate descending so old upload stays on old day`() {
        val recentFetch = Instant.parse("2026-12-30T15:00:00Z")
        val items = listOf(
            item(
                mangaId = 1L,
                chapterId = 10L,
                chapterName = "Old upload fetched today",
                dateFetch = recentFetch,
                dateUpload = Instant.parse("2026-12-25T10:00:00Z"),
            ),
            item(
                mangaId = 2L,
                chapterId = 20L,
                chapterName = "No upload fetched today",
                dateFetch = Instant.parse("2026-12-30T09:00:00Z"),
                dateUpload = null,
            ),
            item(
                mangaId = 3L,
                chapterId = 30L,
                chapterName = "Uploaded yesterday",
                dateFetch = recentFetch,
                dateUpload = Instant.parse("2026-12-29T18:00:00Z"),
            ),
        )

        val models = buildUpdatesUiModels(items, TimeZone.UTC)
        val headers = models.filterIsInstance<UpdatesUiModel.Header>()

        headers.map { it.date } shouldContainExactly listOf(
            LocalDate(2026, 12, 30),
            LocalDate(2026, 12, 29),
            LocalDate(2026, 12, 25),
        )
        headers.map { it.itemCount } shouldContainExactly listOf(1, 1, 1)
        models[1].shouldBeInstanceOf<UpdatesUiModel.MangaGroup>().mangaId shouldBe 2L
        models[3].shouldBeInstanceOf<UpdatesUiModel.MangaGroup>().mangaId shouldBe 3L
        models[5].shouldBeInstanceOf<UpdatesUiModel.MangaGroup>().mangaId shouldBe 1L
    }

    @Test
    fun `same manga on same day groups into one MangaGroup preserving chapter order and header count`() {
        val items = listOf(
            item(
                mangaId = 10L,
                mangaTitle = "Series A",
                chapterId = 101L,
                chapterName = "Ch. 1",
                dateFetch = Instant.parse("2026-12-30T10:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T08:00:00Z"),
            ),
            item(
                mangaId = 20L,
                mangaTitle = "Series B",
                chapterId = 201L,
                chapterName = "Ch. 5",
                dateFetch = Instant.parse("2026-12-30T10:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T09:00:00Z"),
            ),
            item(
                mangaId = 10L,
                mangaTitle = "Series A",
                chapterId = 102L,
                chapterName = "Ch. 2",
                dateFetch = Instant.parse("2026-12-30T10:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T11:00:00Z"),
            ),
            item(
                mangaId = 10L,
                mangaTitle = "Series A",
                chapterId = 103L,
                chapterName = "Ch. 3",
                dateFetch = Instant.parse("2026-12-30T10:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T11:00:00Z"),
            ),
        )

        val models = buildUpdatesUiModels(items, TimeZone.UTC)

        models shouldHaveSize 3
        val header = models[0].shouldBeInstanceOf<UpdatesUiModel.Header>()
        header.date shouldBe LocalDate(2026, 12, 30)
        header.itemCount shouldBe 4

        val firstGroup = models[1].shouldBeInstanceOf<UpdatesUiModel.MangaGroup>()
        firstGroup.mangaId shouldBe 10L
        firstGroup.mangaTitle shouldBe "Series A"
        firstGroup.items.map { it.update.chapterId } shouldContainExactly listOf(102L, 103L, 101L)

        val secondGroup = models[2].shouldBeInstanceOf<UpdatesUiModel.MangaGroup>()
        secondGroup.mangaId shouldBe 20L
        secondGroup.items.map { it.update.chapterId } shouldContainExactly listOf(201L)
    }

    @Test
    fun `same manga on different days stays in separate MangaGroup entries`() {
        val items = listOf(
            item(
                mangaId = 10L,
                mangaTitle = "Series A",
                chapterId = 102L,
                dateFetch = Instant.parse("2026-12-30T12:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T10:00:00Z"),
            ),
            item(
                mangaId = 10L,
                mangaTitle = "Series A",
                chapterId = 101L,
                dateFetch = Instant.parse("2026-12-30T12:00:00Z"),
                dateUpload = Instant.parse("2026-12-28T10:00:00Z"),
            ),
        )

        val models = buildUpdatesUiModels(items, TimeZone.UTC)

        models shouldHaveSize 4
        val groups = models.filterIsInstance<UpdatesUiModel.MangaGroup>()
        groups.map { it.date } shouldContainExactly listOf(
            LocalDate(2026, 12, 30),
            LocalDate(2026, 12, 28),
        )
        groups.map { it.mangaId } shouldContainExactly listOf(10L, 10L)
        groups[0].items.map { it.update.chapterId } shouldContainExactly listOf(102L)
        groups[1].items.map { it.update.chapterId } shouldContainExactly listOf(101L)
    }

    @Test
    fun `multiple mangas on same day keep most recently updated manga first`() {
        val items = listOf(
            item(
                mangaId = 1L,
                chapterId = 11L,
                dateFetch = Instant.parse("2026-12-30T08:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T08:00:00Z"),
            ),
            item(
                mangaId = 2L,
                chapterId = 21L,
                dateFetch = Instant.parse("2026-12-30T12:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T12:00:00Z"),
            ),
            item(
                mangaId = 3L,
                chapterId = 31L,
                dateFetch = Instant.parse("2026-12-30T10:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T10:00:00Z"),
            ),
            item(
                mangaId = 1L,
                chapterId = 12L,
                dateFetch = Instant.parse("2026-12-30T14:00:00Z"),
                dateUpload = Instant.parse("2026-12-30T14:00:00Z"),
            ),
        )

        val models = buildUpdatesUiModels(items, TimeZone.UTC)
        val groups = models.filterIsInstance<UpdatesUiModel.MangaGroup>()

        groups.map { it.mangaId } shouldContainExactly listOf(1L, 2L, 3L)
        groups[0].items.map { it.update.chapterId } shouldContainExactly listOf(12L, 11L)
    }

    @Test
    fun `filterDecimalUpdates hides all decimals globally including fallback chapter names`() {
        val now = Instant.parse("2026-12-30T12:00:00Z")
        val items = listOf(
            item(
                mangaId = 1L,
                chapterId = 1L,
                chapterName = "Chapter 1",
                dateFetch = now,
                dateUpload = now,
                chapterNumber = 1.0,
            ),
            item(
                mangaId = 1L,
                chapterId = 2L,
                chapterName = "Chapter 1.1",
                dateFetch = now,
                dateUpload = now,
                chapterNumber = 1.1,
            ),
            item(
                mangaId = 2L,
                chapterId = 3L,
                chapterName = "Chapter 1.2",
                dateFetch = now,
                dateUpload = now,
                chapterNumber = -1.0,
            ),
            item(
                mangaId = 2L,
                chapterId = 4L,
                chapterName = "Prologue",
                dateFetch = now,
                dateUpload = now,
                chapterNumber = -1.0,
            ),
        )

        val filtered = filterDecimalUpdates(
            items = items,
            hideAllDecimals = true,
            hideDecimalMangaIds = emptySet(),
        )

        filtered.map { it.update.chapterId } shouldContainExactly listOf(1L, 4L)
    }

    @Test
    fun `filterDecimalUpdates hides decimals only for opted-in manga and keeps all when off`() {
        val now = Instant.parse("2026-12-30T12:00:00Z")
        val items = listOf(
            item(
                mangaId = 1L,
                chapterId = 1L,
                chapterName = "Chapter 1",
                dateFetch = now,
                dateUpload = now,
                chapterNumber = 1.0,
            ),
            item(
                mangaId = 1L,
                chapterId = 2L,
                chapterName = "Chapter 1.1",
                dateFetch = now,
                dateUpload = now,
                chapterNumber = 1.1,
            ),
            item(
                mangaId = 2L,
                chapterId = 3L,
                chapterName = "Chapter 1.1",
                dateFetch = now,
                dateUpload = now,
                chapterNumber = 1.1,
            ),
        )

        filterDecimalUpdates(
            items = items,
            hideAllDecimals = false,
            hideDecimalMangaIds = emptySet(),
        ).map { it.update.chapterId } shouldContainExactly listOf(1L, 2L, 3L)

        filterDecimalUpdates(
            items = items,
            hideAllDecimals = false,
            hideDecimalMangaIds = setOf("1"),
        ).map { it.update.chapterId } shouldContainExactly listOf(1L, 3L)
    }

    private fun item(
        mangaId: Long,
        mangaTitle: String = "Manga $mangaId",
        chapterId: Long,
        chapterName: String = "Chapter $chapterId",
        dateFetch: Instant,
        dateUpload: Instant?,
        chapterNumber: Double = -1.0,
    ): UpdatesItem {
        return UpdatesItem(
            update = UpdatesWithRelations(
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
                dateFetch = dateFetch,
                coverData = MangaCover(
                    mangaId = mangaId,
                    sourceId = 1L,
                    isMangaFavorite = true,
                    url = null,
                    lastModified = null,
                ),
                dateUpload = dateUpload,
                chapterNumber = chapterNumber,
            ),
            downloadStateProvider = { Download.State.NOT_DOWNLOADED },
            downloadProgressProvider = { 0 },
        )
    }
}
