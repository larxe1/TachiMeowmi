package app.tachimeowmi.accounts

import app.tachimeowmi.accounts.MeowmiMangaDexFollows.Filter
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.ReadingStatus
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.RemoteTitle
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/** Made-up IDs only. No real account, title list or token is used anywhere in this file. */
@Execution(ExecutionMode.CONCURRENT)
class MeowmiMangaDexFollowsTest {

    private val idA = "11111111-1111-4111-8111-111111111111"
    private val idB = "22222222-2222-4222-8222-222222222222"
    private val idC = "33333333-3333-4333-8333-333333333333"
    private val idD = "44444444-4444-4444-8444-444444444444"

    private fun fakeId(n: Int): String = "${n.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

    private fun follow(id: String, title: String) = RemoteTitle(
        id = id,
        title = title,
        coverFileName = "cover.jpg",
        contentRating = "safe",
        languages = listOf("en"),
    )

    @Test
    fun `source shortcut checks the extension package not a display name or similar prefix`() {
        val pkg = "eu.kanade.tachiyomi.extension.all.mangadex"
        MeowmiMangaDexFollows.isMangaDexSource("$pkg.MangaDex") shouldBe true
        MeowmiMangaDexFollows.isMangaDexSource("${pkg}copy.MangaDex") shouldBe false
        MeowmiMangaDexFollows.isMangaDexSource("other.MangaDex") shouldBe false
    }

    @Test
    fun `the six reading statuses are the documented ones`() {
        ReadingStatus.entries.map { it.apiValue }.sorted() shouldBe
            listOf("completed", "dropped", "on_hold", "plan_to_read", "re_reading", "reading")
        ReadingStatus.fromApi("devoured") shouldBe null
        ReadingStatus.fromApi(null) shouldBe null
    }

    @Test
    fun `library identity is the manga path with a plain id and nothing else`() {
        MeowmiMangaDexFollows.mangaUrl(idA) shouldBe "/manga/$idA"
        MeowmiMangaDexFollows.mangaUrl(idA.uppercase()) shouldBe "/manga/$idA"
        listOf("", null, "abc", "$idA/../x", "$idA?x=1", " $idA", "/manga/$idA").forEach { bad ->
            MeowmiMangaDexFollows.mangaUrl(bad) shouldBe null
        }
    }

    @Test
    fun `cover address is the small thumbnail and odd file names are refused`() {
        MeowmiMangaDexFollows.coverUrl(idA, "abc-123.jpg") shouldBe
            "https://uploads.mangadex.org/covers/$idA/abc-123.jpg.256.jpg"
        MeowmiMangaDexFollows.coverUrl(idA, "") shouldBe null
        MeowmiMangaDexFollows.coverUrl(idA, null) shouldBe null
        MeowmiMangaDexFollows.coverUrl(idA, "../secret.jpg") shouldBe null
        MeowmiMangaDexFollows.coverUrl(idA, "a/b.jpg") shouldBe null
        MeowmiMangaDexFollows.coverUrl("not-an-id", "abc.jpg") shouldBe null
    }

    @Test
    fun `the sign-in token is only sent to the two MangaDex API hosts over https`() {
        MeowmiMangaDexFollows.shouldSendAuth("https://api.mangadex.org/user/follows/manga?limit=100") shouldBe true
        MeowmiMangaDexFollows.shouldSendAuth(
            "https://auth.mangadex.org/realms/mangadex/protocol/openid-connect/token",
        ) shouldBe true

        listOf(
            "https://uploads.mangadex.org/covers/x/y.jpg",
            "https://cdn.mangadex.network/data/x/y.png",
            "http://api.mangadex.org/user/follows/manga",
            "https://api.mangadex.org.evil.example/user/follows/manga",
            "https://evil.example/?u=https://api.mangadex.org/",
            "https://api.mangadex.org@evil.example/",
            "https://api.mangadex.org:8443/user/follows/manga",
            "not a url",
            "",
            null,
        ).forEach { url ->
            MeowmiMangaDexFollows.shouldSendAuth(url) shouldBe false
        }
    }

    @Test
    fun `follows and reading statuses stay separate facts and never duplicate a title`() {
        val cards = MeowmiMangaDexFollows.merge(
            follows = listOf(follow(idA, "Alpha"), follow(idB, "Beta")),
            statuses = mapOf(idA to "reading", idC to "plan_to_read"),
        ).associateBy { it.id }

        cards.size shouldBe 3
        cards.getValue(idA).let { Triple(it.followed, it.status, it.needsDetails) } shouldBe
            Triple(true, ReadingStatus.READING, false)
        // Followed with no reading status: the status is unknown, not invented.
        cards.getValue(idB).let { it.followed to it.status } shouldBe (true to null)
        // Reading status with no follow: shown, but its details still have to be fetched.
        cards.getValue(idC).let { Triple(it.followed, it.status, it.needsDetails) } shouldBe
            Triple(false, ReadingStatus.PLAN_TO_READ, true)
    }

    @Test
    fun `an unknown status or a malformed id from the server is dropped`() {
        val cards = MeowmiMangaDexFollows.merge(
            follows = listOf(follow(idA, "Alpha"), follow("bogus", "Broken")),
            statuses = mapOf(idA to "devoured", "also-bogus" to "reading"),
        )

        cards.map { it.id } shouldBe listOf(idA)
        cards.single().status shouldBe null
    }

    @Test
    fun `missing details are requested in batches of at most 100`() {
        val statuses = (0 until 246).associate { fakeId(it) to "reading" }
        val ids = MeowmiMangaDexFollows.idsNeedingDetails(MeowmiMangaDexFollows.merge(emptyList(), statuses))

        ids.size shouldBe 246
        MeowmiMangaDexFollows.chunkIds(ids).map { it.size } shouldBe listOf(100, 100, 46)
        MeowmiMangaDexFollows.chunkIds(emptyList()) shouldBe emptyList()
        assertThrows<IllegalArgumentException> { MeowmiMangaDexFollows.chunkIds(ids, 0) }
        assertThrows<IllegalArgumentException> { MeowmiMangaDexFollows.chunkIds(ids, 101) }
    }

    @Test
    fun `250 follows plus 40 status-only titles is 290 cards from 3 follow pages and 1 detail batch`() {
        val follows = (0 until 250).map { follow(fakeId(it), "Title $it") }
        val statuses = (250 until 290).associate { fakeId(it) to "completed" }

        val cards = MeowmiMangaDexFollows.merge(follows, statuses)

        cards.size shouldBe 290
        MeowmiMangaDexFollows.followPageCount(250) shouldBe 3
        MeowmiMangaDexFollows.followPageCount(0) shouldBe 1
        MeowmiMangaDexFollows.chunkIds(MeowmiMangaDexFollows.idsNeedingDetails(cards)).size shouldBe 1
    }

    @Test
    fun `filters narrow by status, follow and title text and hide library titles by default`() {
        val cards = MeowmiMangaDexFollows.merge(
            follows = listOf(follow(idA, "Blue Period"), follow(idB, "Red Line"), follow(idD, "Blue Lock")),
            statuses = mapOf(idA to "reading", idB to "dropped", idC to "reading", idD to "reading"),
        ).map { if (it.id == idD) it.copy(inLibrary = true) else it }

        fun ids(filter: Filter) = MeowmiMangaDexFollows.filter(cards, filter).map { it.id }.sorted()

        ids(Filter(status = ReadingStatus.READING)) shouldBe listOf(idA, idC)
        ids(Filter(status = ReadingStatus.READING, hideInLibrary = false)) shouldBe listOf(idA, idC, idD)
        ids(Filter(followedOnly = true)) shouldBe listOf(idA, idB)
        ids(Filter(query = "  bLuE ")) shouldBe listOf(idA)
        ids(Filter()).size shouldBe 3
    }

    @Test
    fun `nothing is selected until the user picks and select all only takes what is on screen`() {
        val cards = MeowmiMangaDexFollows.merge(
            follows = listOf(follow(idA, "Alpha"), follow(idB, "Beta"), follow(idD, "Delta")),
            statuses = mapOf(idA to "reading", idB to "dropped", idD to "reading"),
        ).map { if (it.id == idD) it.copy(inLibrary = true) else it }

        val visible = MeowmiMangaDexFollows.filter(
            cards,
            Filter(status = ReadingStatus.READING, hideInLibrary = false),
        )

        // Beta is filtered out and Delta is already in the library: neither may be picked up.
        MeowmiMangaDexFollows.selectAllFiltered(visible) shouldBe setOf(idA)
        MeowmiMangaDexFollows.selectAllFiltered(emptyList()) shouldBe emptySet()
    }

    @Test
    fun `a title whose name and cover have not arrived cannot be picked until details load`() {
        val cards = MeowmiMangaDexFollows.merge(
            follows = listOf(follow(idA, "Alpha")),
            statuses = mapOf(idA to "reading", idC to "reading"),
        )
        val statusOnly = cards.single { it.id == idC }

        MeowmiMangaDexFollows.isSelectable(statusOnly) shouldBe false
        MeowmiMangaDexFollows.isSelectable(cards.single { it.id == idA }) shouldBe true
        MeowmiMangaDexFollows.selectAllFiltered(cards) shouldBe setOf(idA)

        val filled = MeowmiMangaDexFollows.applyDetails(
            cards,
            listOf(follow(idC, "Gamma"), follow(idA, "Should not replace Alpha"), follow("bogus", "Ignored")),
        )

        filled.single { it.id == idC }.let { Triple(it.title, it.needsDetails, it.status) } shouldBe
            Triple("Gamma", false, ReadingStatus.READING)
        // A card that already had its details keeps them.
        filled.single { it.id == idA }.title shouldBe "Alpha"
        MeowmiMangaDexFollows.selectAllFiltered(filled) shouldBe setOf(idA, idC)
    }

    @Test
    fun `changing the filter drops ticks on titles that are no longer shown`() {
        val cards = MeowmiMangaDexFollows.merge(
            follows = listOf(follow(idA, "Alpha"), follow(idB, "Beta"), follow(idD, "Delta")),
            statuses = mapOf(idA to "reading", idB to "completed", idC to "reading"),
        )
        val ticked = setOf(idA, idB, idD)

        val readingOnly = MeowmiMangaDexFollows.filter(cards, Filter(status = ReadingStatus.READING))
        // Beta and Delta are filtered out; the status-only title was never pickable.
        MeowmiMangaDexFollows.pruneSelection(ticked + idC, readingOnly) shouldBe setOf(idA)

        val searched = MeowmiMangaDexFollows.filter(cards, Filter(query = "  ELT "))
        MeowmiMangaDexFollows.pruneSelection(ticked, searched) shouldBe setOf(idD)

        // Nothing is dropped while every ticked title is still on screen, and nothing is added.
        MeowmiMangaDexFollows.pruneSelection(setOf(idA), MeowmiMangaDexFollows.filter(cards, Filter())) shouldBe
            setOf(idA)
        MeowmiMangaDexFollows.pruneSelection(emptySet(), cards) shouldBe emptySet()
    }

    @Test
    fun `titles already saved are marked by their library address and then hidden and unpickable`() {
        val cards = MeowmiMangaDexFollows.merge(listOf(follow(idA, "Alpha"), follow(idB, "Beta")), emptyMap())

        val marked = MeowmiMangaDexFollows.markInLibrary(cards, setOf("/manga/$idB", "/manga/not-an-id", "/g/123/"))

        marked.map { it.id to it.inLibrary } shouldBe listOf(idA to false, idB to true)
        MeowmiMangaDexFollows.filter(marked, Filter()).map { it.id } shouldBe listOf(idA)
        val shownWithSaved = MeowmiMangaDexFollows.filter(marked, Filter(hideInLibrary = false))
        shownWithSaved.map { it.id } shouldBe listOf(idA, idB)
        MeowmiMangaDexFollows.selectAllFiltered(shownWithSaved) shouldBe setOf(idA)
        // Marking again with an empty library clears the flag instead of leaving a stale one.
        MeowmiMangaDexFollows.markInLibrary(marked, emptySet()).none { it.inLibrary } shouldBe true
    }

    @Test
    fun `a title kept in a locked Vault shelf is left out entirely and comes back when unlocked`() {
        val cards = MeowmiMangaDexFollows.markInLibrary(
            MeowmiMangaDexFollows.merge(listOf(follow(idA, "Alpha"), follow(idB, "Beta")), emptyMap()),
            setOf("/manga/$idB"),
        )

        val locked = MeowmiMangaDexFollows.withoutVaultTitles(cards, setOf("/manga/$idB"))
        locked.map { it.id } shouldBe listOf(idA)
        // Even with saved titles shown, the Vault title does not appear while locked.
        MeowmiMangaDexFollows.filter(locked, Filter(hideInLibrary = false)).map { it.id } shouldBe listOf(idA)

        val unlocked = MeowmiMangaDexFollows.withoutVaultTitles(cards, emptySet())
        unlocked.map { it.id to it.inLibrary } shouldBe listOf(idA to false, idB to true)
    }

    @Test
    fun `the source is English first then all languages and never another extension`() {
        val own = "eu.kanade.tachiyomi.extension.all.mangadex.MangaDex"
        fun source(id: Long, lang: String, className: String = own) =
            MeowmiMangaDexFollows.SourceCandidate(id, lang, className)
        fun pick(vararg sources: MeowmiMangaDexFollows.SourceCandidate) =
            MeowmiMangaDexFollows.pickSource(sources.toList())?.id
        val other = source(9, "en", "eu.kanade.tachiyomi.extension.all.nhentai.NHentai")
        val lookalike = source(8, "en", "eu.kanade.tachiyomi.extension.all.mangadexfake.MangaDex")

        pick(other, source(1, "fr"), source(2, "all"), source(3, "en")) shouldBe 3L
        pick(source(1, "fr"), source(2, "all"), other) shouldBe 2L
        pick(source(5, "ja"), source(4, "fr"), source(1, "fr")) shouldBe 1L
        pick(other, lookalike) shouldBe null
        pick() shouldBe null
        val installed = listOf(other, lookalike, source(1, "fr"), source(3, "en"))
        MeowmiMangaDexFollows.mangaDexSources(installed).map { it.id } shouldBe listOf(1L, 3L)
    }

    @Test
    fun `a missing English translation is flagged only for the English source and loaded titles`() {
        val cards = MeowmiMangaDexFollows.merge(
            follows = listOf(follow(idA, "Alpha"), follow(idB, "Beta").copy(languages = listOf("ja", "fr"))),
            statuses = mapOf(idC to "reading"),
        )
        val (alpha, beta, statusOnly) = Triple(cards[0], cards[1], cards[2])

        MeowmiMangaDexFollows.lacksEnglishChapters(alpha, "en") shouldBe false
        MeowmiMangaDexFollows.lacksEnglishChapters(beta, "en") shouldBe true
        MeowmiMangaDexFollows.lacksEnglishChapters(beta, "all") shouldBe false
        MeowmiMangaDexFollows.lacksEnglishChapters(beta, "fr") shouldBe false
        // Unknown is not the same as missing: a title whose details have not arrived is not flagged.
        MeowmiMangaDexFollows.lacksEnglishChapters(statusOnly, "en") shouldBe false
    }

    @Test
    fun `parseListId accepts bare UUID and mangadex list URLs and rejects everything else`() {
        MeowmiMangaDexFollows.parseListId(idA) shouldBe idA
        MeowmiMangaDexFollows.parseListId("  ${idA.uppercase()}  ") shouldBe idA
        MeowmiMangaDexFollows.parseListId("https://mangadex.org/list/$idA") shouldBe idA
        MeowmiMangaDexFollows.parseListId("http://mangadex.org/list/$idA/") shouldBe idA
        MeowmiMangaDexFollows.parseListId(
            "https://www.mangadex.org/list/${idA.uppercase()}/my-fav-list?tab=titles#top",
        ) shouldBe idA

        listOf(
            null,
            "",
            "   ",
            "not-a-uuid",
            "https://mangadex.org/title/$idA",
            "https://mangadex.org/list/${idA}extra",
            "https://mangadex.org/list/$idA/slug/extra",
            "https://evil.example/list/$idA",
            "https://mangadex.org@evil.example/list/$idA",
            "https://mangadex.org:8443/list/$idA",
            "ftp://mangadex.org/list/$idA",
            "/list/$idA",
        ).forEach { bad ->
            MeowmiMangaDexFollows.parseListId(bad) shouldBe null
        }
    }

    @Test
    fun `parseImportJson accepts TachiMeowmi export format with normalized and raw entries`() {
        val json = """{
            "format": "tachimeowmi-mangadex-export-v1",
            "exportedAt": "2026-12-30T00:00:00.000Z",
            "follows": [
                {
                    "id": "${idA.uppercase()}",
                    "title": "Alpha",
                    "coverFileName": "a.jpg",
                    "contentRating": "safe",
                    "languages": ["en", "ja"]
                },
                {
                    "id": "$idB",
                    "type": "manga",
                    "attributes": {
                        "title": {"ja-ro": "Beta Raw"},
                        "contentRating": "suggestive",
                        "availableTranslatedLanguages": ["en", null]
                    },
                    "relationships": [
                        {"id": "c", "type": "cover_art", "attributes": {"fileName": "b.jpg"}}
                    ]
                },
                {"id": "not-an-id", "title": "Skip Me"},
                {"id": "$idA", "title": "Duplicate Alpha"},
                {"id": "$idD", "title": "   "}
            ],
            "statuses": {
                "$idA": "reading",
                "$idC": "completed",
                "$idD": "devoured",
                "bad-id": "reading"
            }
        }"""

        val payload = MeowmiMangaDexFollows.parseImportJson(json)

        payload.follows shouldBe listOf(
            RemoteTitle(
                id = idA,
                title = "Alpha",
                coverFileName = "a.jpg",
                contentRating = "safe",
                languages = listOf("en", "ja"),
            ),
            RemoteTitle(
                id = idB,
                title = "Beta Raw",
                coverFileName = "b.jpg",
                contentRating = "suggestive",
                languages = listOf("en"),
            ),
        )
        payload.statuses shouldBe mapOf(idA to "reading", idC to "completed")
        payload.extraIds shouldBe listOf(idD)
        payload.label shouldBe null
    }

    @Test
    fun `parseImportJson accepts raw manga status map and drops invalid keys and statuses`() {
        val json = """{
            "result": "ok",
            "statuses": {
                "${idA.uppercase()}": "on_hold",
                "$idB": "re_reading",
                "$idC": "unknown_status",
                "bogus": "reading",
                "$idD": 123
            }
        }"""

        val payload = MeowmiMangaDexFollows.parseImportJson(json)

        payload.follows shouldBe emptyList()
        payload.statuses shouldBe mapOf(idA to "on_hold", idB to "re_reading")
        payload.extraIds shouldBe emptyList()
    }

    @Test
    fun `parseImportJson accepts raw follows or manga data array`() {
        val json = """{
            "result": "ok",
            "data": [
                {
                    "id": "$idA",
                    "type": "manga",
                    "attributes": {
                        "title": {"en": "Gamma"},
                        "contentRating": "erotica",
                        "availableTranslatedLanguages": ["en"]
                    },
                    "relationships": [
                        {"id": "c1", "type": "cover_art", "attributes": {"fileName": "gamma.png"}}
                    ]
                },
                {
                    "id": "$idB",
                    "type": "author",
                    "attributes": {"name": "Ignored"}
                },
                {
                    "id": "$idA",
                    "type": "manga",
                    "attributes": {"title": {"en": "Duplicate"}}
                }
            ]
        }"""

        val payload = MeowmiMangaDexFollows.parseImportJson(json)

        payload.follows shouldBe listOf(
            RemoteTitle(
                id = idA,
                title = "Gamma",
                coverFileName = "gamma.png",
                contentRating = "erotica",
                languages = listOf("en"),
            ),
        )
        payload.statuses shouldBe emptyMap()
        payload.extraIds shouldBe emptyList()
    }

    @Test
    fun `parseImportJson accepts raw custom list response and preserves list name`() {
        val json = """{
            "result": "ok",
            "data": {
                "id": "$idD",
                "type": "custom_list",
                "attributes": {"name": "  Weekend Reads  "},
                "relationships": [
                    {"id": "${idA.uppercase()}", "type": "manga"},
                    {"id": "$idA", "type": "manga"},
                    {"id": "$idB", "type": "user"},
                    {"id": "bad-id", "type": "manga"},
                    {"id": "$idC", "type": "manga"}
                ]
            }
        }"""

        val payload = MeowmiMangaDexFollows.parseImportJson(json)

        payload.follows shouldBe emptyList()
        payload.statuses shouldBe emptyMap()
        payload.extraIds shouldBe listOf(idA, idC)
        payload.label shouldBe "Weekend Reads"
    }

    @Test
    fun `parseImportJson accepts plain UUID arrays and objects with id, mangaId, or url`() {
        val uuidArray = MeowmiMangaDexFollows.parseImportJson(
            """["${idA.uppercase()}", "$idA", "not-a-uuid", "/manga/$idB", "https://mangadex.org/title/$idC/slug"]""",
        )
        uuidArray.follows shouldBe emptyList()
        uuidArray.statuses shouldBe emptyMap()
        uuidArray.extraIds shouldBe listOf(idA, idB, idC)

        val objectArray = MeowmiMangaDexFollows.parseImportJson(
            """[
                {"id": "$idA", "status": "reading"},
                {"mangaId": "${idB.uppercase()}", "status": "bogus"},
                {"url": "https://www.mangadex.org/title/$idC/some-title?tab=art#ch", "status": "plan_to_read"},
                {"url": "/manga/$idD", "title": "Delta", "status": "dropped"},
                {"url": "https://evil.example/title/$idA"}
            ]""",
        )
        objectArray.follows shouldBe listOf(RemoteTitle(id = idD, title = "Delta"))
        objectArray.statuses shouldBe mapOf(
            idA to "reading",
            idC to "plan_to_read",
            idD to "dropped",
        )
        objectArray.extraIds shouldBe listOf(idA, idB, idC)
    }

    @Test
    fun `parseImportJson rejects invalid JSON and inputs with zero valid manga IDs`() {
        listOf(
            "",
            "   ",
            "{not json",
            """"just a string"""",
            "{}",
            "[]",
            """{"foo": "bar"}""",
            """{"format": "tachimeowmi-mangadex-export-v1", "follows": [], "statuses": {}}""",
            """{"result": "ok", "statuses": {"bad": "reading", "$idA": "unknown"}}""",
            """{"data": {"type": "custom_list", "attributes": {"name": "Empty"}, "relationships": []}}""",
        ).forEach { bad ->
            assertThrows<IllegalArgumentException> {
                MeowmiMangaDexFollows.parseImportJson(bad)
            }
        }
    }

    @Test
    fun `BROWSER_EXPORT_SCRIPT searches both storages, paginates safely, and omits credentials from output`() {
        val script = MeowmiMangaDexFollows.BROWSER_EXPORT_SCRIPT

        (script.contains("localStorage") && script.contains("sessionStorage")) shouldBe true
        script.contains("oidc.user") shouldBe true
        script.contains("mangadex") shouldBe true
        script.contains("/manga/status") shouldBe true
        script.contains("/user/follows/manga") shouldBe true
        script.contains("Math.min(100, MAX - offset)") shouldBe true
        script.contains("sleep(250)") shouldBe true
        script.contains("tachimeowmi-mangadex-export-v1") shouldBe true
        script.contains("mangadex-library-export.json") shouldBe true
        script.contains("setTimeout(() => URL.revokeObjectURL(href), 5000);") shouldBe true

        val payloadSection = script.substringAfter("const payload = {").substringBefore("};")
        listOf("access_token", "refresh_token", "id_token", "cookie", "email", "token", "Authorization")
            .none { it in payloadSection } shouldBe true
    }
}
