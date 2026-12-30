package app.tachimeowmi.data

import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.manga.TrackerTagRow
import tachiyomi.domain.track.interactor.GetTracks
import java.util.concurrent.TimeUnit

@Execution(ExecutionMode.CONCURRENT)
class MeowmiTagFetcherTest {

    @Test
    fun `parseAniListTags filters spoilers and low ranks and orders descending by rank`() {
        val json = """
            {
              "data": {
                "Media": {
                  "title": { "romaji": "Sousou no Frieren", "english": "Frieren: Beyond Journey's End" },
                  "genres": ["Adventure", "Fantasy"],
                  "tags": [
                    { "name": "Time Skip", "rank": 92, "isMediaSpoiler": true, "isGeneralSpoiler": false },
                    { "name": "Amnesia", "rank": 80, "isMediaSpoiler": false, "isGeneralSpoiler": true },
                    { "name": "Low Rank", "rank": 54, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                    { "name": "Magic", "rank": 70, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                    { "name": "Melancholic", "rank": 88, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                    { "name": "Threshold", "rank": 55, "isMediaSpoiler": false, "isGeneralSpoiler": false }
                  ]
                }
              }
            }
        """.trimIndent()

        MeowmiTagFetcher.parseAniListTags(json) shouldBe listOf(
            "Adventure",
            "Fantasy",
            "Melancholic",
            "Magic",
            "Threshold",
        )
    }

    @Test
    fun `parseAniListTags search matches strict title and rejects unrelated spinoffs`() {
        val json = """
            {
              "data": {
                "Page": {
                  "media": [
                    {
                      "title": { "romaji": "Berserk of Gluttony", "english": "Berserk of Gluttony" },
                      "genres": ["Harem"],
                      "tags": [{ "name": "Wrong", "rank": 90, "isMediaSpoiler": false, "isGeneralSpoiler": false }]
                    },
                    {
                      "title": { "romaji": "Berserk", "english": "Berserk" },
                      "genres": ["Dark Fantasy"],
                      "tags": [{ "name": "Gore", "rank": 95, "isMediaSpoiler": false, "isGeneralSpoiler": false }]
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        MeowmiTagFetcher.parseAniListTags(json, queryTitle = "Berserk") shouldBe listOf("Dark Fantasy", "Gore")
        MeowmiTagFetcher.parseAniListTags(json, queryTitle = "Totally Different") shouldBe emptyList()
    }

    @Test
    fun `parseMangaUpdatesTags keeps genres and top 12 categories with at least 3 votes`() {
        val categories = buildList {
            add("""{"category": "Too Few", "votes": 2}""")
            for (i in 1..15) {
                add("""{"category": "Cat $i", "votes": ${i + 2}}""")
            }
        }.joinToString(",")
        val json = """
            {
              "genres": [
                { "genre": "Action" },
                { "genre": "Seinen" }
              ],
              "categories": [$categories]
            }
        """.trimIndent()

        val result = MeowmiTagFetcher.parseMangaUpdatesTags(json)
        val expected = listOf("Action", "Seinen") + (15 downTo 4).map { "Cat $it" }
        result shouldBe expected
    }

    @Test
    fun `parseJikanTags extracts genres themes and demographics and verifies search title`() {
        val directJson = """
            {
              "data": {
                "genres": [{ "name": "Drama" }],
                "themes": [{ "name": "Psychological" }],
                "demographics": [{ "name": "Seinen" }]
              }
            }
        """.trimIndent()
        MeowmiTagFetcher.parseJikanTags(directJson) shouldBe listOf("Drama", "Psychological", "Seinen")

        val searchJson = """
            {
              "data": [
                {
                  "title": "Solo Leveling: Ragnarok",
                  "genres": [{ "name": "Wrong" }]
                },
                {
                  "title": "Na Honjaman Level Up",
                  "title_english": "Solo Leveling",
                  "genres": [{ "name": "Action" }],
                  "themes": [{ "name": "Hunter" }],
                  "demographics": []
                }
              ]
            }
        """.trimIndent()
        MeowmiTagFetcher.parseJikanTags(searchJson, queryTitle = "Solo Leveling") shouldBe listOf("Action", "Hunter")
        MeowmiTagFetcher.parseJikanTags(searchJson, queryTitle = "Unrelated") shouldBe emptyList()
    }

    @Test
    fun `mergeAndNormalizeTags trims drops blanks deduplicates case-insensitively and caps at 24`() {
        val list1 = listOf("  Action ", "", "   ", "fantasy", "Sci-Fi")
        val list2 = listOf("action", "FANTASY", "Mystery")
        MeowmiTagFetcher.mergeAndNormalizeTags(list1, list2) shouldBe listOf(
            "Action",
            "fantasy",
            "Sci-Fi",
            "Mystery",
        )

        val many = (1..35).map { "Tag $it" }
        val capped = MeowmiTagFetcher.mergeAndNormalizeTags(many)
        capped.size shouldBe 24
        capped.first() shouldBe "Tag 1"
        capped.last() shouldBe "Tag 24"
    }

    @Test
    fun `encodeStringList and decodeStringList round-trip commas quotes and unicode safely`() {
        val tags = listOf("Action, Adventure", "Boys' \"Love\"", "Caf\u00E9", "Back\\Slash")
        val encoded = MeowmiTagFetcher.encodeStringList(tags)
        MeowmiTagFetcher.decodeStringList(encoded) shouldBe tags
        MeowmiTagFetcher.decodeStringList("not-json") shouldBe emptyList()
        MeowmiTagFetcher.decodeStringList("{}") shouldBe emptyList()
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `observeAllTags and observeTagsForManga map repository rows cleanly`() = runTest {
        val row = TrackerTagRow(
            mangaId = 42L,
            tagsJson = MeowmiTagFetcher.encodeStringList(listOf("Action", "Fantasy")),
            sourcesJson = MeowmiTagFetcher.encodeStringList(listOf("AniList")),
            updatedAt = 1_700_000_000_000L,
        )
        val repo = mockk<MangaRepositoryImpl>(relaxed = true)
        every { repo.observeAllTrackerTags() } returns flowOf(listOf(row))
        every { repo.observeTrackerTagsByMangaId(42L) } returns flowOf(row)
        every { repo.observeTrackerTagsByMangaId(99L) } returns flowOf(null)

        val fetcher = MeowmiTagFetcher(
            networkHelper = mockk<NetworkHelper>(relaxed = true),
            getTracks = mockk<GetTracks>(relaxed = true),
            trackerManager = mockk<TrackerManager>(relaxed = true),
            mangaRepositoryImpl = repo,
        )

        val all = fetcher.observeAllTags().first()
        all shouldBe mapOf(
            42L to TrackerTagEntry(
                mangaId = 42L,
                tags = listOf("Action", "Fantasy"),
                sources = listOf("AniList"),
                updatedAt = 1_700_000_000_000L,
            ),
        )
        fetcher.observeTagsForManga(42L).first()?.tags shouldBe listOf("Action", "Fantasy")
        fetcher.observeTagsForManga(99L).first() shouldBe null
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `fetchAndSaveTagsForLibrary skips already-tagged entries when onlyMissing is true`() = runTest {
        val repo = mockk<MangaRepositoryImpl>(relaxed = true)
        coEvery { repo.getAllTrackerTags() } returns listOf(
            TrackerTagRow(
                mangaId = 1L,
                tagsJson = MeowmiTagFetcher.encodeStringList(listOf("Action")),
                sourcesJson = MeowmiTagFetcher.encodeStringList(listOf("AniList")),
                updatedAt = 100L,
            ),
        )

        val fetcher = MeowmiTagFetcher(
            networkHelper = mockk<NetworkHelper>(relaxed = true),
            getTracks = mockk<GetTracks>(relaxed = true),
            trackerManager = mockk<TrackerManager>(relaxed = true),
            mangaRepositoryImpl = repo,
        )

        val progress = mutableListOf<Pair<Int, Int>>()
        val updated = fetcher.fetchAndSaveTagsForLibrary(
            mangas = listOf(1L to "Already Tagged", 2L to "   "),
            onlyMissing = true,
            onProgress = { completed, total -> progress += completed to total },
        )

        updated shouldBe 0
        progress shouldBe listOf(0 to 0)
        coVerify(exactly = 1) { repo.getAllTrackerTags() }
    }
}
