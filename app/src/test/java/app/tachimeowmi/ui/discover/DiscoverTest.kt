package app.tachimeowmi.ui.discover

import app.tachimeowmi.data.DownloadMode
import app.tachimeowmi.data.UnifiedWork
import app.tachimeowmi.data.WorkSourceLink
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.domain.extension.model.ContentWarning
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga

class DiscoverTest {
    private fun manga(id: Long, title: String, source: Long = 1L) = Manga.create().copy(
        id = id,
        source = source,
        url = "/manga/$id",
        title = title,
        genre = listOf("Fantasy"),
    )

    private fun row(manga: Manga, categories: List<Long> = listOf(1L)) =
        LibraryManga(manga, categories, 0L, 0L, 0L, null, null, null)

    private val library = DiscoveryLibrary(
        rows = listOf(
            row(manga(1, "The Tower").copy(author = "Known Writer")),
            row(manga(2, "Vault title"), listOf(1L, 9L)),
            row(manga(3, "Disabled source", 4)),
            row(manga(4, "Mature").copy(genre = listOf("Adult"))),
            row(manga(5, "The Tower: Origins")),
        ),
        hiddenCategories = setOf(9L),
        eligibleSources = setOf(1L, 2L),
        works = listOf(
            UnifiedWork(
                20L,
                2L,
                DownloadMode.WATERFALL_FAILOVER,
                false,
                listOf(WorkSourceLink(20, 2, 1, 1), WorkSourceLink(20, 6, 2, 2)),
            ),
        ),
        aliases = listOf(manga(6, "Secret alias", 2)),
    )

    @Test
    fun `search rename retains its own source scope and delete survives round trip`() {
        val original = SavedSearch("Night", "Moon", setOf(1L, 2L))
        val changed = original.copy(name = "Moonlight")
        val settings = DiscoverSettings(selected = setOf(3L)).replace(null, original).replace(original, changed)
        val stored = Json.encodeToString(DiscoverSettings.serializer(), settings)
        val restored = Json.decodeFromString<DiscoverSettings>(stored)
        restored.searches shouldBe listOf(changed)
        restored.selection(setOf(1L, 2L)) shouldBe emptySet<Long>()
        restored.replace(changed, null).searches shouldBe emptyList<SavedSearch>()
        runCatching { restored.replace(null, changed.copy(name = "MOONLIGHT")) }.isFailure shouldBe true
    }

    @Test
    fun `default source sample is small and saved selections never silently expand`() {
        val available = (1L..20L).toSet()
        DiscoverSettings().selection(available) shouldBe setOf(1L, 2L, 3L)
        DiscoverSettings(available).selection(available).size shouldBe MAX_SOURCES
        DiscoverSettings(setOf(1L, 4L)).selection(setOf(3L, 4L)) shouldBe setOf(4L)
        interleave(listOf(listOf(1, 3), emptyList(), listOf(2, 4, 5))) shouldBe listOf(1, 2, 3, 4, 5)
    }

    @Test
    fun `source picker requires an enabled English or multi-language public catalog`() {
        val allowed = ContentWarning.entries.toSet()
        val safe = ContentWarning.SAFE
        eligibleSource(true, "en", false, safe, allowed) shouldBe true
        eligibleSource(true, "all", false, safe, allowed) shouldBe true
        eligibleSource(false, "en", false, safe, allowed) shouldBe false
        eligibleSource(true, "en", true, safe, allowed) shouldBe false
        eligibleSource(true, "fr", false, safe, allowed) shouldBe false
        eligibleSource(true, "en", false, safe, emptySet()) shouldBe false
        eligibleSource(true, "en", false, ContentWarning.NSFW, allowed) shouldBe false
        eligibleSource(true, "en", false, ContentWarning.MIXED, allowed) shouldBe false
    }

    @Test
    fun `vault category overrides public category and hides alternate titles and urls`() {
        library.visible.map { it.id } shouldBe listOf(1L, 5L)
        library.allowsTitle("VAULT-TITLE") shouldBe false
        library.allows(manga(71, "Secret alias")) shouldBe false
        library.allows(manga(72, "Retitled", 2).copy(url = "/manga/6")) shouldBe false
        library.allows(manga(73, "Disabled source")) shouldBe false
        library.allows(manga(74, "New", 4)) shouldBe false
        library.allows(manga(75, "Mature", 2)) shouldBe false
        library.allows(manga(76, "New", 2).copy(genre = listOf("Fantasy", "18+"))) shouldBe false
    }

    @Test
    fun `stale linked id isolates the unresolved work without disabling other titles`() = runTest {
        val aliases = listOf(3L, 4L).mapNotNull { id ->
            lookupEdition(id) {
                if (it == 3L) throw NoSuchElementException()
                manga(it, "Alternate edition", 2)
            }
        }
        aliases.map { it.id } shouldBe listOf(4L)
        val result = DiscoveryLibrary(
            rows = listOf(row(manga(1, "Unverified work")), row(manga(2, "Unaffected"))),
            hiddenCategories = emptySet(),
            eligibleSources = setOf(1L, 2L),
            works = listOf(
                UnifiedWork(
                    1L,
                    1L,
                    DownloadMode.WATERFALL_FAILOVER,
                    false,
                    listOf(WorkSourceLink(1, 3, 2, 1), WorkSourceLink(1, 4, 2, 2)),
                ),
            ),
            aliases = aliases,
        )
        result.visible.map { it.id } shouldBe listOf(2L)
        result.allowsTitle("Alternate edition") shouldBe false
    }

    @Test
    fun `ranking prefers authors then shared genres and retains strongest edition only`() {
        val candidates = listOf(
            manga(10, "Genre match"),
            manga(11, "Writer match"),
            manga(12, "WRITER-MATCH", 2).copy(author = "Known Writer"),
            manga(13, "The Tower!", 2),
            manga(14, "Unrelated").copy(genre = null),
            manga(15, "Vault title"),
        )
        val ranked = rankMatches(library.visible, candidates) { !library.allows(it) || library.owns(it) }
        ranked.map { it.manga.id } shouldBe listOf(12L, 10L)
        ranked.map { it.reason } shouldBe listOf("Known Writer", "Fantasy")
        rankMatches(emptyList(), candidates) { false } shouldBe emptyList<Match>()
    }

    private val graph = """
        {
          "data":{"Page":{"media":[
            {"id":11,"type":"MANGA","isAdult":false,"title":{"english":"Tower sequel"}},
            {"id":1,"type":"MANGA","isAdult":false,"title":{"english":"The Tower","romaji":"Tou"},
            "relations":{"edges":[
              {"relationType":"PREQUEL","node":{"id":2,"type":"MANGA","isAdult":false,
                "title":{"english":"The Tower: Origins"}}},
              {"relationType":"SEQUEL","node":{"id":3,"type":"MANGA","isAdult":false,"title":{"english":"Return"}}},
              {"relationType":"ADAPTATION","node":{"id":4,"type":"ANIME","isAdult":false,
                "title":{"english":"The Tower"}}},
              {"relationType":"SIDE_STORY","node":{"id":5,"type":"MANGA","isAdult":false,
                "title":{"english":"A tale"}}},
              {"relationType":"OTHER","node":{"id":6,"type":"MANGA","isAdult":true,"title":{"english":"Exclude"}}},
              {"relationType":"OTHER","node":{"id":7,"type":"MANGA","isAdult":false,
                "title":{"english":"Other","native":"Secret alias"}}}
            ]},
            "recommendations":{"nodes":[
              {"mediaRecommendation":{"id":3,"type":"MANGA","isAdult":false,"title":{"english":"Return"}}},
              {"mediaRecommendation":{"id":8,"type":"MANGA","isAdult":false,"title":{"english":"Castle"}}},
              {"mediaRecommendation":{"id":9,"type":"MANGA","isAdult":false,"title":{"english":"The Tower: Origins"}}},
              {"mediaRecommendation":{"id":10,"type":"MANGA","title":{"english":"Unknown rating"}}}
            ]}
          }]}}
        }
    """.trimIndent()

    @Test
    fun `AniList rejects ambiguous exact matches and blocked aliases of the seed`() {
        val ambiguous = graph.replace("Tower sequel", "THE-TOWER")
        parseRelations(ambiguous, "The Tower", library) shouldBe emptyList<Relation>()
        val privateAlias = graph.replace("Tou", "Secret alias")
        parseRelations(privateAlias, "The Tower", library) shouldBe emptyList<Relation>()
    }

    @Test
    fun `AniList requires matching manga identity and routes adaptations separately from local books`() {
        parseRelations(graph, "Not the Tower", library) shouldBe emptyList<Relation>()
        parseRelations(graph, "TOU", library) shouldBe listOf(
            Relation("The Tower: Origins", "PREQUEL", null, 5L),
            Relation("Return", "SEQUEL", null, null),
            Relation("The Tower", "ADAPTATION", 4, null),
            Relation("A tale", "SIDE_STORY", null, null),
            Relation("Castle", "RECOMMENDATION", null, null),
        )
    }
}
