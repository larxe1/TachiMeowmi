package app.tachimeowmi.ui.home

import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.data.MeowmiVaultVisibility
import app.tachimeowmi.data.ReviewSiteScore
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.library.LibraryItem
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class MeowmiSmartShelvesTest {
    private val now = Instant.parse("2026-12-30T12:00:00Z")

    private fun item(
        id: Long = 1L,
        title: String = "A Blue Sky",
        read: Long = 2,
        unread: Long = 10,
        lastRead: Instant? = null,
        latestUpload: Instant? = null,
        status: Int = SManga.ONGOING,
        added: Instant? = now - 7.days,
        categories: List<Long> = listOf(1L),
    ): LibraryItem {
        val manga = Manga.create().copy(
            id = id,
            title = title,
            author = "One Writer",
            artist = "Two Artists",
            genre = listOf("Science Fiction", "Comedy"),
            favoriteAt = added,
            status = status.toLong(),
        )
        return LibraryItem(
            libraryManga = LibraryManga(
                manga = manga,
                categories = categories,
                totalChapters = read + unread,
                readCount = read,
                bookmarkCount = 1,
                latestUpload = latestUpload,
                chapterFetchedAt = null,
                lastRead = lastRead,
            ),
            downloadCount = 0,
            unreadCount = unread,
            isLocal = false,
            sourceName = "Library Source",
            sourceLanguage = "en",
            badges = LibraryItem.Badges(0, 0, false, ""),
        )
    }

    @Test
    fun `combined rules keep native quotes negation aliases and comparison syntax`() {
        val query = """blue author:"one writer" artist:two genre:"science fiction" -genre:horror source:library"""
        smartShelfPredicate("$query unread:>=10 status:ongoing bookmarked:true downloaded:false")(item()) shouldBe true
        smartShelfPredicate("$query unread>=10 title:sky -status:completed")(item()) shouldBe true
        smartShelfPredicate("$query unread:>10")(item()) shouldBe false
        smartShelfPredicate("$query -bookmarked:true")(item()) shouldBe false
        smartShelfPredicate("""-("blue sky" || status:completed)""")(item()) shouldBe false
        smartShelfPredicate("""(status:completed || lang:en) && tag:comedy read>=2""")(item()) shouldBe true
        smartShelfPredicate("\"status:ongoing\"")(item()) shouldBe false
        smartShelfPredicate("downloaded:true")(item().copy(isLocal = true)) shouldBe true
        smartShelfPredicate("downloaded:true")(item().copy(downloadCount = 1)) shouldBe true
    }

    @Test
    fun `only plain library searches can reach global search`() {
        listOf("Blue Sky", "Re:Zero", "Writer's Block", "One-Punch Man").forEach { title ->
            globalLibraryQuery(title) shouldBe title
        }
        listOf(
            null, "", "   ", "unread>=10", "unread:", "Blue STATUS:hiatus", "-sky", "\"blue sky\"",
            "artist:one", "bookmarked:false", "genre:crime", "added:7d", "progress:reading",
            "(source:local || downloaded:true)", "notes:private", "srcid:123", "read<4",
        ).forEach { rule -> globalLibraryQuery(rule) shouldBe null }
    }

    @Test
    fun `publication rules match each status and not its neighbors`() {
        val statuses = mapOf(
            "hiatus" to SManga.ON_HIATUS,
            "cancelled" to SManga.CANCELLED,
            "publishing_finished" to SManga.PUBLISHING_FINISHED,
            "licensed" to SManga.LICENSED,
            "unknown" to SManga.UNKNOWN,
            "ongoing" to SManga.ONGOING,
            "completed" to SManga.COMPLETED,
        )
        statuses.forEach { (name, expected) ->
            val matches = smartShelfPredicate("status:$name")
            statuses.values.filter { matches(item(status = it)) } shouldBe listOf(expected)
        }
    }

    @Test
    fun `progress includes history before a chapter is marked read and responds to new chapters`() {
        item(read = 0).progressKey shouldBe "planned"
        item(read = 0, unread = 0, status = SManga.COMPLETED).progressKey shouldBe "planned"
        item(read = 0, lastRead = now).progressKey shouldBe "reading"
        item(unread = 0).progressKey shouldBe "caughtup"
        item(unread = 1, status = SManga.COMPLETED).progressKey shouldBe "reading"
        item(unread = 0, status = SManga.COMPLETED).progressKey shouldBe "completed"
        smartShelfPredicate("progress:reading status:completed")(item(status = SManga.COMPLETED)) shouldBe true
        smartShelfPredicate("progress:caughtup")(item(unread = 0)) shouldBe true
    }

    @Test
    fun `date window is inclusive and excludes missing or future additions`() {
        val recent = smartShelfPredicate("added:7d", now)
        recent(item()) shouldBe true
        recent(item(added = now)) shouldBe true
        recent(item(added = now - 7.days - 1.seconds)) shouldBe false
        recent(item(added = now + 1.seconds)) shouldBe false
        recent(item(added = null)) shouldBe false
    }

    @Test
    fun `only rules are saved and edits cannot overwrite a different shelf`() {
        val first = SmartShelf("Read", "progress:reading")
        val second = SmartShelf("Soon", "added:7d")
        val settings = SmartShelfSettings().replace(null, first).replace(null, second)
        settings.autoOrganize shouldBe false
        settings.replace(first, SmartShelf(" soon ", "sky")) shouldBe settings
        settings.replace(null, SmartShelf("Blank", " ")) shouldBe settings
        val edited = settings.replace(first, SmartShelf(" Notes ", " bookmarked:true "))
        edited.saved shouldBe listOf(SmartShelf("Notes", "bookmarked:true"), second)
        val kept = edited.replace(second, null).copy(autoOrganize = true)
        val stored = Json.encodeToString(SmartShelfSettings.serializer(), kept)
        Json.decodeFromString<SmartShelfSettings>(stored) shouldBe kept
        kept.saved.size shouldBe 1
    }

    @Test
    fun `mixed membership cannot put a hidden book into a locked shelf or random draw`() {
        val visible = item()
        val mixed = item(categories = listOf(1L, 7L))
        val hidden = item(categories = listOf(7L))
        val candidates = MeowmiVaultVisibility.visibleItems(listOf(mixed, hidden, visible), setOf(7L)) {
            it.libraryManga.categories
        }.filter(smartShelfPredicate("progress:reading"))
        candidates shouldBe listOf(visible)
        candidates.randomOrNull() shouldBe visible
        candidates.filter(smartShelfPredicate("progress:completed")).randomOrNull() shouldBe null
    }

    @Test
    fun `legacy smart shelf json without sort fields deserializes with library default`() {
        val legacyJson = """{"saved":[{"name":"Read","query":"progress:reading"}],"autoOrganize":false}"""
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<SmartShelfSettings>(legacyJson)
        decoded.saved.size shouldBe 1
        decoded.saved[0].name shouldBe "Read"
        decoded.saved[0].query shouldBe "progress:reading"
        decoded.saved[0].sort shouldBe SmartShelfSort.LIBRARY_DEFAULT
        decoded.saved[0].sortAscending shouldBe false
    }

    @Test
    fun `smart shelf replace preserves chosen sort and direction`() {
        val initial = SmartShelf("Top", "status:ongoing", sort = SmartShelfSort.REVIEW_AVG, sortAscending = false)
        val settings = SmartShelfSettings().replace(null, initial)
        settings.saved shouldBe listOf(initial)
        val updated = initial.copy(sort = SmartShelfSort.REVIEW_ANILIST, sortAscending = true)
        val replaced = settings.replace(initial, updated)
        replaced.saved shouldBe listOf(updated)
    }

    @Test
    fun `last updated sort always keeps missing timestamps at bottom`() {
        val oldest = item(id = 1L, title = "Charlie", latestUpload = now - 5.days)
        val newest = item(id = 2L, title = "Alpha", latestUpload = now - 1.days)
        val missingB = item(id = 3L, title = "Bravo", latestUpload = null)
        val missingZ = item(id = 4L, title = "Zulu", latestUpload = Instant.fromEpochMilliseconds(0))
        val items = listOf(missingZ, oldest, missingB, newest)

        sortSmartShelfItems(items, SmartShelfSort.LAST_UPDATED, ascending = false, emptyMap())
            .map { it.id } shouldBe listOf(2L, 1L, 3L, 4L)
        sortSmartShelfItems(items, SmartShelfSort.LAST_UPDATED, ascending = true, emptyMap())
            .map { it.id } shouldBe listOf(1L, 2L, 3L, 4L)
    }

    @Test
    fun `review score sorts keep unrated entries last in both asc and desc`() {
        val low = item(id = 1L, title = "Beta")
        val high = item(id = 2L, title = "Alpha")
        val unratedA = item(id = 3L, title = "Aardvark")
        val zeroRated = item(id = 4L, title = "Delta")
        val scores = mapOf(
            1L to MangaReviewScores(
                updatedAt = 1L,
                averageScore = 7.5,
                anilist = ReviewSiteScore(score = 7.0, rawScore = 70.0, scale = 100),
                mal = ReviewSiteScore(score = 8.0, rawScore = 8.0, scale = 10),
                mangaUpdates = null,
                mangadex = ReviewSiteScore(score = 8.9, rawScore = 8.9, scale = 10, remoteKey = "uuid-1"),
            ),
            2L to MangaReviewScores(
                updatedAt = 1L,
                averageScore = 9.0,
                anilist = ReviewSiteScore(score = 9.2, rawScore = 92.0, scale = 100),
                mal = ReviewSiteScore(score = 8.5, rawScore = 8.5, scale = 10),
                mangaUpdates = ReviewSiteScore(score = 9.3, rawScore = 9.3, scale = 10),
                mangadex = ReviewSiteScore(score = 7.8, rawScore = 7.8, scale = 10, remoteKey = "uuid-2"),
            ),
            4L to MangaReviewScores(
                updatedAt = 1L,
                averageScore = 0.0,
                anilist = ReviewSiteScore(score = 0.0, rawScore = 0.0, scale = 100),
                mangadex = ReviewSiteScore(score = 0.0, rawScore = 0.0, scale = 10),
            ),
        )
        val items = listOf(unratedA, zeroRated, low, high)

        sortSmartShelfItems(items, SmartShelfSort.REVIEW_AVG, ascending = false, scores)
            .map { it.id } shouldBe listOf(2L, 1L, 3L, 4L)
        sortSmartShelfItems(items, SmartShelfSort.REVIEW_AVG, ascending = true, scores)
            .map { it.id } shouldBe listOf(1L, 2L, 3L, 4L)

        sortSmartShelfItems(items, SmartShelfSort.REVIEW_ANILIST, ascending = false, scores)
            .map { it.id } shouldBe listOf(2L, 1L, 3L, 4L)
        sortSmartShelfItems(items, SmartShelfSort.REVIEW_MAL, ascending = true, scores)
            .map { it.id } shouldBe listOf(1L, 2L, 3L, 4L)
        sortSmartShelfItems(items, SmartShelfSort.REVIEW_MANGA_UPDATES, ascending = false, scores)
            .map { it.id } shouldBe listOf(2L, 3L, 1L, 4L)
        sortSmartShelfItems(items, SmartShelfSort.REVIEW_MANGADEX, ascending = false, scores)
            .map { it.id } shouldBe listOf(1L, 2L, 3L, 4L)
        sortSmartShelfItems(items, SmartShelfSort.REVIEW_MANGADEX, ascending = true, scores)
            .map { it.id } shouldBe listOf(2L, 1L, 3L, 4L)
    }

    @Test
    fun `added field query never leaks to global extension search`() {
        globalLibraryQuery("added:7d") shouldBe null
        globalLibraryQuery("status:ongoing added:30d") shouldBe null
        globalLibraryQuery("Added Works") shouldBe "Added Works"
    }
}
