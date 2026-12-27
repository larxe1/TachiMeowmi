package app.tachimeowmi.data

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.track.repository.TrackRepository
import java.util.concurrent.ConcurrentHashMap

@Execution(ExecutionMode.CONCURRENT)
class MeowmiSynopsisFetcherTest {

    @Test
    fun `cleanSynopsis strips HTML, BBCode, entities, MAL rewrite, and trailing source lines`() {
        val raw = """
            <p>A <b>bold</b> story &amp; &quot;adventure&quot; &#8212; more!<br/>
            Second line with [i]italics[/i] and [url=https://example.com]link[/url].</p>
            <p>Third paragraph [Written by MAL Rewrite]</p>
            (Source: MangaDex)
        """.trimIndent()

        val cleaned = MeowmiSynopsisFetcher.cleanSynopsis(raw)

        cleaned shouldBe """
            A bold story & "adventure" — more!
            Second line with italics and link.

            Third paragraph
        """.trimIndent()
    }

    @Test
    fun `cleanSynopsis decodes hex entities and avoids double-decoding ampersands`() {
        val raw = "Tom &amp;lt;Jerry&amp;gt; &#x27;Friends&#x27; &nbsp;&nbsp;forever\n\n\n\nEnding."

        MeowmiSynopsisFetcher.cleanSynopsis(raw) shouldBe "Tom &lt;Jerry&gt; 'Friends' forever\n\nEnding."
    }

    @Test
    fun `isTitleMatch accepts normalized equivalents and rejects unrelated spinoffs`() {
        MeowmiSynopsisFetcher.isTitleMatch("Chainsaw Man", "chainsaw man!") shouldBe true
        MeowmiSynopsisFetcher.isTitleMatch("Spy x Family", "SPY×FAMILY") shouldBe true
        MeowmiSynopsisFetcher.isTitleMatch(
            "Frieren: Beyond Journey's End",
            "Frieren: Beyond Journeys End",
        ) shouldBe true
        MeowmiSynopsisFetcher.isTitleMatch("The Beginning After the End", "Beginning After the End") shouldBe true

        MeowmiSynopsisFetcher.isTitleMatch("Berserk", "Berserk of Gluttony") shouldBe false
        MeowmiSynopsisFetcher.isTitleMatch("Naruto", "Naruto Shippuden") shouldBe false
        MeowmiSynopsisFetcher.isTitleMatch("Solo Leveling", "Solo Leveling: Ragnarok") shouldBe false
        MeowmiSynopsisFetcher.isTitleMatch("One Piece", "One Punch") shouldBe false
        MeowmiSynopsisFetcher.isTitleMatch("", "Chainsaw Man") shouldBe false
        MeowmiSynopsisFetcher.isTitleMatch("Hi", "Hi!") shouldBe true
        MeowmiSynopsisFetcher.isTitleMatch("Hi", "Him") shouldBe false
    }

    @Test
    fun `parseMangaUpdatesSeriesSynopsis parses and cleans valid JSON and ignores invalid payloads`() {
        val json = """
            {"series_id": 12345, "description": "<p>Test &amp; <b>clean</b>.<br>Line 2.</p>"}
        """.trimIndent()

        MeowmiSynopsisFetcher.parseMangaUpdatesSeriesSynopsis(json) shouldBe "Test & clean.\nLine 2."
        MeowmiSynopsisFetcher.parseMangaUpdatesSeriesSynopsis("""{"description": null}""") shouldBe null
        MeowmiSynopsisFetcher.parseMangaUpdatesSeriesSynopsis("""{"description": "   "}""") shouldBe null
        MeowmiSynopsisFetcher.parseMangaUpdatesSeriesSynopsis("not json") shouldBe null
    }

    @Test
    fun `parseMangaUpdatesSearchBestId selects strict best match`() {
        val json = """
            {
              "results": [
                {"record": {"series_id": 100, "title": "Berserk of Gluttony", "description": "Wrong series"}},
                {"record": {"series_id": 200, "title": "Berserk!", "description": "Right series"}}
              ]
            }
        """.trimIndent()

        MeowmiSynopsisFetcher.parseMangaUpdatesSearchBestId(json, "Berserk") shouldBe 200L
        MeowmiSynopsisFetcher.parseMangaUpdatesSearchBestId(json, "Unrelated Title") shouldBe null
        MeowmiSynopsisFetcher.parseMangaUpdatesSearchBestId("{}", "Berserk") shouldBe null
    }

    @Test
    fun `parseJikanSeriesSynopsis extracts cleaned synopsis from data object`() {
        val json = """
            {
              "data": {
                "mal_id": 11,
                "synopsis": "Guts fights monsters. [Written by MAL Rewrite]"
              }
            }
        """.trimIndent()

        MeowmiSynopsisFetcher.parseJikanSeriesSynopsis(json) shouldBe "Guts fights monsters."
        MeowmiSynopsisFetcher.parseJikanSeriesSynopsis("""{"data": null}""") shouldBe null
        MeowmiSynopsisFetcher.parseJikanSeriesSynopsis("broken") shouldBe null
    }

    @Test
    fun `parseJikanSearchBestSynopsis matches alternate english titles and skips blank synopses`() {
        val json = """
            {
              "data": [
                {
                  "mal_id": 1,
                  "title": "Some Spinoff",
                  "synopsis": "Should not match."
                },
                {
                  "mal_id": 2,
                  "title": "Sousou no Frieren",
                  "title_english": "Frieren: Beyond Journey's End",
                  "synopsis": "An elf mage reflects on mortality. [Written by MAL Rewrite]"
                },
                {
                  "mal_id": 3,
                  "title": "Frieren: Beyond Journey's End",
                  "synopsis": "   "
                }
              ]
            }
        """.trimIndent()

        MeowmiSynopsisFetcher.parseJikanSearchBestSynopsis(
            json,
            "Frieren: Beyond Journey's End",
        ) shouldBe "An elf mage reflects on mortality."

        MeowmiSynopsisFetcher.parseJikanSearchBestSynopsis(json, "Narutoo") shouldBe null
    }

    @Test
    fun `shouldAutoFetch respects enabled flag, blank description, and session dedupe`() {
        val attempted = ConcurrentHashMap.newKeySet<Long>()
        val blankManga = Manga.create().copy(id = 42L, title = "Sample", description = "   ")
        val filledManga = Manga.create().copy(id = 43L, title = "Filled", description = "Already has synopsis")

        MeowmiSynopsisFetcher.shouldAutoFetch(
            blankManga,
            autoFetchEnabled = false,
            attemptedIds = attempted,
        ) shouldBe false
        MeowmiSynopsisFetcher.shouldAutoFetch(
            filledManga,
            autoFetchEnabled = true,
            attemptedIds = attempted,
        ) shouldBe false
        attempted.isEmpty() shouldBe true

        MeowmiSynopsisFetcher.shouldAutoFetch(
            blankManga,
            autoFetchEnabled = true,
            attemptedIds = attempted,
        ) shouldBe true
        MeowmiSynopsisFetcher.shouldAutoFetch(
            blankManga,
            autoFetchEnabled = true,
            attemptedIds = attempted,
        ) shouldBe false
    }

    @Test
    fun `fetchAndApplyIfMissing returns Skipped when disabled or description already exists`() = runTest {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        var enabled = false
        every { prefs.getBoolean(MeowmiSynopsisFetcher.KEY_AUTO_FETCH_SYNOPSIS, true) } answers { enabled }

        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getSharedPreferences(MeowmiSynopsisFetcher.PREFS_NAME, Context.MODE_PRIVATE) } returns prefs

        val fetcher = MeowmiSynopsisFetcher(
            context = context,
            networkHelper = mockk<NetworkHelper>(relaxed = true),
            trackRepository = mockk<TrackRepository>(relaxed = true),
            mangaRepository = mockk<MangaRepository>(relaxed = true),
            trackerManager = mockk<TrackerManager>(relaxed = true),
        )

        val blankManga = Manga.create().copy(id = 10L, title = "Blank", description = "")
        val filledManga = Manga.create().copy(id = 11L, title = "Filled", description = "Existing text")

        fetcher.fetchAndApplyIfMissing(blankManga) shouldBe SynopsisFetchResult.Skipped

        enabled = true
        fetcher.fetchAndApplyIfMissing(filledManga) shouldBe SynopsisFetchResult.Skipped
    }
}
