package app.tachimeowmi.sync

import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.data.MeowmiReviewScoreFetcher
import app.tachimeowmi.data.ReviewExcerpt
import app.tachimeowmi.data.ReviewSiteScore
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiSupabaseClientTest {

    @Test
    fun `normalizeScoreCacheTitleKey matches cross-platform parity cases`() {
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey("Chainsaw Man!") shouldBe "chainsaw man"
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey("  Solo   Leveling: Ragnarok  ") shouldBe
            "solo leveling ragnarok"
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey(
            "Ｈｕｎｔｅｒ × Ｈｕｎｔｅｒ",
        ) shouldBe "hunter hunter"
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey("One-Piece #100") shouldBe "one piece 100"
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey("!!!") shouldBe ""
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey("   ") shouldBe ""

        val overLong = "a".repeat(200)
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey(overLong).length shouldBe 160

        val boundarySpace = "a".repeat(159) + " b"
        MeowmiSupabaseConfig.normalizeScoreCacheTitleKey(boundarySpace).length shouldBe 159
    }

    @Test
    fun `config rejects blank or insecure urls and builds websocket endpoint`() {
        MeowmiSupabaseConfig.isConfiguredFor("", "key") shouldBe false
        MeowmiSupabaseConfig.isConfiguredFor("https://example.supabase.co", "") shouldBe false
        MeowmiSupabaseConfig.isConfiguredFor("http://example.supabase.co", "key") shouldBe false
        MeowmiSupabaseConfig.isConfiguredFor("https://example.supabase.co/", "test-publishable-key") shouldBe true

        val wsUrl = MeowmiSupabaseConfig.realtimeWebSocketUrl(
            baseUrl = "https://demo.supabase.co/",
            apiKey = "sb_pub+1",
        )
        wsUrl shouldBe "wss://demo.supabase.co/realtime/v1/websocket?apikey=sb_pub%2B1&vsn=1.0.0"

        MeowmiSupabaseConfig.realtimeWebSocketUrl("", "key").shouldBeNull()
        MeowmiSupabaseConfig.realtimeWebSocketUrl("https://demo.supabase.co", "").shouldBeNull()
    }

    @Test
    fun `buildReviewScoreCacheUrl encodes multi-word keys and deduplicates`() {
        val url = MeowmiSupabaseClient.buildReviewScoreCacheUrl(
            baseUrl = "https://demo.supabase.co/",
            titleKeys = listOf("Chainsaw Man!", "chainsaw man", "Berserk", "!!!"),
        )
        url.shouldNotBeNull()
        url shouldContain "/rest/v1/meowmi_review_score_cache?"
        url shouldContain "title_key=in.(%22chainsaw%20man%22,%22berserk%22)"
        url shouldContain "select=title_key"

        MeowmiSupabaseClient.buildReviewScoreCacheUrl(
            baseUrl = "https://demo.supabase.co",
            titleKeys = listOf("   ", "!!!"),
        ).shouldBeNull()
    }

    @Test
    fun `parseSessionResponse handles epoch seconds millis and expiry checks`() {
        val nowMs = 1_700_000_000_000L
        val secondsSession = MeowmiSupabaseClient.parseSessionResponse(
            jsonText = """
                {
                  "access_token": "tok_a",
                  "refresh_token": "ref_a",
                  "expires_at": 1700003600,
                  "user_id": "user-123"
                }
            """.trimIndent(),
            nowMs = nowMs,
        )
        secondsSession.shouldNotBeNull()
        secondsSession.expiresAtMs shouldBe 1_700_003_600_000L
        secondsSession.isValid(nowMs) shouldBe true
        secondsSession.isValid(1_700_003_590_000L) shouldBe false

        val refreshSession = MeowmiSupabaseClient.parseSessionResponse(
            jsonText = """
                {
                  "access_token": "tok_b",
                  "refresh_token": "ref_b",
                  "expires_in": 3600,
                  "user": { "id": "user-456" }
                }
            """.trimIndent(),
            nowMs = nowMs,
        )
        refreshSession.shouldNotBeNull()
        refreshSession.userId shouldBe "user-456"
        refreshSession.expiresAtMs shouldBe nowMs + 3_600_000L

        MeowmiSupabaseClient.parseSessionResponse("""{"access_token":"only"}""", nowMs).shouldBeNull()
        MeowmiSupabaseClient.parseSessionResponse("not json", nowMs).shouldBeNull()
    }

    @Test
    fun `parseReviewScoreRows enforces 14-day TTL and accepts PC schema_version 3`() {
        val freshUpdatedIso = "2026-12-20T00:00:00Z"
        val futureSkewOkIso = "2026-12-30T00:05:00Z"
        val futureSkewBadIso = "2027-01-02T00:00:00Z"
        val staleUpdatedIso = "2026-12-01T00:00:00Z"
        val nowMs = MeowmiSupabaseClient.parseIsoToEpochMs("2026-12-30T00:00:00Z")!!

        val payload = """
            [
              {
                "title_key": "chainsaw man",
                "display_title": "Chainsaw Man",
                "schema_version": 3,
                "average_score": 8.65,
                "sites": {
                  "anilist": { "score": 8.7, "rawScore": 87, "scale": 100, "remoteId": 105778 },
                  "mal": { "score": 8.6, "rawScore": 8.6, "scale": 10, "remoteId": 116778 }
                },
                "review": {
                  "source": "AniList",
                  "summary": "Fast-paced and sharp.",
                  "rating": 90,
                  "author": "alice",
                  "url": "https://anilist.co/review/1"
                },
                "review_fetched": true,
                "partial": false,
                "updated_at": "$freshUpdatedIso"
              },
              {
                "title_key": "future skew ok",
                "display_title": "Future Skew Ok",
                "schema_version": 3,
                "average_score": 8.1,
                "sites": {
                  "anilist": { "score": 8.1, "rawScore": 81, "scale": 100 }
                },
                "review_fetched": false,
                "partial": false,
                "updated_at": "$futureSkewOkIso"
              },
              {
                "title_key": "future skew bad",
                "display_title": "Future Skew Bad",
                "schema_version": 3,
                "average_score": 7.9,
                "sites": {
                  "anilist": { "score": 7.9, "rawScore": 79, "scale": 100 }
                },
                "review_fetched": false,
                "partial": false,
                "updated_at": "$futureSkewBadIso"
              },
              {
                "title_key": "old manga",
                "display_title": "Old Manga",
                "schema_version": 3,
                "average_score": 7.5,
                "sites": {
                  "anilist": { "score": 7.5, "rawScore": 75, "scale": 100 }
                },
                "review_fetched": false,
                "partial": false,
                "updated_at": "$staleUpdatedIso"
              }
            ]
        """.trimIndent()

        val parsed = MeowmiSupabaseClient.parseReviewScoreRows(payload, nowMs)
        parsed shouldHaveSize 2
        val entry = parsed["chainsaw man"]
        entry.shouldNotBeNull()
        entry.version shouldBe MeowmiReviewScoreFetcher.CURRENT_SCHEMA_VERSION
        entry.averageScore shouldBe 8.65
        entry.anilist?.score shouldBe 8.7
        entry.mal?.score shouldBe 8.6
        entry.review?.summary shouldBe "Fast-paced and sharp."
        entry.reviewFetched shouldBe true
        parsed["future skew ok"].shouldNotBeNull()
        parsed["future skew bad"].shouldBeNull()
        parsed["old manga"].shouldBeNull()

        MeowmiSupabaseClient.parseReviewScoreRows("broken", nowMs).shouldBeEmpty()
    }

    @Test
    fun `buildScoreCacheUpsertBody serializes valid entries and skips blank keys`() {
        val scores = MangaReviewScores(
            updatedAt = 1000L,
            averageScore = 8.5,
            anilist = ReviewSiteScore(score = 8.5, rawScore = 85.0, scale = 100, remoteId = 42L),
            mangadex = ReviewSiteScore(score = 8.5, rawScore = 8.5, scale = 10, remoteKey = "uuid-1"),
            review = ReviewExcerpt(source = "AniList", summary = "Great read", rating = 88),
            reviewFetched = true,
            partial = false,
        )
        val body = MeowmiSupabaseClient.buildScoreCacheUpsertBody(
            listOf("!!!" to scores, "Blue Box!" to scores),
        )
        body.shouldNotBeNull()
        val root = Json.parseToJsonElement(body).jsonObject
        val items = root["items"]!!.jsonArray
        items.size shouldBe 1
        val item = items[0].jsonObject
        item["title_key"]?.jsonPrimitive?.content shouldBe "blue box"
        item["display_title"]?.jsonPrimitive?.content shouldBe "Blue Box!"
        item["sites"]!!.jsonObject.keys shouldContainExactlyInAnyOrder listOf("anilist", "mangadex")
    }

    @Test
    fun `buildSyncPulseBody formats drive_synced and reading_position payloads`() {
        val nowMs = 1_700_000_000_000L
        val driveJson = MeowmiSupabaseClient.buildSyncPulseBody(
            userId = "user-1",
            deviceId = "dev-android",
            eventKind = MeowmiSupabaseClient.EVENT_DRIVE_SYNCED,
            driveSyncedAt = nowMs,
            nowMs = nowMs,
        )
        val driveObj = Json.parseToJsonElement(driveJson).jsonObject
        driveObj["user_id"]?.jsonPrimitive?.content shouldBe "user-1"
        driveObj["device_id"]?.jsonPrimitive?.content shouldBe "dev-android"
        driveObj["platform"]?.jsonPrimitive?.content shouldBe "android"
        driveObj["event_kind"]?.jsonPrimitive?.content shouldBe "drive_synced"
        driveObj["drive_synced_at"]?.jsonPrimitive?.longOrNull shouldBe nowMs

        val readJson = MeowmiSupabaseClient.buildSyncPulseBody(
            userId = "user-1",
            deviceId = "dev-android",
            eventKind = MeowmiSupabaseClient.EVENT_READING_POSITION,
            mangaKey = "123|/manga/test",
            mangaTitle = "Test Manga",
            chapterNumber = 12.5,
            pageIndex = 4,
            pageCount = 20,
            nowMs = nowMs,
        )
        val readObj = Json.parseToJsonElement(readJson).jsonObject
        readObj["event_kind"]?.jsonPrimitive?.content shouldBe "reading_position"
        readObj["manga_key"]?.jsonPrimitive?.content shouldBe "123|/manga/test"
        readObj["chapter_number"]?.jsonPrimitive?.doubleOrNull shouldBe 12.5
        readObj["page_index"]?.jsonPrimitive?.intOrNull shouldBe 4
        readObj["page_count"]?.jsonPrimitive?.intOrNull shouldBe 20
    }

    @Test
    fun `parseRealtimePulseRecord handles inserts and updates and ignores system messages`() {
        val updateJson = """
            {
              "topic": "realtime:public:meowmi_sync_pulses",
              "event": "postgres_changes",
              "payload": {
                "data": {
                  "type": "UPDATE",
                  "record": {
                    "user_id": "u1",
                    "device_id": "pc-1",
                    "platform": "windows",
                    "event_kind": "reading_position",
                    "manga_key": "123|/m/1",
                    "manga_title": "Berserk",
                    "chapter_number": 364.0,
                    "page_index": 12,
                    "page_count": 24,
                    "updated_at": "2026-12-30T12:00:00Z"
                  }
                }
              },
              "ref": null
            }
        """.trimIndent()
        val pulse = MeowmiSupabaseRealtimeClient.parseRealtimePulseRecord(updateJson)
        pulse.shouldNotBeNull()
        pulse.deviceId shouldBe "pc-1"
        pulse.platform shouldBe "windows"
        pulse.eventKind shouldBe "reading_position"
        pulse.chapterNumber shouldBe 364.0
        pulse.pageIndex shouldBe 12
        pulse.pageCount shouldBe 24

        val insertJson = updateJson.replace("\"UPDATE\"", "\"INSERT\"").replace("pc-1", "pc-2")
        MeowmiSupabaseRealtimeClient.parseRealtimePulseRecord(insertJson)?.deviceId shouldBe "pc-2"

        val deleteJson = updateJson.replace("\"UPDATE\"", "\"DELETE\"")
        MeowmiSupabaseRealtimeClient.parseRealtimePulseRecord(deleteJson).shouldBeNull()

        val heartbeat = MeowmiSupabaseRealtimeClient.buildHeartbeatMessage("7")
        MeowmiSupabaseRealtimeClient.parseRealtimePulseRecord(heartbeat).shouldBeNull()

        val systemMsg = """{"topic":"realtime:public:meowmi_sync_pulses","event":"system","payload":{"status":"ok"}}"""
        MeowmiSupabaseRealtimeClient.parseRealtimePulseRecord(systemMsg).shouldBeNull()

        MeowmiSupabaseRealtimeClient.parseRealtimePulseRecord("{not-json").shouldBeNull()
    }

    @Test
    fun `isJoinAck validates matching ref and ok status`() {
        val ack = """{"event":"phx_reply","payload":{"status":"ok","response":{}},"ref":"3"}"""
        MeowmiSupabaseRealtimeClient.isJoinAck(ack, "3") shouldBe true
        MeowmiSupabaseRealtimeClient.isJoinAck(ack, "4") shouldBe false

        val errAck = """{"event":"phx_reply","payload":{"status":"error","response":{}},"ref":"3"}"""
        MeowmiSupabaseRealtimeClient.isJoinAck(errAck, "3") shouldBe false
    }
}
