package app.tachimeowmi.ui.home

import app.tachimeowmi.data.MeowmiVaultVisibility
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
        read: Long = 2,
        unread: Long = 10,
        lastRead: Instant? = null,
        status: Int = SManga.ONGOING,
        added: Instant? = now - 7.days,
        categories: List<Long> = listOf(1L),
    ): LibraryItem {
        val manga = Manga.create().copy(
            title = "A Blue Sky",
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
                latestUpload = null,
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
}
