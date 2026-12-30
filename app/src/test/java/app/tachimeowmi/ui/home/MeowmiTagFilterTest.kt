package app.tachimeowmi.ui.home

import app.tachimeowmi.data.TrackerTagEntry
import eu.kanade.presentation.library.components.formatLatestChapterLabel
import eu.kanade.tachiyomi.ui.library.LibraryItem
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga

class MeowmiTagFilterTest {

    private fun item(
        id: Long,
        genres: List<String>? = emptyList(),
    ): LibraryItem {
        val manga = Manga.create().copy(
            id = id,
            title = "Series $id",
            genre = genres,
        )
        return LibraryItem(
            libraryManga = LibraryManga(
                manga = manga,
                categories = listOf(1L),
                totalChapters = 10L,
                readCount = 5L,
                bookmarkCount = 0L,
                latestUpload = null,
                chapterFetchedAt = null,
                lastRead = null,
            ),
            downloadCount = 0,
            unreadCount = 5L,
            isLocal = false,
            sourceName = "Test Source",
            sourceLanguage = "en",
            badges = LibraryItem.Badges(0, 5L, false, "en"),
        )
    }

    @Test
    fun `formatLatestChapterLabel handles whole decimal null and zero chapters`() {
        formatLatestChapterLabel(latestChapterNumber = 142.0, totalChapters = 142L) shouldBe "Ch. 142"
        formatLatestChapterLabel(latestChapterNumber = 142.5, totalChapters = 143L) shouldBe "Ch. 142.5"
        formatLatestChapterLabel(latestChapterNumber = 12.250, totalChapters = 12L) shouldBe "Ch. 12.25"
        formatLatestChapterLabel(latestChapterNumber = 0.0, totalChapters = 1L) shouldBe "Ch. 0"
        formatLatestChapterLabel(latestChapterNumber = null, totalChapters = 15L) shouldBe "15 ch"
        formatLatestChapterLabel(latestChapterNumber = null, totalChapters = 0L) shouldBe null
        formatLatestChapterLabel(latestChapterNumber = -1.0, totalChapters = 0L) shouldBe null
        formatLatestChapterLabel(latestChapterNumber = -1.0, totalChapters = 4L) shouldBe "4 ch"
        formatLatestChapterLabel(latestChapterNumber = Double.NaN, totalChapters = 7L) shouldBe "7 ch"
    }

    @Test
    fun `aggregateTagCounts deduplicates source genres and tracker tags per manga`() {
        val items = listOf(
            item(id = 1L, genres = listOf("Action", "  ", "Comedy")),
            item(id = 2L, genres = listOf("comedy", "Drama")),
            item(id = 3L, genres = null),
        )
        val trackerTags = mapOf(
            1L to TrackerTagEntry(
                mangaId = 1L,
                tags = listOf("action", "Seinen", "Time Loop"),
                sources = listOf("AniList"),
                updatedAt = 100L,
            ),
            2L to TrackerTagEntry(
                mangaId = 2L,
                tags = listOf("Seinen", "Mystery"),
                sources = listOf("MangaUpdates"),
                updatedAt = 200L,
            ),
            3L to TrackerTagEntry(
                mangaId = 3L,
                tags = listOf("Time Loop", "  "),
                sources = listOf("MyAnimeList"),
                updatedAt = 300L,
            ),
        )

        val counts = aggregateTagCounts(items, trackerTags)
        counts.map { it.key to it.count } shouldBe listOf(
            "comedy" to 2,
            "seinen" to 2,
            "time loop" to 2,
            "action" to 1,
            "drama" to 1,
            "mystery" to 1,
        )
        counts.first { it.key == "action" }.label shouldBe "Action"
        counts.first { it.key == "seinen" }.label shouldBe "Seinen"
    }

    @Test
    fun `tag filter toggle cycles include exclude and clear`() {
        val initial = TagFilterState()
        val included = initial.toggle("  Action ")
        included.included shouldBe setOf("action")
        included.excluded shouldBe emptySet()
        included.stateOf("action") shouldBe TagTriState.INCLUDE

        val excluded = included.toggle("ACTION")
        excluded.included shouldBe emptySet()
        excluded.excluded shouldBe setOf("action")
        excluded.stateOf("action") shouldBe TagTriState.EXCLUDE

        val cleared = excluded.toggle("action")
        cleared.included shouldBe emptySet()
        cleared.excluded shouldBe emptySet()
        cleared.isActive shouldBe false
    }

    @Test
    fun `matchesTagFilter supports AND OR include and exclude combinations`() {
        val andFilter = TagFilterState(
            included = setOf("action", "seinen"),
            excluded = setOf("horror"),
            mode = TagFilterMode.AND,
        )
        matchesTagFilter(listOf("Action"), listOf("Seinen"), andFilter) shouldBe true
        matchesTagFilter(listOf("Action"), listOf("Drama"), andFilter) shouldBe false
        matchesTagFilter(listOf("Action", "Horror"), listOf("Seinen"), andFilter) shouldBe false

        val orFilter = andFilter.copy(mode = TagFilterMode.OR)
        matchesTagFilter(listOf("Action"), listOf("Drama"), orFilter) shouldBe true
        matchesTagFilter(listOf("Comedy"), listOf("Seinen"), orFilter) shouldBe true
        matchesTagFilter(listOf("Action"), listOf("Horror"), orFilter) shouldBe false
        matchesTagFilter(listOf("Comedy"), listOf("Drama"), orFilter) shouldBe false

        val excludeOnly = TagFilterState(excluded = setOf("horror"))
        matchesTagFilter(listOf("Action"), emptyList(), excludeOnly) shouldBe true
        matchesTagFilter(listOf("Action", "Horror"), emptyList(), excludeOnly) shouldBe false
        matchesTagFilter(emptyList(), emptyList(), TagFilterState()) shouldBe true
    }

    @Test
    fun `displayTagsWithActiveSelections keeps selected tags visible and filters by query`() {
        val available = listOf(
            TagCountItem(key = "action", label = "Action", count = 5),
            TagCountItem(key = "romance", label = "Romance", count = 2),
        )
        val filter = TagFilterState(included = setOf("isekai"))

        displayTagsWithActiveSelections(available, filter, query = "").map { it.key to it.count } shouldBe listOf(
            "action" to 5,
            "romance" to 2,
            "isekai" to 0,
        )
        displayTagsWithActiveSelections(available, filter, query = "sek").map { it.key } shouldBe listOf("isekai")
    }
}
