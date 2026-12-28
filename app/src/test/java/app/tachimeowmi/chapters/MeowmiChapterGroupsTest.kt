package app.tachimeowmi.chapters

import app.tachimeowmi.chapters.MeowmiChapterGroups.BEST_AVAILABLE
import app.tachimeowmi.chapters.MeowmiChapterGroups.GroupInfo
import app.tachimeowmi.chapters.MeowmiChapterGroups.SHOW_EVERY_UPLOAD
import app.tachimeowmi.chapters.MeowmiChapterGroups.Upload
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

// The same cases run against the desktop rules in desktop-webui/tests/test_chapter_groups.mjs.
@Execution(ExecutionMode.CONCURRENT)
class MeowmiChapterGroupsTest {

    // Three chapters. "Alpha" uploaded all three, "Beta" two, "Gamma" one. Newest first, as a source lists them.
    private val title = listOf(
        Upload(id = 1, number = 3.0, group = "Alpha"),
        Upload(id = 2, number = 3.0, group = "Beta"),
        Upload(id = 3, number = 2.0, group = "Beta"),
        Upload(id = 4, number = 2.0, group = "Alpha"),
        Upload(id = 5, number = 2.0, group = "Gamma"),
        Upload(id = 6, number = 1.0, group = "Alpha"),
    )

    // Regression: a 29-chapter title with ten groups was listed and counted as 293 chapters.
    @Test
    fun `every chapter is listed once however many groups uploaded it`() {
        val uploads = (1..29).flatMap { chapter ->
            (1..10).map { group -> Upload(id = chapter * 100L + group, number = chapter.toDouble(), group = "G$group") }
        }
        val result = MeowmiChapterGroups.arrange(uploads, BEST_AVAILABLE)
        result.shownIds.size shouldBe 29
        result.uploadCount shouldBe 290
        result.groups.size shouldBe 10
        result.folded shouldBe true
    }

    @Test
    fun `the app picks the group with the most chapters`() {
        val result = MeowmiChapterGroups.arrange(title, BEST_AVAILABLE)
        result.shownIds shouldBe listOf(1L, 4L, 6L)
        result.uploadsByShownId shouldBe mapOf(1L to listOf(1L, 2L), 4L to listOf(4L, 3L, 5L))
        result.groups shouldBe listOf(GroupInfo("Alpha", 3), GroupInfo("Beta", 2), GroupInfo("Gamma", 1))
        result.hasGroupDuplicates shouldBe true
    }

    @Test
    fun `a chosen group is shown where it has the chapter and another group fills the gaps`() {
        MeowmiChapterGroups.arrange(title, "Beta").shownIds shouldBe listOf(2L, 3L, 6L)
        MeowmiChapterGroups.arrange(title, "Gamma").shownIds shouldBe listOf(1L, 5L, 6L)
        MeowmiChapterGroups.arrange(title, " Gamma ").shownIds shouldBe listOf(1L, 5L, 6L)
    }

    @Test
    fun `an upload that was read or started stays on the row over the chosen group`() {
        val readInGamma = title.map { if (it.id == 5L) it.copy(read = true) else it }
        MeowmiChapterGroups.arrange(readInGamma, "Beta").shownIds shouldBe listOf(2L, 5L, 6L)

        val startedInGamma = title.map { if (it.id == 5L) it.copy(inProgress = true) else it }
        MeowmiChapterGroups.arrange(startedInGamma, "Beta").shownIds shouldBe listOf(2L, 5L, 6L)

        // Read beats started; the chosen group decides between two read uploads.
        val both = title.map {
            when (it.id) {
                3L, 4L -> it.copy(read = true)
                5L -> it.copy(inProgress = true)
                else -> it
            }
        }
        MeowmiChapterGroups.arrange(both, "Beta").shownIds shouldBe listOf(2L, 3L, 6L)
        MeowmiChapterGroups.arrange(both, BEST_AVAILABLE).shownIds shouldBe listOf(1L, 4L, 6L)
    }

    @Test
    fun `a downloaded or bookmarked upload is preferred only when no group was chosen for it`() {
        val downloaded = title.map { if (it.id == 5L) it.copy(downloaded = true) else it }
        MeowmiChapterGroups.arrange(downloaded, BEST_AVAILABLE).shownIds shouldBe listOf(1L, 5L, 6L)
        MeowmiChapterGroups.arrange(downloaded, "Beta").shownIds shouldBe listOf(2L, 3L, 6L)

        val bookmarked = title.map { if (it.id == 3L) it.copy(bookmarked = true) else it }
        MeowmiChapterGroups.arrange(bookmarked, BEST_AVAILABLE).shownIds shouldBe listOf(1L, 3L, 6L)
    }

    @Test
    fun `the upload being read is kept on its row`() {
        MeowmiChapterGroups.arrange(title, BEST_AVAILABLE, pinnedId = 5L).shownIds shouldBe listOf(1L, 5L, 6L)
    }

    @Test
    fun `showing every upload lists them all and still reports the duplicates`() {
        val result = MeowmiChapterGroups.arrange(title, SHOW_EVERY_UPLOAD)
        result.shownIds shouldBe listOf(1L, 2L, 3L, 4L, 5L, 6L)
        result.uploadsByShownId shouldBe emptyMap()
        result.folded shouldBe false
        result.hasGroupDuplicates shouldBe true
    }

    // Control: titles that are not multi-group must be left exactly as they are.
    @Test
    fun `chapters that only share a number are never folded`() {
        // A numbering that restarts each season, all from one group or with no group at all.
        val seasons = listOf(
            Upload(id = 1, number = 1.0, group = "Alpha"),
            Upload(id = 2, number = 1.0, group = "Alpha"),
            Upload(id = 3, number = 2.0, group = null),
            Upload(id = 4, number = 2.0, group = " "),
        )
        val result = MeowmiChapterGroups.arrange(seasons, BEST_AVAILABLE)
        result.shownIds shouldBe listOf(1L, 2L, 3L, 4L)
        result.folded shouldBe false
        result.hasGroupDuplicates shouldBe false

        // One number with a repeat from the same group is left alone; the other number still folds.
        val mixed = listOf(
            Upload(id = 1, number = 1.0, group = "Alpha"),
            Upload(id = 2, number = 1.0, group = "Alpha"),
            Upload(id = 3, number = 1.0, group = "Beta"),
            Upload(id = 4, number = 2.0, group = "Alpha"),
            Upload(id = 5, number = 2.0, group = "Beta"),
        )
        MeowmiChapterGroups.arrange(mixed, BEST_AVAILABLE).shownIds shouldBe listOf(1L, 2L, 3L, 4L)
    }

    @Test
    fun `chapters without a recognized number are never folded`() {
        val extras = listOf(
            Upload(id = 1, number = -1.0, group = "Alpha"),
            Upload(id = 2, number = -1.0, group = "Beta"),
            Upload(id = 3, number = 0.0, group = "Alpha"),
            Upload(id = 4, number = 0.0, group = "Beta"),
        )
        MeowmiChapterGroups.arrange(extras, BEST_AVAILABLE).shownIds shouldBe listOf(1L, 2L, 3L)
        MeowmiChapterGroups.arrange(emptyList(), BEST_AVAILABLE).shownIds shouldBe emptyList()
    }

    @Test
    fun `marking a chapter applies to every group's upload of it`() {
        MeowmiChapterGroups.otherUploadsOfSameChapter(title, 4L) shouldBe listOf(3L, 5L)
        MeowmiChapterGroups.otherUploadsOfSameChapter(title, 6L) shouldBe emptyList()
        MeowmiChapterGroups.otherUploadsOfSameChapter(title, 99L) shouldBe emptyList()
    }

    @Test
    fun `other uploads of a chapter that was read are found for marking read`() {
        val readInGamma = title.map { if (it.id == 5L) it.copy(read = true) else it }
        MeowmiChapterGroups.unreadUploadsOfReadChapters(readInGamma) shouldBe listOf(3L, 4L)
        MeowmiChapterGroups.unreadUploadsOfReadChapters(title) shouldBe emptyList()
    }

    @Test
    fun `a new upload of a chapter already read counts as read only when it is another group's`() {
        val existing = listOf(
            Upload(id = 1, number = 2.0, group = "Alpha", read = true),
            Upload(id = 2, number = 1.0, group = "Alpha"),
        )
        MeowmiChapterGroups.isNewUploadOfReadChapter(existing, 2.0, "Beta") shouldBe true
        // Same group again: may be a different chapter with a restarted number.
        MeowmiChapterGroups.isNewUploadOfReadChapter(existing, 2.0, "Alpha") shouldBe false
        // The chapter was not read, or has no recognized number.
        MeowmiChapterGroups.isNewUploadOfReadChapter(existing, 1.0, "Beta") shouldBe false
        MeowmiChapterGroups.isNewUploadOfReadChapter(existing, -1.0, "Beta") shouldBe false
    }

    @Test
    fun `the uploads folded away are every upload but the one shown`() {
        MeowmiChapterGroups.hiddenIds(title, BEST_AVAILABLE) shouldBe setOf(2L, 3L, 5L)
        MeowmiChapterGroups.hiddenIds(title, "Beta") shouldBe setOf(1L, 4L, 5L)
        // The chapter being read stays, whichever group it is from.
        MeowmiChapterGroups.hiddenIds(title, BEST_AVAILABLE, pinnedId = 5L) shouldBe setOf(2L, 3L, 4L)
        MeowmiChapterGroups.hiddenIds(title, SHOW_EVERY_UPLOAD) shouldBe emptySet()
    }

    // Regression: a new chapter uploaded by several groups was announced and downloaded once per group.
    @Test
    fun `a new chapter uploaded by several groups is one new chapter`() {
        val afterRefresh = listOf(
            Upload(id = 10, number = 4.0, group = "Gamma"),
            Upload(id = 11, number = 4.0, group = "Beta"),
            Upload(id = 12, number = 4.0, group = "Alpha"),
        ) + title
        val added = setOf(10L, 11L, 12L)
        // Alpha has the most chapters, so its upload stands for chapter 4.
        MeowmiChapterGroups.newChapterIds(afterRefresh, added, BEST_AVAILABLE) shouldBe setOf(12L)
        MeowmiChapterGroups.newChapterIds(afterRefresh, added, "Beta") shouldBe setOf(11L)
        MeowmiChapterGroups.newChapterIds(afterRefresh, added, SHOW_EVERY_UPLOAD) shouldBe added
    }

    @Test
    fun `another group's later upload of a listed chapter is not a new chapter`() {
        // Chapter 3 was listed from Alpha and Beta; Gamma uploads it later, along with a brand new chapter 4.
        val afterRefresh = listOf(
            Upload(id = 20, number = 4.0, group = "Gamma"),
            Upload(id = 21, number = 3.0, group = "Gamma"),
        ) + title
        MeowmiChapterGroups.newChapterIds(afterRefresh, setOf(20L, 21L), BEST_AVAILABLE) shouldBe setOf(20L)
        // Even when the late upload is from the group that would otherwise be shown.
        val lateAlpha = listOf(
            Upload(id = 30, number = 5.0, group = "Beta"),
            Upload(id = 31, number = 5.0, group = "Alpha"),
        ) + title
        MeowmiChapterGroups.newChapterIds(lateAlpha, setOf(31L), BEST_AVAILABLE) shouldBe emptySet()
    }

    @Test
    fun `the chosen group's upload of a listed chapter is new unless the chapter was started`() {
        val unread = listOf(
            Upload(id = 30, number = 5.0, group = "Beta"),
            Upload(id = 31, number = 5.0, group = "Gamma"),
        ) + title
        MeowmiChapterGroups.newChapterIds(unread, setOf(31L), "Gamma") shouldBe setOf(31L)
        val started = unread.map { if (it.id == 30L) it.copy(inProgress = true) else it }
        MeowmiChapterGroups.newChapterIds(started, setOf(31L), "Gamma") shouldBe emptySet()
    }

    @Test
    fun `new chapters that are not folded are all new`() {
        val afterRefresh = listOf(
            Upload(id = 40, number = 4.0, group = "Alpha"),
            // The same group twice under one number may be two chapters, so neither is dropped.
            Upload(id = 41, number = 5.0, group = "Alpha"),
            Upload(id = 42, number = 5.0, group = "Alpha"),
            Upload(id = 43, number = -1.0, group = "Beta"),
        ) + title
        val added = setOf(40L, 41L, 42L, 43L)
        MeowmiChapterGroups.newChapterIds(afterRefresh, added, BEST_AVAILABLE) shouldBe added
    }
}
