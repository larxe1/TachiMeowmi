package app.tachimeowmi.data

import app.tachimeowmi.ui.home.SmartShelfSort
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

class MeowmiReviewScoreFetcherTest {

    @Test
    fun `normalizeScore scales correctly and turns zero or invalid into null`() {
        MeowmiReviewScoreFetcher.normalizeScore(86.0, scale = 100) shouldBe 8.6
        MeowmiReviewScoreFetcher.normalizeScore(8.724, scale = 10) shouldBe 8.72
        MeowmiReviewScoreFetcher.normalizeScore(0.0, scale = 100).shouldBeNull()
        MeowmiReviewScoreFetcher.normalizeScore(0.0, scale = 10).shouldBeNull()
        MeowmiReviewScoreFetcher.normalizeScore(-5.0, scale = 10).shouldBeNull()
        MeowmiReviewScoreFetcher.normalizeScore(105.0, scale = 100).shouldBeNull()
        MeowmiReviewScoreFetcher.normalizeScore(Double.NaN, scale = 10).shouldBeNull()
        MeowmiReviewScoreFetcher.normalizeScore(null, scale = 10).shouldBeNull()
    }

    @Test
    fun `normalizeAndAverageScores averages only non-null sites`() {
        val aniList = ReviewSiteScore(score = 8.6, rawScore = 86.0, scale = 100)
        val mal = ReviewSiteScore(score = 8.72, rawScore = 8.72, scale = 10)
        val mu = ReviewSiteScore(score = 8.33, rawScore = 8.33, scale = 10)

        MeowmiReviewScoreFetcher.normalizeAndAverageScores(aniList, mal, mu) shouldBe 8.55
        MeowmiReviewScoreFetcher.normalizeAndAverageScores(aniList, null, mu) shouldBe 8.47
        MeowmiReviewScoreFetcher.normalizeAndAverageScores(null, null, null).shouldBeNull()
    }

    @Test
    fun `sanitizeReviewExcerpt strips spoilers markdown html and clamps length`() {
        val raw = "**Great pacing** ~!the hero dies at the end!~ and <i>sharp art</i> [link](https://example.com)."
        val cleaned = MeowmiReviewScoreFetcher.sanitizeReviewExcerpt(raw)
        cleaned shouldBe "Great pacing and sharp art link."
        cleaned?.shouldNotContain("hero dies")
        cleaned?.shouldNotContain("~!")
        cleaned?.shouldNotContain("<i>")

        val longText = "word ".repeat(100)
        val clamped = MeowmiReviewScoreFetcher.sanitizeReviewExcerpt(longText, maxLength = 260)
        requireNotNull(clamped)
        (clamped.length <= 260) shouldBe true
        clamped.endsWith("\u2026") shouldBe true

        MeowmiReviewScoreFetcher.sanitizeReviewExcerpt("~!only spoiler!~").shouldBeNull()
        MeowmiReviewScoreFetcher.sanitizeReviewExcerpt("   ").shouldBeNull()
    }

    @Test
    fun `isStrictTitleMatch requires exact normalized title without fuzzy mismatches`() {
        MeowmiReviewScoreFetcher.isStrictTitleMatch(
            queryTitle = "Chainsaw Man",
            candidateTitles = listOf("Chainsaw Man: Buddy Stories"),
        ) shouldBe false

        MeowmiReviewScoreFetcher.isStrictTitleMatch(
            queryTitle = "Chainsaw Man",
            candidateTitles = listOf("chainsaw man!"),
        ) shouldBe true

        MeowmiReviewScoreFetcher.isStrictTitleMatch(
            queryTitle = "Hunter × Hunter",
            candidateTitles = listOf("Hunter x Hunter"),
        ) shouldBe true

        MeowmiReviewScoreFetcher.isStrictTitleMatch(
            queryTitle = "Main Title",
            candidateTitles = listOf("Alt Title"),
            alternativeTitles = listOf("Alt Title"),
        ) shouldBe true
    }

    @Test
    fun `anilist parser falls back from zero averageScore to meanScore and strips review spoilers`() {
        val json = """
            {
              "data": {
                "Media": {
                  "id": 12345,
                  "siteUrl": "https://anilist.co/manga/12345",
                  "title": { "romaji": "Blue Sky", "english": "Blue Sky" },
                  "averageScore": 0,
                  "meanScore": 84,
                  "popularity": 12340,
                  "reviews": {
                    "nodes": [
                      {
                        "summary": "Solid read ~!big twist!~ overall.",
                        "score": 85,
                        "siteUrl": "https://anilist.co/review/123",
                        "user": { "name": "reader1" }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val (score, review) = MeowmiReviewScoreFetcher.parseAniListScoreResponse(
            jsonText = json,
            queryTitle = null,
            includeReview = true,
        )
        requireNotNull(score)
        score.score shouldBe 8.4
        score.rawScore shouldBe 84.0
        score.scale shouldBe 100
        score.remoteId shouldBe 12345L
        requireNotNull(review)
        review.source shouldBe "AniList"
        review.summary shouldBe "Solid read overall."
        review.rating shouldBe 85
        review.author shouldBe "reader1"
    }

    @Test
    fun `jikan and mangaupdates parsers handle unrated entries as null`() {
        val jikanZero = """{"data":{"mal_id":1,"score":0,"scored_by":0}}"""
        MeowmiReviewScoreFetcher.parseJikanScoreResponse(jikanZero, queryTitle = null).shouldBeNull()

        val jikanOk = """
            {"data":{"mal_id":678,"score":8.72,"scored_by":54000,"url":"https://myanimelist.net/manga/678"}}
        """.trimIndent()
        val mal = MeowmiReviewScoreFetcher.parseJikanScoreResponse(jikanOk, queryTitle = null)
        requireNotNull(mal)
        mal.score shouldBe 8.72
        mal.votes shouldBe 54000

        val muZero = """{"series_id":99,"bayesian_rating":0}"""
        MeowmiReviewScoreFetcher.parseMangaUpdatesSeriesScore(muZero).shouldBeNull()

        val muOk = """
            {
              "series_id": 99,
              "bayesian_rating": 8.33,
              "bayesian_rating_votes": 920,
              "url": "https://www.mangaupdates.com/series/99"
            }
        """.trimIndent()
        val mu = MeowmiReviewScoreFetcher.parseMangaUpdatesSeriesScore(muOk)
        requireNotNull(mu)
        mu.score shouldBe 8.33
        mu.votes shouldBe 920

        val muRatingVotes = """{"series_id":100,"bayesian_rating":7.9,"rating_votes":321}"""
        val muAlt = MeowmiReviewScoreFetcher.parseMangaUpdatesSeriesScore(muRatingVotes)
        requireNotNull(muAlt)
        muAlt.score shouldBe 7.9
        muAlt.votes shouldBe 321
    }

    @Test
    fun `sortScoreFor never returns zero or missing scores`() {
        val entry = MangaReviewScores(
            updatedAt = 100L,
            averageScore = 8.5,
            anilist = ReviewSiteScore(score = 0.0, rawScore = 0.0, scale = 100),
            mal = ReviewSiteScore(score = 8.7, rawScore = 8.7, scale = 10),
            mangaUpdates = null,
        )
        MeowmiReviewScoreFetcher.sortScoreFor(entry, SmartShelfSort.REVIEW_AVG) shouldBe 8.5
        MeowmiReviewScoreFetcher.sortScoreFor(entry, SmartShelfSort.REVIEW_ANILIST).shouldBeNull()
        MeowmiReviewScoreFetcher.sortScoreFor(entry, SmartShelfSort.REVIEW_MAL) shouldBe 8.7
        MeowmiReviewScoreFetcher.sortScoreFor(entry, SmartShelfSort.REVIEW_MANGA_UPDATES).shouldBeNull()
        MeowmiReviewScoreFetcher.sortScoreFor(null, SmartShelfSort.REVIEW_AVG).shouldBeNull()
    }

    @Test
    fun `cache ttl serialization honors version and expiration`() {
        val now = 1_000_000_000L
        val entry = MangaReviewScores(
            version = MeowmiReviewScoreFetcher.CACHE_VERSION,
            updatedAt = now - 1_000L,
            averageScore = 8.55,
            anilist = ReviewSiteScore(score = 8.6, rawScore = 86.0, scale = 100),
            mal = ReviewSiteScore(score = 8.5, rawScore = 8.5, scale = 10),
        )
        val encoded = MeowmiReviewScoreFetcher.encodeEntry(entry)
        MeowmiReviewScoreFetcher.decodeEntry(encoded, nowMs = now) shouldBe entry
        MeowmiReviewScoreFetcher.decodeEntry(
            encoded,
            nowMs = now + MeowmiReviewScoreFetcher.CACHE_TTL_MS,
        ).shouldBeNull()

        val staleVersion = entry.copy(version = 99)
        MeowmiReviewScoreFetcher.decodeEntry(
            MeowmiReviewScoreFetcher.encodeEntry(staleVersion),
            nowMs = now,
        ).shouldBeNull()
    }
}
