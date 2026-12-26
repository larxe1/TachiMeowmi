package app.tachimeowmi.data

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiPanelBookmarkTest {

    @Test
    fun `insert getForManga getAll and delete lifecycle works end to end`() {
        val db = MeowmiMetaDatabase.createInMemory()

        val id1 = db.insertPanelBookmark(
            mangaId = 10L,
            chapterId = 101L,
            pageIndex = 4,
            note = "Great panel",
            createdAt = 1_000L,
            snapshotPath = "/data/user/0/app.tachimeowmi/files/panel_bookmarks/p1.jpg",
            mangaTitle = "Yotsuba&!",
            chapterTitle = "Ch. 1",
        )
        val id2 = db.insertPanelBookmark(
            mangaId = 20L,
            chapterId = 202L,
            pageIndex = 9,
            note = null,
            createdAt = 2_000L,
            snapshotPath = "/data/user/0/app.tachimeowmi/files/panel_bookmarks/p2.jpg",
            mangaTitle = "Dungeon Meshi",
            chapterTitle = "Ch. 5",
        )

        db.getPanelBookmarks(10L).map { it.bookmarkId } shouldContainExactly listOf(id1)
        db.getPanelBookmarks(20L).map { it.bookmarkId } shouldContainExactly listOf(id2)
        db.getAllPanelBookmarks().map { it.bookmarkId } shouldContainExactly listOf(id2, id1)

        val savedFirst = db.getPanelBookmarks(10L).single()
        savedFirst.mangaId shouldBe 10L
        savedFirst.chapterId shouldBe 101L
        savedFirst.pageIndex shouldBe 4
        savedFirst.note shouldBe "Great panel"
        savedFirst.createdAt shouldBe 1_000L
        savedFirst.snapshotPath shouldBe "/data/user/0/app.tachimeowmi/files/panel_bookmarks/p1.jpg"
        savedFirst.mangaTitle shouldBe "Yotsuba&!"
        savedFirst.chapterTitle shouldBe "Ch. 1"

        db.deletePanelBookmark(id1)
        db.getPanelBookmarks(10L).shouldBeEmpty()
        db.getAllPanelBookmarks().map { it.bookmarkId } shouldContainExactly listOf(id2)

        // Deleting an unknown ID is a safe no-op.
        db.deletePanelBookmark(999_999L)
        db.getAllPanelBookmarks().map { it.bookmarkId } shouldContainExactly listOf(id2)
    }

    @Test
    fun `legacy v1-style insert preserves default null trailing fields`() {
        val db = MeowmiMetaDatabase.createInMemory()

        val id = db.insertPanelBookmark(
            mangaId = 42L,
            chapterId = 7L,
            pageIndex = 12,
            note = "Legacy row",
            createdAt = 5_000L,
        )

        val record = db.getPanelBookmarks(42L).single()
        record.bookmarkId shouldBe id
        record.mangaId shouldBe 42L
        record.chapterId shouldBe 7L
        record.pageIndex shouldBe 12
        record.note shouldBe "Legacy row"
        record.createdAt shouldBe 5_000L
        record.snapshotPath shouldBe null
        record.mangaTitle shouldBe null
        record.chapterTitle shouldBe null
    }

    @Test
    fun `getForManga and getAll order bookmarks by createdAt descending`() {
        val db = MeowmiMetaDatabase.createInMemory()

        val oldest = db.insertPanelBookmark(
            mangaId = 1L,
            chapterId = 10L,
            pageIndex = 0,
            createdAt = 100L,
            mangaTitle = "Title A",
        )
        val newest = db.insertPanelBookmark(
            mangaId = 1L,
            chapterId = 11L,
            pageIndex = 2,
            createdAt = 300L,
            mangaTitle = "Title A",
        )
        val middleOtherManga = db.insertPanelBookmark(
            mangaId = 2L,
            chapterId = 20L,
            pageIndex = 5,
            createdAt = 200L,
            mangaTitle = "Title B",
        )
        val newestTie = db.insertPanelBookmark(
            mangaId = 1L,
            chapterId = 12L,
            pageIndex = 3,
            createdAt = 300L,
            mangaTitle = "Title A",
        )

        db.getPanelBookmarks(1L).map { it.bookmarkId } shouldContainExactly listOf(newestTie, newest, oldest)
        db.getAllPanelBookmarks().map { it.bookmarkId } shouldContainExactly listOf(
            newestTie,
            newest,
            middleOtherManga,
            oldest,
        )
    }
}
