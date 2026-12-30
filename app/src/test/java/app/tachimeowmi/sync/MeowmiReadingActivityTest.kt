package app.tachimeowmi.sync

import android.content.Context
import android.content.SharedPreferences
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class MeowmiReadingActivityTest {
    private val a = "a".repeat(32)
    private val b = "b".repeat(32)
    private val day = "2024-02-29"
    private val valid = """["$day","$a",120,3]"""

    @Test
    fun `legacy missing and non-string fields still decode and null is omitted`() {
        for (value in listOf("null", "false", "12", "{}", "[]")) {
            val raw = """{"manga":[{"source":1,"url":"m","activityV1":$value}]}"""
            val envelope = MeowmiSyncCodec.decodeEnvelopeGzip(raw.encodeToByteArray())
            envelope.manga.single().activityV1.shouldBeNull()
            val json = MeowmiSyncJson.encodeToString(SyncEnvelopeV1.serializer(), envelope)
            json shouldNotContain "activityV1"
            MeowmiSyncCodec.decodeEnvelopeGzip(json.encodeToByteArray()) shouldBe envelope
        }
        val manga = SyncMangaV1(1, "m", activityV1 = "[$valid]")
        val bytes = MeowmiSyncCodec.encodeEnvelopeGzip(SyncEnvelopeV1(manga = listOf(manga)))
        MeowmiSyncCodec.decodeEnvelopeGzip(bytes).manga.single() shouldBe manga
    }

    @Test
    fun `malformed rows are isolated and byte limit applies before normalization`() {
        val invalid = listOf(
            "null",
            "{}",
            """["$day","$a",1]""",
            """["$day","$a",1,4,5]""",
            valid.replace(day, "2023-02-29"),
            valid.replace(day, "0000-01-01"),
            valid.replace(day, "2024-2-29"),
            valid.replace(a, a.uppercase()),
            valid.replace(a, "abc"),
            valid.replace("120", "86400001"),
            valid.replace(",3]", ",100001]"),
            valid.replace(",3]", ",-1]"),
            valid.replace("120", "\"120\""),
            valid.replace("120", "1.0"),
            valid.replace("120", "1e2"),
            valid.replace("120", "true"),
        ).joinToString(",")
        MeowmiReadingActivity.mergeRaw("[$invalid]", "broken").shouldBeNull()
        MeowmiReadingActivity.mergeRaw("[$invalid,$valid]", "{}") shouldBe "[$valid]"
        val atLimit = "[$valid]".padEnd(262_144)
        MeowmiReadingActivity.mergeRaw(atLimit, null) shouldBe "[$valid]"
        MeowmiReadingActivity.mergeRaw("$atLimit ", null).shouldBeNull()
        val multibyte = """[$valid,"${"界".repeat(90_000)}"]"""
        MeowmiReadingActivity.mergeRaw(multibyte, null).shouldBeNull()
    }

    @Test
    fun `merge maximizes each counter independently and leaves other clocks alone`() {
        val anchor = """{"chapterUrl":"c","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":8}"""
        val chapter = SyncChapterV1("c", lastModifiedAt = 7)
        val base = SyncMangaV1(1, "m", updatedAt = 6, chapters = listOf(chapter), readingAnchor = anchor)
        fun envelope(raw: String?) = SyncEnvelopeV1(manga = listOf(base.copy(activityV1 = raw)))
        val one = envelope("""[["$day","$b",5,1],$valid]""")
        val two = envelope("""[["$day","$a",220,1],["$day","$a",0,5]]""")
        val three = envelope(null)
        val expected = """[["$day","$a",220,5],["$day","$b",5,1]]"""
        for (inputs in listOf(listOf(one, two, three), listOf(three, two, one, two, one))) {
            val result = MeowmiSyncMerger.reduceEnvelopes(inputs).manga.single()
            result.activityV1 shouldBe expected
            result.updatedAt shouldBe 6L
            result.chapters.single().lastModifiedAt shouldBe 7L
            result.readingAnchor shouldBe anchor
        }
        MeowmiSyncMerger.reduceEnvelopes(listOf(envelope("bad"))).manga.single().activityV1.shouldBeNull()
    }

    @Test
    fun `vault after merge suppresses only activity on hidden titles and leaves disabled scope untouched`() {
        val visible = SyncMangaV1(1, "visible", activityV1 = "[$valid]", categories = listOf("Reading"))
        val hidden = visible.copy(url = "private", categories = listOf("Reading", "Secret"), notes = "keep")
        val removed = visible.copy(url = "removed", favorite = false)
        val merged = SyncEnvelopeV1(
            categories = listOf(SyncCategoryV1("Secret", isHiddenVault = true)),
            manga = listOf(visible, hidden, removed),
        )
        val remote = merged.copy(manga = listOf(hidden))
        fun scoped(library: Boolean, shelves: Boolean) = MeowmiCloudSyncManager.applyScopePreservation(
            merged = merged,
            remote = remote,
            syncLibrary = library,
            syncShelves = shelves,
            syncWorks = true,
            syncBookmarks = true,
        )
        for (shelves in listOf(true, false)) {
            scoped(false, shelves).manga shouldBe remote.manga
            scoped(true, shelves).manga shouldBe listOf(
                visible,
                hidden.copy(activityV1 = null),
                removed.copy(activityV1 = null),
            )
        }
    }

    @Test
    fun `retention uses newest day then largest device even with reversed inputs`() {
        val rows = (0..2048).map { """["$day","${it.toString(16).padStart(32, '0')}",1,0]""" }
        val next = """["2024-03-01","$a",1,0]"""
        val old = rows.reversed().joinToString(",", "[", "]")
        val expected = (rows.drop(2) + next).joinToString(",", "[", "]")
        MeowmiReadingActivity.mergeRaw(old, "[$next]") shouldBe expected
        MeowmiReadingActivity.mergeRaw("[$next]", old) shouldBe expected
        MeowmiReadingActivity.mergeRaw(expected, old) shouldBe expected
    }

    @Test
    fun `local deltas survive stale imports and remote replay while totals group by local date`() {
        val backing = mutableMapOf<String, String?>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            backing[firstArg<String>()] = secondArg<String?>()
            editor
        }
        val prefs = mockk<SharedPreferences>()
        every { prefs.edit() } returns editor
        every { prefs.getString(any(), null) } answers { backing[firstArg<String>()] }
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.getSharedPreferences(any(), Context.MODE_PRIVATE) } returns prefs

        with(MeowmiReadingActivity) {
            record(context, 1, day, 70, 0)
            val stale = exportRaw(context, 1).shouldNotBeNull()
            val device = Json.parseToJsonElement(stale).jsonArray.single().jsonArray[1].jsonPrimitive.content
            device.matches(Regex("[a-f0-9]{32}")) shouldBe true
            record(context, 1, day, 30, 1)
            record(context, 1, "2024-03-01", 100, 1)
            importRaw(context, 1, stale)
            repeat(2) { importRaw(context, 1, "[$valid]") }
            read(context, 1) shouldBe listOf(
                MeowmiReadingActivity.Day(day, 220L, 4),
                MeowmiReadingActivity.Day("2024-03-01", 100L, 1),
            )
            record(context, 2, "2024-02-30", 1, 1)
            record(context, 2, day, -1, 1)
            record(context, 2, day, 0, 0)
            exportRaw(context, 2).shouldBeNull()
            record(context, 2, day, 1, 1)
            record(context, 2, day, Long.MAX_VALUE, Int.MAX_VALUE)
            exportRaw(context, 2) shouldBe """[["$day","$device",86400000,100000]]"""
        }
    }
}
