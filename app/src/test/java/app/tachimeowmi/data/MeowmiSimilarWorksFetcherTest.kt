package app.tachimeowmi.data

import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import java.util.concurrent.TimeUnit

@Execution(ExecutionMode.CONCURRENT)
class MeowmiSimilarWorksFetcherTest {

    @Test
    fun `parseSimilarWorks filters adult non-manga seed dedups maps relations cleans html and caps tags`() {
        val rawJson = """
            {
              "data": {
                "Media": {
                  "id": 100,
                  "type": "MANGA",
                  "isAdult": false,
                  "title": { "english": "Seed Manga", "romaji": "Seed Romaji" },
                  "relations": {
                    "edges": [
                      {
                        "relationType": "PREQUEL",
                        "node": {
                          "id": 101,
                          "type": "MANGA",
                          "format": "MANGA",
                          "status": "FINISHED",
                          "chapters": 24,
                          "averageScore": 86,
                          "isAdult": false,
                          "description": "<p>First <i>story</i> &amp; more.<br><script>alert(1)</script></p>",
                          "coverImage": {
                            "large": "https://img.example/101.jpg",
                            "medium": "https://img.example/101s.jpg"
                          },
                          "genres": ["Action", "Fantasy"],
                          "tags": [
                            { "name": "Spoiler Tag", "rank": 99, "isMediaSpoiler": true, "isGeneralSpoiler": false },
                            {
                              "name": "General Spoiler",
                              "rank": 95,
                              "isMediaSpoiler": false,
                              "isGeneralSpoiler": true
                            },
                            { "name": "Low Rank", "rank": 54, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                            { "name": "Magic", "rank": 90, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                            { "name": "Swordplay", "rank": 85, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                            { "name": "Demons", "rank": 80, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                            { "name": "Adventure", "rank": 75, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                            { "name": "Drama", "rank": 70, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                            { "name": "War", "rank": 65, "isMediaSpoiler": false, "isGeneralSpoiler": false },
                            { "name": "Extra Tag", "rank": 60, "isMediaSpoiler": false, "isGeneralSpoiler": false }
                          ],
                          "title": { "english": "Seed Prequel", "romaji": "Seed Zero", "native": "シード零" },
                          "synonyms": ["Zero", "seed prequel"]
                        }
                      },
                      {
                        "relationType": "ADAPTATION",
                        "node": {
                          "id": 102,
                          "type": "ANIME",
                          "isAdult": false,
                          "title": { "english": "Seed Anime" }
                        }
                      },
                      {
                        "relationType": "SPIN_OFF",
                        "node": {
                          "id": 103,
                          "type": "MANGA",
                          "isAdult": true,
                          "title": { "english": "Adult Spinoff" }
                        }
                      },
                      {
                        "relationType": "SEQUEL",
                        "node": {
                          "id": 100,
                          "type": "MANGA",
                          "isAdult": false,
                          "title": { "english": "Self Reference" }
                        }
                      },
                      {
                        "relationType": "SIDE_STORY",
                        "node": {
                          "id": 104,
                          "type": "MANGA",
                          "isAdult": false,
                          "title": { "romaji": "Side Story Romaji" }
                        }
                      }
                    ]
                  },
                  "recommendations": {
                    "nodes": [
                      {
                        "mediaRecommendation": {
                          "id": 101,
                          "type": "MANGA",
                          "isAdult": false,
                          "title": { "english": "Duplicate Prequel" }
                        }
                      },
                      {
                        "mediaRecommendation": {
                          "id": 105,
                          "type": "MANGA",
                          "isAdult": false,
                          "coverImage": { "medium": "https://img.example/105m.jpg" },
                          "averageScore": 81,
                          "chapters": 60,
                          "status": "RELEASING",
                          "description": "A &quot;great&quot; tale &#x2014; worth reading.",
                          "title": { "english": "Similar Manga" },
                          "genres": ["Mystery"],
                          "tags": []
                        }
                      },
                      {
                        "mediaRecommendation": {
                          "id": 106,
                          "type": "MANGA",
                          "title": { "english": "Missing isAdult" }
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()

        val result = MeowmiSimilarWorksFetcher.parseSimilarWorks(
            rawJson = rawJson,
            seedTitle = "Seed Manga",
            directId = 100,
        )

        result.shouldHaveSize(3)
        result[0] shouldBe SimilarWorkItem(
            anilistId = 101,
            title = "Seed Prequel",
            synonyms = listOf("Seed Zero", "シード零", "Zero"),
            coverUrl = "https://img.example/101.jpg",
            averageScore = 86,
            chapters = 24,
            status = "FINISHED",
            relation = "Prequel",
            synopsis = "First story & more.",
            tags = listOf("Action", "Fantasy", "Magic", "Swordplay", "Demons", "Adventure", "Drama", "War"),
        )
        result[1].anilistId shouldBe 104
        result[1].relation shouldBe "Side story"
        result[1].title shouldBe "Side Story Romaji"

        result[2].anilistId shouldBe 105
        result[2].relation shouldBe "Similar"
        result[2].coverUrl shouldBe "https://img.example/105m.jpg"
        result[2].synopsis shouldBe "A \"great\" tale \u2014 worth reading."
    }

    @Test
    fun `parseSimilarWorks maps all relation labels and caps output at 16 items`() {
        val relationTypes = listOf("PREQUEL", "SEQUEL", "SPIN_OFF", "SIDE_STORY", "ALTERNATIVE", "PARENT", "SUMMARY")
        val edges = relationTypes.mapIndexed { idx, rel ->
            """
                {
                  "relationType": "$rel",
                  "node": {
                    "id": ${200 + idx},
                    "type": "MANGA",
                    "isAdult": false,
                    "title": { "english": "Rel $idx" }
                  }
                }
            """.trimIndent()
        }.joinToString(",")
        val recs = (1..15).joinToString(",") { idx ->
            """
                {
                  "mediaRecommendation": {
                    "id": ${300 + idx},
                    "type": "MANGA",
                    "isAdult": false,
                    "title": { "english": "Rec $idx" }
                  }
                }
            """.trimIndent()
        }
        val json = """
            {
              "data": {
                "Media": {
                  "id": 1,
                  "type": "MANGA",
                  "isAdult": false,
                  "relations": { "edges": [$edges] },
                  "recommendations": { "nodes": [$recs] }
                }
              }
            }
        """.trimIndent()

        val result = MeowmiSimilarWorksFetcher.parseSimilarWorks(json, seedTitle = "Seed", directId = 1)
        result.shouldHaveSize(16)
        result.take(7).map { it.relation } shouldBe listOf(
            "Prequel",
            "Sequel",
            "Spin-off",
            "Side story",
            "Alternative",
            "Parent story",
            "Summary",
        )
        result.drop(7).all { it.relation == "Similar" } shouldBe true
    }

    @Test
    fun `parseSimilarWorks search requires strict normalized title match and rejects adult seeds`() {
        val json = """
            {
              "data": {
                "Page": {
                  "media": [
                    {
                      "id": 10,
                      "type": "MANGA",
                      "isAdult": false,
                      "title": { "english": "Berserk of Gluttony" },
                      "relations": {
                        "edges": [
                          {
                            "relationType": "SEQUEL",
                            "node": { "id": 11, "type": "MANGA", "isAdult": false, "title": { "english": "Wrong" } }
                          }
                        ]
                      }
                    },
                    {
                      "id": 20,
                      "type": "MANGA",
                      "isAdult": false,
                      "title": { "english": "Berserk" },
                      "relations": {
                        "edges": [
                          {
                            "relationType": "SIDE_STORY",
                            "node": { "id": 21, "type": "MANGA", "isAdult": false, "title": { "english": "Right" } }
                          }
                        ]
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val matched = MeowmiSimilarWorksFetcher.parseSimilarWorks(json, seedTitle = "Berserk")
        matched.map { it.title } shouldBe listOf("Right")
        MeowmiSimilarWorksFetcher.parseSimilarWorks(json, seedTitle = "Completely Different").shouldBeEmpty()

        val adultSeedJson = """
            {
              "data": {
                "Media": {
                  "id": 50,
                  "type": "MANGA",
                  "isAdult": true,
                  "relations": {
                    "edges": [
                      {
                        "relationType": "SEQUEL",
                        "node": { "id": 51, "type": "MANGA", "isAdult": false, "title": { "english": "Nope" } }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        MeowmiSimilarWorksFetcher.parseSimilarWorks(adultSeedJson, seedTitle = "Any", directId = 50).shouldBeEmpty()
    }

    @Test
    fun `parseSimilarWorks caps long descriptions near 360 characters`() {
        val longDesc = "word ".repeat(120).trim()
        val json = """
            {
              "data": {
                "Media": {
                  "id": 1,
                  "type": "MANGA",
                  "isAdult": false,
                  "recommendations": {
                    "nodes": [
                      {
                        "mediaRecommendation": {
                          "id": 2,
                          "type": "MANGA",
                          "isAdult": false,
                          "title": { "english": "Long Synopsis" },
                          "description": "$longDesc"
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()

        val result = MeowmiSimilarWorksFetcher.parseSimilarWorks(json, seedTitle = "Seed", directId = 1)
        result.shouldHaveSize(1)
        val synopsis = result[0].synopsis!!
        (synopsis.length <= 360) shouldBe true
        synopsis.endsWith("\u2026") shouldBe true
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `fetchSimilarWorks returns empty immediately in global incognito or for vault manga`() = runTest {
        val networkHelper = mockk<NetworkHelper>()
        every { networkHelper.client } returns OkHttpClient()
        val incognitoPref = mockk<Preference<Boolean>>()
        val basePreferences = mockk<BasePreferences>()
        every { basePreferences.incognitoMode } returns incognitoPref
        every { incognitoPref.get() } returns true

        val shelfRepo = mockk<MeowmiShelfRepository>()
        every { shelfRepo.hiddenCategoryIds() } returns setOf(9L)

        val getManga = mockk<GetManga>()
        val getIncognitoState = mockk<GetIncognitoState>()
        val getCategories = mockk<GetCategories>()

        val fetcher = MeowmiSimilarWorksFetcher(
            networkHelper = networkHelper,
            getTracks = mockk<GetTracks>(relaxed = true),
            trackerManager = mockk<TrackerManager>(relaxed = true),
            getLibraryManga = mockk<GetLibraryManga>(relaxed = true),
            getCategories = getCategories,
            meowmiShelfRepository = shelfRepo,
            basePreferences = basePreferences,
            getIncognitoState = getIncognitoState,
            getManga = getManga,
        )

        fetcher.fetchSimilarWorks(mangaId = 1L, title = "Secret", anilistId = 123).shouldBeEmpty()

        every { incognitoPref.get() } returns false
        val manga = mockk<Manga>()
        every { manga.source } returns 7L
        coEvery { getManga.await(1L) } returns manga
        coEvery { getIncognitoState.await(7L) } returns false
        coEvery { getCategories.await(1L) } returns listOf(
            Category(id = 9L, name = "Vault", order = 0L, flags = 0L),
        )

        fetcher.fetchSimilarWorks(mangaId = 1L, title = "Vault Title", anilistId = 123).shouldBeEmpty()

        coEvery { getIncognitoState.await(7L) } returns true
        fetcher.fetchSimilarWorks(mangaId = 1L, title = "Incognito Source", anilistId = 123).shouldBeEmpty()
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `fetchSimilarWorks caches responses sends no cookies and excludes vault library matches`() = runTest {
        var requestCount = 0
        var seenCookie: String? = null
        val responseBody = """
            {
              "data": {
                "Media": {
                  "id": 100,
                  "type": "MANGA",
                  "isAdult": false,
                  "recommendations": {
                    "nodes": [
                      {
                        "mediaRecommendation": {
                          "id": 201,
                          "type": "MANGA",
                          "isAdult": false,
                          "title": { "english": "Visible Match" },
                          "synonyms": ["VM"]
                        }
                      },
                      {
                        "mediaRecommendation": {
                          "id": 202,
                          "type": "MANGA",
                          "isAdult": false,
                          "title": { "english": "Vault Match" }
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    requestCount++
                    seenCookie = chain.request().header("Cookie")
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(responseBody.toResponseBody("application/json".toMediaType()))
                        .build()
                },
            )
            .build()

        val networkHelper = mockk<NetworkHelper>()
        every { networkHelper.client } returns client
        val incognitoPref = mockk<Preference<Boolean>>()
        val basePreferences = mockk<BasePreferences>()
        every { basePreferences.incognitoMode } returns incognitoPref
        every { incognitoPref.get() } returns false

        val shelfRepo = mockk<MeowmiShelfRepository>()
        every { shelfRepo.hiddenCategoryIds() } returns setOf(9L)

        val getManga = mockk<GetManga>()
        val seedManga = mockk<Manga>()
        every { seedManga.source } returns 1L
        coEvery { getManga.await(10L) } returns seedManga

        val getIncognitoState = mockk<GetIncognitoState>()
        coEvery { getIncognitoState.await(1L) } returns false

        val getCategories = mockk<GetCategories>()
        coEvery { getCategories.await(10L) } returns listOf(
            Category(id = 1L, name = "Reading", order = 0L, flags = 0L),
        )

        val visibleEntry = mockk<LibraryManga>()
        val visibleManga = mockk<Manga>()
        every { visibleManga.id } returns 501L
        every { visibleManga.title } returns "Visible Match"
        every { visibleEntry.manga } returns visibleManga
        every { visibleEntry.categories } returns listOf(1L)

        val vaultEntry = mockk<LibraryManga>()
        val vaultManga = mockk<Manga>()
        every { vaultManga.id } returns 502L
        every { vaultManga.title } returns "Vault Match"
        every { vaultEntry.manga } returns vaultManga
        every { vaultEntry.categories } returns listOf(9L)

        val getLibraryManga = mockk<GetLibraryManga>()
        coEvery { getLibraryManga.await() } returns listOf(visibleEntry, vaultEntry)

        val fetcher = MeowmiSimilarWorksFetcher(
            networkHelper = networkHelper,
            getTracks = mockk<GetTracks>(relaxed = true),
            trackerManager = mockk<TrackerManager>(relaxed = true),
            getLibraryManga = getLibraryManga,
            getCategories = getCategories,
            meowmiShelfRepository = shelfRepo,
            basePreferences = basePreferences,
            getIncognitoState = getIncognitoState,
            getManga = getManga,
        )

        val first = fetcher.fetchSimilarWorks(mangaId = 10L, title = "Seed", anilistId = 100)
        val second = fetcher.fetchSimilarWorks(mangaId = 10L, title = "Seed", anilistId = 100)

        requestCount shouldBe 1
        seenCookie shouldBe null
        first.map { it.anilistId to it.libraryMangaId } shouldBe listOf(201 to 501L, 202 to null)
        second.map { it.anilistId to it.libraryMangaId } shouldBe listOf(201 to 501L, 202 to null)
    }
}
