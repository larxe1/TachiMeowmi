package app.tachimeowmi.ui.bookmarks

import app.tachimeowmi.data.PanelBookmarkRecord
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderNotebookTest {
    private val preferences = mutableMapOf<String, String>()
    private val reads = mutableListOf<String>()

    private fun chapterKey(mangaId: Long, chapterId: Long) =
        ChapterKey(mangaId, chapterId, 71L, "/manga/$mangaId", "/chapter/$chapterId")

    private fun open() = ReaderNotebook(
        read = { key ->
            reads += key
            preferences[key]
        },
        write = { changes ->
            changes.forEach { (key, value) ->
                if (value == null) preferences.remove(key) else preferences[key] = value
            }
        },
    )

    @Test
    fun `notes survive reopen and both manga and chapter scope edits and deletion`() {
        val chapter = chapterKey(12, 34)
        val otherManga = chapterKey(1, 34)
        val otherChapter = chapterKey(12, 3)
        open().note(chapter) shouldBe null
        preferences.isEmpty() shouldBe true
        open().saveNote(chapter, "  Reread\nthe last page  ")
        open().saveNote(otherManga, "Other manga")
        open().saveNote(otherChapter, "Other chapter")
        open().note(chapter) shouldBe "Reread\nthe last page"
        open().saveNote(chapter, "Updated")
        open().note(chapter) shouldBe "Updated"
        open().saveNote(chapter, null)
        open().note(chapter) shouldBe null
        open().note(otherManga) shouldBe "Other manga"
        open().note(otherChapter) shouldBe "Other chapter"
    }

    @Test
    fun `recycled ids cannot expose another upload while refresh of the same URLs keeps the note`() {
        val original = chapterKey(1, 2)
        open().saveNote(original, "Private")
        open().note(original.copy(chapterUrl = "/other-upload")) shouldBe null
        open().note(original.copy(mangaUrl = "/other-title")) shouldBe null
        open().note(original.copy(sourceId = 72)) shouldBe null
        open().note(original.copy(mangaId = 21, chapterId = 42)) shouldBe "Private"
        open().note(original.copy(mangaUrl = "/manga/1/chapter", chapterUrl = "/2")) shouldBe null
        open().saveNote(original.copy(chapterUrl = " "), "Invalid")
        open().saveNote(original.copy(mangaUrl = ""), "Invalid")
        preferences shouldBe mapOf(original.key to "Private")
    }

    @Test
    fun `invalid reader state and invalid drafts never write or implicitly delete`() {
        val chapter = chapterKey(1, 2)
        val full = "x".repeat(NOTE_LIMIT)
        val notebook = open()
        notebook.saveNote(chapterKey(0, 2), "wrong")
        notebook.saveNote(chapterKey(1, -1), "wrong")
        notebook.saveNote(chapter, full)
        notebook.saveNote(chapter, "   ")
        notebook.saveNote(chapter, full + "x")
        preferences shouldBe mapOf(chapter.key to full)
    }

    @Test
    fun `assign move filter rename remove and delete preserve panel data and private notes`() {
        val one = panel(1)
        val two = panel(2)
        val first = one.bookmark.collectionKey
        val second = two.bookmark.collectionKey
        val keys = listOf(first, second)
        val chapter = chapterKey(1, 2)
        open().saveNote(chapter, "Private")
        val empty = open().collections(keys)
        open().update(empty, empty.assign(first, " Art ").assign(second, "art"))
        val assigned = open().collections(keys)
        assigned.names shouldBe listOf("Art")
        val moved = assigned.assign(second, "Quotes")
        open().update(assigned, moved)
        val gallery = BookmarkGallery(listOf(one, two), open().collections(keys))
        gallery.filtered("Quotes") shouldBe listOf(two)
        gallery.filtered("Art") shouldBe listOf(one)
        moved.rename("Art", "quotes") shouldBe moved
        moved.rename("Art", "  ") shouldBe moved
        moved.assign(first, "x".repeat(COLLECTION_LIMIT + 1)) shouldBe moved
        val renamed = moved.rename("Art", " Sketches ")
        open().update(moved, renamed)
        open().collections(keys).labels[first] shouldBe "Sketches"
        open().update(renamed, renamed.assign(second, null).rename("Sketches", null))
        val after = gallery.copy(collections = open().collections(keys))
        after.collections.names shouldBe emptyList<String>()
        after.filtered("Sketches") shouldBe listOf(one, two)
        after.items.map { it.bookmark.note } shouldBe listOf("Panel 1", "Panel 2")
        open().note(chapter) shouldBe "Private"
    }

    @Test
    fun `locking excludes hidden keys before name lookup and scopes edits to visible labels`() {
        val visible = panel(1).bookmark.collectionKey
        val hidden = panel(2).bookmark.collectionKey
        val shared = panel(3).bookmark.collectionKey
        val notebook = open()
        preferences[visible] = "Art"
        preferences[hidden] = "Secret"
        preferences[shared] = "Art"
        val locked = notebook.collections(listOf(visible))
        reads shouldBe listOf(visible)
        locked.names shouldBe listOf("Art")
        locked.accepts("Secret") shouldBe true
        notebook.update(locked, locked.rename("Art", null))
        notebook.collections(listOf(visible)).names shouldBe emptyList<String>()
        notebook.collections(listOf(visible, hidden, shared)).names shouldBe listOf("Art", "Secret")
    }

    @Test
    fun `a replaced panel with the same database id inherits no collection`() {
        val panel = panel(1).bookmark
        preferences[panel.collectionKey] = "Art"
        val restored = panel.copy(createdAt = panel.createdAt + 1)
        open().collections(listOf(restored.collectionKey)).names shouldBe emptyList<String>()
    }

    private fun panel(id: Long) = PanelBookmarkUiItem(
        bookmark = PanelBookmarkRecord(
            bookmarkId = id,
            mangaId = 1,
            chapterId = 2,
            pageIndex = id.toInt(),
            note = "Panel $id",
            createdAt = 1000 + id,
        ),
        snapshotFile = null,
    )
}
