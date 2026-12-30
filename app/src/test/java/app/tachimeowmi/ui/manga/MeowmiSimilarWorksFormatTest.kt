package app.tachimeowmi.ui.manga

import app.tachimeowmi.data.SimilarWorkItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

class MeowmiSimilarWorksFormatTest {

    @Test
    fun `formatSimilarScore formats valid scores and rejects non-positive`() {
        assertNull(formatSimilarScore(null))
        assertNull(formatSimilarScore(0))
        assertNull(formatSimilarScore(-10))
        assertEquals("★ 8.6", formatSimilarScore(86))
        assertEquals("★ 7.0", formatSimilarScore(70))
        assertEquals("★ 10.0", formatSimilarScore(100))
        assertEquals("★ 10.0", formatSimilarScore(120))
    }

    @Test
    fun `formatSimilarChapters prefers positive count and falls back to status`() {
        assertEquals("200 ch", formatSimilarChapters(200, "RELEASING"))
        assertEquals("12 ch", formatSimilarChapters(12, null))
        assertEquals("Ongoing", formatSimilarChapters(null, "RELEASING"))
        assertEquals("Ongoing", formatSimilarChapters(0, "ongoing"))
        assertEquals("Finished", formatSimilarChapters(null, "FINISHED"))
        assertEquals("Hiatus", formatSimilarChapters(null, "HIATUS"))
        assertEquals("Cancelled", formatSimilarChapters(null, "CANCELLED"))
        assertEquals("Upcoming", formatSimilarChapters(null, "NOT_YET_RELEASED"))
        assertNull(formatSimilarChapters(null, null))
        assertNull(formatSimilarChapters(0, "UNKNOWN"))
    }

    @Test
    fun `formatSimilarRelation maps known labels and humanizes unknown ones`() {
        assertEquals("Prequel", formatSimilarRelation("PREQUEL"))
        assertEquals("Sequel", formatSimilarRelation("sequel"))
        assertEquals("Spin-off", formatSimilarRelation("SPIN_OFF"))
        assertEquals("Side story", formatSimilarRelation("SIDE_STORY"))
        assertEquals("Adaptation", formatSimilarRelation("ADAPTATION"))
        assertEquals("Similar", formatSimilarRelation("RECOMMENDATION"))
        assertEquals("Similar", formatSimilarRelation("SIMILAR"))
        assertEquals("Related", formatSimilarRelation(""))
        assertEquals("Other Version", formatSimilarRelation("OTHER_VERSION"))
    }

    @Test
    fun `matchSimilarWorkToLibraryId excludes hidden ids and matches normalized titles`() {
        val item = SimilarWorkItem(
            anilistId = 101,
            title = "Dungeon Meshi!",
            synonyms = listOf("Delicious in Dungeon"),
            coverUrl = null,
            averageScore = 88,
            chapters = 97,
            status = "FINISHED",
            relation = "SIMILAR",
            synopsis = null,
            tags = emptyList(),
            libraryMangaId = 999L,
        )
        val visibleIds = setOf(42L)
        val titleMap = mapOf("delicious in dungeon" to 42L)

        // Hidden ID 999L must never leak; falls back to visible synonym match 42L
        assertEquals(42L, matchSimilarWorkToLibraryId(item, visibleIds, titleMap))

        // Direct visible ID wins
        val visibleItem = item.copy(libraryMangaId = 42L)
        assertEquals(42L, matchSimilarWorkToLibraryId(visibleItem, visibleIds, emptyMap()))

        // Neither visible ID nor visible title match returns null
        assertNull(matchSimilarWorkToLibraryId(item, emptySet(), emptyMap()))
    }

    @Test
    fun `selectLastReadChapter includes partial-read marked read and prefers latest history`() {
        val ch1 = chapter(id = 1L, number = 1.0, read = true, lastPageRead = 8, dateFetchMs = 100L)
        val ch2 = chapter(id = 2L, number = 2.0, read = false, lastPageRead = 4, dateFetchMs = 200L)
        val ch3 = chapter(id = 3L, number = 3.0, read = false, lastPageRead = 0, dateFetchMs = 300L)

        val picked = selectLastReadChapter(
            chapters = listOf(ch1, ch2, ch3),
            historyReadAtByChapterId = mapOf(1L to 900L, 2L to 500L),
        )
        assertEquals(1L, picked?.id)

        // Skip chapter sitting on its final page when page count is known
        val pickedWithoutFinalPage = selectLastReadChapter(
            chapters = listOf(ch1, ch2, ch3),
            historyReadAtByChapterId = mapOf(1L to 900L, 2L to 500L),
            pageCountByChapterId = mapOf(1L to 9, 2L to 20),
        )
        assertEquals(2L, pickedWithoutFinalPage?.id)

        assertNull(
            selectLastReadChapter(
                chapters = listOf(ch3),
                historyReadAtByChapterId = emptyMap(),
            ),
        )
    }

    @Test
    fun `shouldShowContinueWhereLeftOff detects distinct resume points`() {
        val ch1Partial = chapter(id = 1L, number = 1.0, read = true, lastPageRead = 5, dateFetchMs = 100L)
        val ch1Zero = chapter(id = 1L, number = 1.0, read = false, lastPageRead = 0, dateFetchMs = 100L)
        val ch2Unread = chapter(id = 2L, number = 2.0, read = false, lastPageRead = 0, dateFetchMs = 200L)

        assertFalse(shouldShowContinueWhereLeftOff(null, ch2Unread))
        assertFalse(shouldShowContinueWhereLeftOff(ch1Zero, ch2Unread))
        assertTrue(shouldShowContinueWhereLeftOff(ch1Partial, ch2Unread))
        assertTrue(shouldShowContinueWhereLeftOff(ch1Partial, null))
        assertTrue(shouldShowContinueWhereLeftOff(ch1Partial, ch1Partial))
    }

    private fun chapter(
        id: Long,
        number: Double,
        read: Boolean,
        lastPageRead: Int,
        dateFetchMs: Long,
    ): Chapter {
        return Chapter.create().copy(
            id = id,
            mangaId = 10L,
            read = read,
            lastPageRead = lastPageRead,
            dateFetch = Instant.fromEpochMilliseconds(dateFetchMs),
            chapterNumber = number,
        )
    }
}
