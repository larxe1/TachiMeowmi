package eu.kanade.presentation.library.components

import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.data.ReviewSiteScore
import app.tachimeowmi.ui.home.SmartShelfSort
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class LibraryScoreBadgeTest {

    private fun sampleScores(
        average: Double? = 8.4,
        anilist: Double? = 8.2,
        mal: Double? = 8.7,
        mangaUpdates: Double? = 8.3,
        mangadex: Double? = 8.8,
    ): MangaReviewScores {
        return MangaReviewScores(
            updatedAt = 100L,
            averageScore = average,
            anilist = anilist?.let { ReviewSiteScore(score = it, rawScore = it * 10, scale = 100) },
            mal = mal?.let { ReviewSiteScore(score = it, rawScore = it, scale = 10) },
            mangaUpdates = mangaUpdates?.let { ReviewSiteScore(score = it, rawScore = it, scale = 10) },
            mangadex = mangadex?.let { ReviewSiteScore(score = it, rawScore = it, scale = 10) },
        )
    }

    @Test
    fun `formatReviewScoreBadge uses average score with star prefix for null and non-site sorts`() {
        val scores = sampleScores(average = 8.4)
        val expected = "\u2605 8.4" to "Average review score: 8.4 / 10"

        formatReviewScoreBadge(scores, sort = null) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.LIBRARY_DEFAULT) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.LAST_READ) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.LAST_UPDATED) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.ALPHABETICAL) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.UNREAD_COUNT) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.TOTAL_CHAPTERS) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.DATE_ADDED) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.DOWNLOADED) shouldBe expected
        formatReviewScoreBadge(scores, sort = SmartShelfSort.REVIEW_AVG) shouldBe expected
    }

    @Test
    fun `formatReviewScoreBadge formats whole numbers to one decimal place`() {
        formatReviewScoreBadge(sampleScores(average = 8.0)) shouldBe ("\u2605 8.0" to "Average review score: 8.0 / 10")
    }

    @Test
    fun `formatReviewScoreBadge uses site prefix and score for each review site sort`() {
        val scores = sampleScores()

        formatReviewScoreBadge(scores, sort = SmartShelfSort.REVIEW_MANGADEX) shouldBe
            ("MD 8.8" to "MangaDex score: 8.8 / 10")
        formatReviewScoreBadge(scores, sort = SmartShelfSort.REVIEW_ANILIST) shouldBe
            ("AL 8.2" to "AniList score: 8.2 / 10")
        formatReviewScoreBadge(scores, sort = SmartShelfSort.REVIEW_MAL) shouldBe
            ("MAL 8.7" to "MyAnimeList score: 8.7 / 10")
        formatReviewScoreBadge(scores, sort = SmartShelfSort.REVIEW_MANGA_UPDATES) shouldBe
            ("MU 8.3" to "MangaUpdates score: 8.3 / 10")
    }

    @Test
    fun `formatReviewScoreBadge returns null for missing zero negative or non-finite scores`() {
        formatReviewScoreBadge(scores = null).shouldBeNull()
        formatReviewScoreBadge(sampleScores(average = null)).shouldBeNull()
        formatReviewScoreBadge(sampleScores(average = 0.0)).shouldBeNull()
        formatReviewScoreBadge(sampleScores(average = -2.5)).shouldBeNull()
        formatReviewScoreBadge(sampleScores(average = Double.NaN)).shouldBeNull()
        formatReviewScoreBadge(sampleScores(average = Double.POSITIVE_INFINITY)).shouldBeNull()
        formatReviewScoreBadge(sampleScores(mangadex = null), sort = SmartShelfSort.REVIEW_MANGADEX).shouldBeNull()
        formatReviewScoreBadge(sampleScores(anilist = 0.0), sort = SmartShelfSort.REVIEW_ANILIST).shouldBeNull()
        formatReviewScoreBadge(sampleScores(mal = -1.0), sort = SmartShelfSort.REVIEW_MAL).shouldBeNull()
        formatReviewScoreBadge(
            sampleScores(mangaUpdates = Double.NaN),
            sort = SmartShelfSort.REVIEW_MANGA_UPDATES,
        ).shouldBeNull()
    }
}
