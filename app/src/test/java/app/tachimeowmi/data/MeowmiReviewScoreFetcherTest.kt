package app.tachimeowmi.data

import app.tachimeowmi.ui.home.SmartShelfSort
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.test.runTest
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

    @Test
    fun `partial entries use 24h ttl while full entries use 7d ttl`() {
        val now = 2_000_000_000L
        val partialEntry = MangaReviewScores(
            updatedAt = now,
            averageScore = 8.4,
            mangadex = ReviewSiteScore(
                score = 8.4,
                rawScore = 8.4,
                scale = 10,
                remoteKey = "11111111-2222-3333-4444-555555555555",
            ),
            partial = true,
        )
        val encodedPartial = MeowmiReviewScoreFetcher.encodeEntry(partialEntry)
        MeowmiReviewScoreFetcher.decodeEntry(
            encodedPartial,
            nowMs = now + MeowmiReviewScoreFetcher.PARTIAL_CACHE_TTL_MS - 1L,
        ) shouldBe partialEntry
        MeowmiReviewScoreFetcher.decodeEntry(
            encodedPartial,
            nowMs = now + MeowmiReviewScoreFetcher.PARTIAL_CACHE_TTL_MS,
        ).shouldBeNull()

        val fullEntry = partialEntry.copy(partial = false)
        val encodedFull = MeowmiReviewScoreFetcher.encodeEntry(fullEntry)
        MeowmiReviewScoreFetcher.decodeEntry(
            encodedFull,
            nowMs = now + MeowmiReviewScoreFetcher.PARTIAL_CACHE_TTL_MS,
        ) shouldBe fullEntry
        MeowmiReviewScoreFetcher.decodeEntry(
            encodedFull,
            nowMs = now + MeowmiReviewScoreFetcher.CACHE_TTL_MS,
        ).shouldBeNull()
    }

    @Test
    fun `legacy cached json without mangadex or partial deserializes cleanly`() {
        val v1PreMangaDexJson = """
            {
              "version": 1,
              "updatedAt": 1000,
              "averageScore": 8.2,
              "anilist": { "score": 8.2, "rawScore": 82.0, "scale": 100, "remoteId": 42 }
            }
        """.trimIndent()
        MeowmiReviewScoreFetcher.decodeEntry(v1PreMangaDexJson).shouldBeNull()

        val v2Json = """
            {
              "version": 2,
              "updatedAt": 1000,
              "averageScore": 8.2,
              "anilist": { "score": 8.2, "rawScore": 82.0, "scale": 100, "remoteId": 42 }
            }
        """.trimIndent()
        val decoded = MeowmiReviewScoreFetcher.decodeEntry(v2Json)
        requireNotNull(decoded)
        decoded.mangadex.shouldBeNull()
        decoded.partial shouldBe false
        decoded.anilist?.remoteKey.shouldBeNull()
    }

    @Test
    fun `schema version 2 invalidates stale v1 unrated and pre-mangadex entries but keeps v2 unrated`() {
        val now = 3_000_000_000L
        val mdScore = ReviewSiteScore(
            score = 8.4,
            rawScore = 8.4,
            scale = 10,
            remoteKey = "11111111-2222-3333-4444-555555555555",
        )

        MeowmiReviewScoreFetcher.CURRENT_SCHEMA_VERSION shouldBe 2

        val v1Unrated = MangaReviewScores(
            version = 1,
            updatedAt = now,
            averageScore = null,
            mangadex = null,
        )
        MeowmiReviewScoreFetcher.isCacheValid(v1Unrated, now) shouldBe false
        MeowmiReviewScoreFetcher.decodeEntry(MeowmiReviewScoreFetcher.encodeEntry(v1Unrated), now).shouldBeNull()

        val v1PreMangaDex = MangaReviewScores(
            version = 1,
            updatedAt = now,
            averageScore = 8.3,
            anilist = ReviewSiteScore(score = 8.3, rawScore = 83.0, scale = 100),
            mangadex = null,
        )
        MeowmiReviewScoreFetcher.isCacheValid(v1PreMangaDex, now) shouldBe false
        MeowmiReviewScoreFetcher.decodeEntry(MeowmiReviewScoreFetcher.encodeEntry(v1PreMangaDex), now).shouldBeNull()

        val v1WithMangaDex = MangaReviewScores(
            version = 1,
            updatedAt = now,
            averageScore = 8.4,
            mangadex = mdScore,
        )
        MeowmiReviewScoreFetcher.isCacheValid(v1WithMangaDex, now) shouldBe true

        val v2Unrated = MangaReviewScores(
            version = MeowmiReviewScoreFetcher.CURRENT_SCHEMA_VERSION,
            updatedAt = now,
            averageScore = null,
            mangadex = null,
        )
        MeowmiReviewScoreFetcher.isCacheValid(v2Unrated, now) shouldBe true
        MeowmiReviewScoreFetcher.decodeEntry(MeowmiReviewScoreFetcher.encodeEntry(v2Unrated), now) shouldBe v2Unrated
    }

    @Test
    fun `isScoreTitleMatch accepts safe subtitle honorific and romaji variants and rejects false positives`() {
        // Real accepted cases
        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "An Introvert's Hookup Hiccups",
            candidate = "An Introvert's Hookup Hiccups: This Gyaru Is Head Over Heels for Me!",
        ) shouldBe true

        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "Did You Think You Could Live Normally Even in a World With a 1:5 Male-To-Female Ratio?!",
            candidate = "Did You Think You Could Live Normally Even in a World With a 1:5 Male-to-Female Ratio?: " +
                "When Deeply Intense Feelings...",
        ) shouldBe true

        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "Tell Me You Like Me More Than Nanami-san",
            candidate = "Tell Me You Like Me More Than Nanami-chan",
        ) shouldBe true

        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "Kimi to Sakura no Hanataba o",
            candidate = "Kimi to Sakura no Hanataba wo",
        ) shouldBe true

        // Symmetric direction + other delimiters
        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "An Introvert's Hookup Hiccups: Extra Edition",
            candidate = "An Introvert's Hookup Hiccups",
        ) shouldBe true

        // False positives that MUST be rejected
        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "Berserk",
            candidate = "Berserk of Gluttony",
        ) shouldBe false

        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "Berserk",
            candidate = "Berserk: The Golden Age",
        ) shouldBe false

        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "Solo Leveling",
            candidate = "Solo Leveling: Ragnarok",
        ) shouldBe false

        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "One Piece",
            candidate = "One Piece: Red",
        ) shouldBe false

        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "Kingdom",
            candidate = "Kingdom Hearts",
        ) shouldBe false

        // Short strings must not pass honorific/romaji variant matching
        MeowmiReviewScoreFetcher.isScoreTitleMatch(
            query = "A B-san",
            candidate = "A B-chan",
        ) shouldBe false
    }

    @Test
    fun `mangaupdates search candidates and detail associated matching work even when unrated`() {
        val searchJson = """
            {
              "results": [
                { "record": { "series_id": 111, "title": "Kimi to Sakura no Hanataba o" } },
                { "record": { "series_id": 222, "title": "Unrelated Series" } },
                { "record": { "series_id": 333, "title": "Third Result" } }
              ]
            }
        """.trimIndent()
        val query = "A Bouquet of Cherry Blossoms for You"
        MeowmiReviewScoreFetcher.parseMangaUpdatesSearchBestId(searchJson, query).shouldBeNull()
        MeowmiReviewScoreFetcher.parseMangaUpdatesSearchCandidateIds(searchJson) shouldBe listOf(111L, 222L)

        val detailJson = """
            {
              "series_id": 111,
              "title": "Kimi to Sakura no Hanataba o",
              "associated": [
                { "title": "Kimi to Sakura no Hanataba o" },
                { "title": "A Bouquet of Cherry Blossoms for You" },
                { "title": "Kimi to Sakura no Hanataba wo" }
              ],
              "bayesian_rating": 0
            }
        """.trimIndent()
        val detail = MeowmiReviewScoreFetcher.parseMangaUpdatesSeriesDetail(detailJson)
        requireNotNull(detail)
        detail.seriesId shouldBe 111L
        detail.title shouldBe "Kimi to Sakura no Hanataba o"
        detail.associatedTitles shouldBe listOf(
            "A Bouquet of Cherry Blossoms for You",
            "Kimi to Sakura no Hanataba wo",
        )
        detail.score.shouldBeNull()
        MeowmiReviewScoreFetcher.isMangaUpdatesDetailTitleMatch(detail, query) shouldBe true
        MeowmiReviewScoreFetcher.isMangaUpdatesDetailTitleMatch(detail, "Totally Different") shouldBe false
    }

    @Test
    fun `phase c cross-bridge searches mangadex using mu canonical title and backfills stats al and mal`() = runTest {
        val uuid = "b2c3d4e5-f6a7-8901-bcde-f12345678901"
        val muMatch = MangaUpdatesFetchResult(
            score = ReviewSiteScore(score = 8.1, rawScore = 8.1, scale = 10, remoteId = 111L),
            seriesId = 111L,
            discoveredPrimaryTitle = "Kimi to Sakura no Hanataba o",
            discoveredAltTitles = listOf(
                "A Bouquet of Cherry Blossoms for You",
                "Kimi to Sakura no Hanataba wo",
            ),
        )
        val queries = MeowmiReviewScoreFetcher.buildPhaseCMangaDexQueries(
            originalTitle = "A Bouquet of Cherry Blossoms for You",
            discoveredPrimaryTitle = muMatch.discoveredPrimaryTitle,
            discoveredAltTitles = muMatch.discoveredAltTitles,
        )
        queries shouldBe listOf("Kimi to Sakura no Hanataba o", "Kimi to Sakura no Hanataba wo")

        val mdSearchJson = """
            {
              "data": [
                {
                  "id": "$uuid",
                  "attributes": {
                    "title": { "ja-ro": "Kimi to Sakura no Hanataba wo" },
                    "altTitles": [],
                    "links": { "al": "55555", "mal": "77777" }
                  }
                }
              ]
            }
        """.trimIndent()
        val mdStats = ReviewSiteScore(score = 8.6, rawScore = 8.6, scale = 10, remoteKey = uuid)
        val alScore = ReviewSiteScore(score = 8.2, rawScore = 82.0, scale = 100, remoteId = 55555L)
        val malScore = ReviewSiteScore(score = 8.4, rawScore = 8.4, scale = 10, remoteId = 77777L)
        val searchedQueries = mutableListOf<String>()
        var fetchedAlId: Long? = null
        var fetchedMalId: Long? = null

        val outcome = MeowmiReviewScoreFetcher.runPhaseCCrossBridge(
            originalTitle = "A Bouquet of Cherry Blossoms for You",
            muMatch = muMatch,
            needsAniList = true,
            needsMal = true,
            searchMangaDex = { query, matchTitles ->
                searchedQueries.add(query)
                val parsed = MeowmiReviewScoreFetcher.parseMangaDexMetadataResponse(
                    jsonText = mdSearchJson,
                    queryTitle = matchTitles.first(),
                    alternativeTitles = matchTitles.drop(1),
                )
                SiteFetchResult(parsed, hostOk = true, hostFailedOrSkipped = false)
            },
            fetchStats = { id ->
                id shouldBe uuid
                SiteFetchResult(mdStats, hostOk = true, hostFailedOrSkipped = false)
            },
            fetchAniListById = { id, _ ->
                fetchedAlId = id
                SiteFetchResult(alScore to null, hostOk = true, hostFailedOrSkipped = false)
            },
            fetchJikanById = { id, _ ->
                fetchedMalId = id
                SiteFetchResult(malScore, hostOk = true, hostFailedOrSkipped = false)
            },
        )

        searchedQueries shouldBe listOf("Kimi to Sakura no Hanataba o")
        outcome.searchHostOk shouldBe true
        outcome.searchHostFailedOrSkipped shouldBe false
        outcome.mdStats?.value shouldBe mdStats
        outcome.anilist?.value?.first shouldBe alScore
        outcome.mal?.value shouldBe malScore
        fetchedAlId shouldBe 55555L
        fetchedMalId shouldBe 77777L
    }

    @Test
    fun `mangadex uuid extraction and base36 mangaupdates link parsing work`() {
        val uuid = "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
        MeowmiReviewScoreFetcher.extractMangaDexUuid("https://mangadex.org/title/$uuid/sample-slug") shouldBe uuid
        MeowmiReviewScoreFetcher.extractMangaDexUuid("/manga/$uuid") shouldBe uuid
        MeowmiReviewScoreFetcher.extractMangaDexUuid(uuid.uppercase()) shouldBe uuid
        MeowmiReviewScoreFetcher.extractMangaDexUuid("https://example.com/other/123").shouldBeNull()

        MeowmiReviewScoreFetcher.parseMangaUpdatesLinkId("99999") shouldBe 99999L
        MeowmiReviewScoreFetcher.parseMangaUpdatesLinkId("6852zo6") shouldBe "6852zo6".toLong(36)
        MeowmiReviewScoreFetcher.parseMangaUpdatesLinkId("0").shouldBeNull()
        MeowmiReviewScoreFetcher.parseMangaUpdatesLinkId("bad-id!").shouldBeNull()
    }

    @Test
    fun `mangadex metadata stats and 4-site average work cleanly`() {
        val uuid = "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
        val searchJson = """
            {
              "data": [
                {
                  "id": "00000000-0000-0000-0000-000000000000",
                  "attributes": {
                    "title": { "en": "Blue Sky: Side Story" },
                    "altTitles": [],
                    "links": { "al": "1" }
                  }
                },
                {
                  "id": "$uuid",
                  "attributes": {
                    "title": { "en": "Blue Sky" },
                    "altTitles": [
                      { "ko-ro": "Pureun Haneul" },
                      { "ja": "青い空" }
                    ],
                    "links": { "al": "12345", "mal": "678", "mu": "6852zo6" }
                  }
                }
              ]
            }
        """.trimIndent()
        val meta = MeowmiReviewScoreFetcher.parseMangaDexMetadataResponse(searchJson, queryTitle = "Blue Sky")
        requireNotNull(meta)
        meta.uuid shouldBe uuid
        meta.anilistId shouldBe 12345L
        meta.malId shouldBe 678L
        meta.mangaUpdatesId shouldBe "6852zo6".toLong(36)
        meta.altTitles shouldBe listOf("Blue Sky", "Pureun Haneul")

        val statsJson = """
            {
              "statistics": {
                "$uuid": {
                  "rating": { "average": 8.5, "bayesian": 8.81 },
                  "follows": 4356
                }
              }
            }
        """.trimIndent()
        val md = MeowmiReviewScoreFetcher.parseMangaDexStatsResponse(statsJson, uuid)
        requireNotNull(md)
        md.score shouldBe 8.81
        md.votes shouldBe 4356
        md.remoteKey shouldBe uuid
        md.remoteId.shouldBeNull()
        md.url shouldBe "https://mangadex.org/title/$uuid"

        val fallbackStats = """
            {
              "statistics": {
                "$uuid": {
                  "rating": { "average": 8.15, "bayesian": 0 },
                  "follows": 120
                }
              }
            }
        """.trimIndent()
        MeowmiReviewScoreFetcher.parseMangaDexStatsResponse(fallbackStats, uuid)?.score shouldBe 8.15

        val aniList = ReviewSiteScore(score = 8.0, rawScore = 80.0, scale = 100)
        val mal = ReviewSiteScore(score = 8.2, rawScore = 8.2, scale = 10)
        val mu = ReviewSiteScore(score = 8.4, rawScore = 8.4, scale = 10)
        MeowmiReviewScoreFetcher.normalizeAndAverageScores(aniList, mal, mu, md) shouldBe 8.35

        val scores = MangaReviewScores(
            updatedAt = 100L,
            averageScore = 8.35,
            anilist = aniList,
            mal = mal,
            mangaUpdates = mu,
            mangadex = md,
        )
        MeowmiReviewScoreFetcher.sortScoreFor(scores, SmartShelfSort.REVIEW_MANGADEX) shouldBe 8.81
    }

    @Test
    fun `circuit breaker opens after two failures resets on success and closes after duration`() {
        var now = 1_000L
        val breaker = HostCircuitBreaker(
            failureThreshold = 2,
            openDurationMs = 300_000L,
            nowMs = { now },
        )
        val host = "api.jikan.moe"

        breaker.isOpen(host) shouldBe false
        breaker.recordFailure(host)
        breaker.isOpen(host) shouldBe false

        // Success resets consecutive count.
        breaker.recordSuccess(host)
        breaker.recordFailure(host)
        breaker.isOpen(host) shouldBe false

        // Second consecutive failure opens circuit for 5 minutes.
        breaker.recordFailure(host)
        breaker.isOpen(host) shouldBe true

        now += 299_999L
        breaker.isOpen(host) shouldBe true

        now += 1L
        breaker.isOpen(host) shouldBe false
    }
}
