package app.tachimeowmi.sync

import android.content.Context
import android.content.SharedPreferences
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@Execution(ExecutionMode.CONCURRENT)
class MeowmiReadingAnchorTest {

    private class InMemoryAnchorStore : MeowmiReadingAnchor.Store {
        val values = ConcurrentHashMap<String, String>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String) {
            values[key] = value
        }
    }

    private fun fakePrefsContext(backing: ConcurrentHashMap<String, String>): Pair<Context, SharedPreferences.Editor> {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            val key = firstArg<String>()
            val value = secondArg<String?>()
            if (value == null) backing.remove(key) else backing[key] = value
            editor
        }
        every { editor.apply() } returns Unit

        val prefs = mockk<SharedPreferences>()
        every { prefs.getString(any(), any()) } answers {
            backing[firstArg<String>()] ?: secondArg<String?>()
        }
        every { prefs.edit() } returns editor

        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every {
            context.getSharedPreferences(MeowmiReadingAnchor.PREFS_NAME, Context.MODE_PRIVATE)
        } returns prefs

        return context to editor
    }

    @Test
    fun `save and restore use app-private prefs non-blocking and require exact url page and pageCount`() {
        val backing = ConcurrentHashMap<String, String>()
        val (context, editor) = fakePrefsContext(backing)

        MeowmiReadingAnchor.save(
            context = context,
            mangaId = 42L,
            chapterUrl = "/manga/1/ch/7",
            page = 0,
            pageCount = 18,
            fraction = 0.375f,
        )

        verify(atLeast = 1) { editor.apply() }
        verify(exactly = 0) { editor.commit() }

        MeowmiReadingAnchor.restore(
            context = context,
            mangaId = 42L,
            chapterUrl = "/manga/1/ch/7",
            page = 0,
            pageCount = 18,
        ) shouldBe 0.375f

        // Exact match checks: URL, page, pageCount, and mangaId must all match
        MeowmiReadingAnchor.restore(context, 42L, "/manga/1/ch/7 ", 0, 18).shouldBeNull()
        MeowmiReadingAnchor.restore(context, 42L, "/manga/1/ch/8", 0, 18).shouldBeNull()
        MeowmiReadingAnchor.restore(context, 42L, "/manga/1/ch/7", 1, 18).shouldBeNull()
        MeowmiReadingAnchor.restore(context, 42L, "/manga/1/ch/7", 0, 19).shouldBeNull()
        MeowmiReadingAnchor.restore(context, 43L, "/manga/1/ch/7", 0, 18).shouldBeNull()

        // Isolated Context has no state pollution
        val (otherContext, _) = fakePrefsContext(ConcurrentHashMap())
        MeowmiReadingAnchor.restore(otherContext, 42L, "/manga/1/ch/7", 0, 18).shouldBeNull()
    }

    @Test
    fun `save validates zero-based page bounds clamps finite fraction and rejects invalid inputs without pollution`() {
        val store = InMemoryAnchorStore()

        // Reject invalid inputs cleanly
        MeowmiReadingAnchor.saveToStore(store, 0L, "/ch/1", 0, 10, 0.5f, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(store, -5L, "/ch/1", 0, 10, 0.5f, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(store, 1L, "   ", 0, 10, 0.5f, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", -1, 10, 0.5f, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 10, 10, 0.5f, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 0, 0, 0.5f, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 0, -2, 0.5f, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 0, 10, Float.NaN, nowMs = 1_000L) shouldBe false
        MeowmiReadingAnchor.saveToStore(
            store,
            1L,
            "/ch/1",
            0,
            10,
            Float.POSITIVE_INFINITY,
            nowMs = 1_000L,
        ) shouldBe false
        MeowmiReadingAnchor.saveToStore(
            store,
            1L,
            "/ch/1",
            0,
            10,
            Float.NEGATIVE_INFINITY,
            nowMs = 1_000L,
        ) shouldBe false
        store.values.isEmpty() shouldBe true

        // Valid last zero-based page + clamping finite overscroll fractions
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 9, 10, -0.2f, nowMs = 1_000L) shouldBe true
        MeowmiReadingAnchor.restoreFromStore(store, 1L, "/ch/1", 9, 10) shouldBe 0.0f

        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 9, 10, 1.3f, nowMs = 1_000L) shouldBe true
        MeowmiReadingAnchor.restoreFromStore(store, 1L, "/ch/1", 9, 10) shouldBe 1.0f

        // Same-millisecond save bumps updatedAt monotonically so the newer local scroll wins
        val parsed = MeowmiReadingAnchor.parse(MeowmiReadingAnchor.exportFromStore(store, 1L)).shouldNotBeNull()
        parsed.updatedAt shouldBe 1_001L

        // Identical position save is a no-op and does not bump updatedAt
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 9, 10, 1.0f, nowMs = 2_000L) shouldBe false
        MeowmiReadingAnchor.parse(MeowmiReadingAnchor.exportFromStore(store, 1L))?.updatedAt shouldBe 1_001L

        // Subsequent invalid call does not clobber existing valid state
        MeowmiReadingAnchor.saveToStore(store, 1L, "/ch/1", 9, 10, Float.NaN, nowMs = 3_000L) shouldBe false
        MeowmiReadingAnchor.restoreFromStore(store, 1L, "/ch/1", 9, 10) shouldBe 1.0f

        // Monotonic increment is guarded at JS Number.MAX_SAFE_INTEGER (9007199254740991)
        MeowmiReadingAnchor.saveToStore(
            store,
            2L,
            "/ch/max",
            0,
            5,
            0.2f,
            nowMs = MeowmiReadingAnchor.MAX_UPDATED_AT_MS + 100L,
        ) shouldBe true
        val cappedFirst = MeowmiReadingAnchor.parse(MeowmiReadingAnchor.exportFromStore(store, 2L)).shouldNotBeNull()
        cappedFirst.updatedAt shouldBe MeowmiReadingAnchor.MAX_UPDATED_AT_MS

        MeowmiReadingAnchor.saveToStore(
            store,
            2L,
            "/ch/max",
            1,
            5,
            0.4f,
            nowMs = MeowmiReadingAnchor.MAX_UPDATED_AT_MS,
        ) shouldBe true
        val cappedSecond = MeowmiReadingAnchor.parse(MeowmiReadingAnchor.exportFromStore(store, 2L)).shouldNotBeNull()
        cappedSecond.updatedAt shouldBe MeowmiReadingAnchor.MAX_UPDATED_AT_MS
    }

    @Test
    fun `parse filters invalid malformed out-of-range and oversize anchors while ignoring unknown fields`() {
        val validWithExtra = """{"chapterUrl":"/ch/5","page":2,"pageCount":12,""" +
            """"offsetPpm":450000,"updatedAt":5000,"v":2,"extra":{"x":1}}"""
        val parsed = MeowmiReadingAnchor.parse(validWithExtra).shouldNotBeNull()
        parsed.chapterUrl shouldBe "/ch/5"
        parsed.page shouldBe 2
        parsed.pageCount shouldBe 12
        parsed.offsetPpm shouldBe 450_000
        parsed.updatedAt shouldBe 5_000L
        MeowmiReadingAnchor.sanitizeRaw(validWithExtra) shouldBe validWithExtra

        // Exact 8192-byte ASCII payload is accepted; 8193 bytes is rejected
        val prefix = """{"chapterUrl":"/"""
        val suffix = """","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}"""
        val maxUrlFill = "a".repeat(MeowmiReadingAnchor.MAX_RAW_BYTES - prefix.length - suffix.length)
        val exactLimit = "$prefix$maxUrlFill$suffix"
        exactLimit.length shouldBe MeowmiReadingAnchor.MAX_RAW_BYTES
        MeowmiReadingAnchor.parse(exactLimit).shouldNotBeNull()

        val overLimitAscii = "$prefix${maxUrlFill}b$suffix"
        overLimitAscii.length shouldBe MeowmiReadingAnchor.MAX_RAW_BYTES + 1
        MeowmiReadingAnchor.parse(overLimitAscii).shouldBeNull()

        // Multi-byte UTF-8 exceeding 8192 bytes even with fewer than 8192 UTF-16 chars is rejected
        val multiByteOverLimit = "$prefix${"\u3042".repeat(2800)}$suffix"
        (multiByteOverLimit.length < MeowmiReadingAnchor.MAX_RAW_BYTES) shouldBe true
        (multiByteOverLimit.toByteArray(Charsets.UTF_8).size > MeowmiReadingAnchor.MAX_RAW_BYTES) shouldBe true
        MeowmiReadingAnchor.parse(multiByteOverLimit).shouldBeNull()

        val invalidSamples = listOf(
            null,
            "",
            "   ",
            "not json",
            "[]",
            "\"hello\"",
            "123",
            """{"chapterUrl":"","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"   ","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":123,"page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":"0","pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":0.5,"pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":true,"pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":-1,"pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":1,"pageCount":1,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":0,"pageCount":0,"offsetPpm":0,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":-1,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":1000001,"updatedAt":1}""",
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":0}""",
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":-50}""",
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":9007199254740992}""",
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":9223372036854775807}""",
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":0}""",
        )
        for (sample in invalidSamples) {
            MeowmiReadingAnchor.parse(sample).shouldBeNull()
            MeowmiReadingAnchor.sanitizeRaw(sample).shouldBeNull()
        }

        // Exact JS Number.MAX_SAFE_INTEGER timestamp is accepted
        val maxSafeSample =
            """{"chapterUrl":"/c","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":9007199254740991}"""
        MeowmiReadingAnchor.parse(maxSafeSample)?.updatedAt shouldBe MeowmiReadingAnchor.MAX_UPDATED_AT_MS
    }

    @Test
    fun `SyncMangaV1 serializes readingAnchor as optional JSON string and reads old envelopes cleanly`() {
        val olderJson = """{"schemaVersion":1,"manga":[{"source":1,"url":"/m/old","title":"Old","updatedAt":5}]}"""
        val decodedOld = MeowmiSyncCodec.decodeEnvelopeGzip(olderJson.toByteArray()).manga.single()
        decodedOld.readingAnchor.shouldBeNull()

        val encodedWithoutAnchor = MeowmiSyncJson.encodeToString(
            SyncEnvelopeV1.serializer(),
            SyncEnvelopeV1(manga = listOf(decodedOld)),
        )
        encodedWithoutAnchor shouldNotContain "readingAnchor"

        val rawAnchor = """{"chapterUrl":"/ch/2","page":3,"pageCount":20,"offsetPpm":625000,"updatedAt":9000}"""
        val envelopeWithAnchor = SyncEnvelopeV1(
            manga = listOf(decodedOld.copy(readingAnchor = rawAnchor)),
        )
        val encodedText = MeowmiSyncJson.encodeToString(SyncEnvelopeV1.serializer(), envelopeWithAnchor)
        encodedText shouldContain "\"readingAnchor\""

        // Wire check: readingAnchor must be a JSON string primitive, NOT a nested JSON object
        val root = Json.parseToJsonElement(encodedText).jsonObject
        val mangaElem = root["manga"]!!.jsonArray.single().jsonObject
        val anchorElem = mangaElem["readingAnchor"]
        (anchorElem is JsonPrimitive && anchorElem.isString) shouldBe true
        (anchorElem is JsonObject) shouldBe false

        val roundTrip = MeowmiSyncCodec.decodeEnvelopeGzip(
            MeowmiSyncCodec.encodeEnvelopeGzip(envelopeWithAnchor),
        ).manga.single()
        roundTrip.readingAnchor shouldBe rawAnchor
    }

    @Test
    fun `malformed wrong-type readingAnchor in envelope decodes as null without breaking envelope or encoding`() {
        val validRaw = """{"chapterUrl":"/ch/ok","page":1,"pageCount":8,"offsetPpm":500000,"updatedAt":7000}"""
        val escapedValid = validRaw.replace("\"", "\\\"")
        val nestedObjAnchor =
            """{"chapterUrl":"/ch/1","page":0,"pageCount":5,"offsetPpm":100,"updatedAt":10}"""
        val malformedEnvelopeJson = """
            {
              "schemaVersion": 1,
              "manga": [
                {"source":1,"url":"/m/obj","title":"Obj","readingAnchor":$nestedObjAnchor},
                {"source":1,"url":"/m/num","title":"Num","readingAnchor":12345},
                {"source":1,"url":"/m/bool","title":"Bool","readingAnchor":true},
                {"source":1,"url":"/m/arr","title":"Arr","readingAnchor":["/ch/1",0]},
                {"source":1,"url":"/m/null","title":"Null","readingAnchor":null},
                {"source":1,"url":"/m/missing","title":"Missing"},
                {"source":1,"url":"/m/badstr","title":"BadStr","readingAnchor":"not-json"},
                {"source":1,"url":"/m/valid","title":"Valid","readingAnchor":"$escapedValid"}
              ]
            }
        """.trimIndent()

        val decoded = MeowmiSyncCodec.decodeEnvelopeGzip(malformedEnvelopeJson.toByteArray(Charsets.UTF_8))
        val byUrl = decoded.manga.associateBy { it.url }

        byUrl.size shouldBe 8
        byUrl.getValue("/m/obj").readingAnchor.shouldBeNull()
        byUrl.getValue("/m/num").readingAnchor.shouldBeNull()
        byUrl.getValue("/m/bool").readingAnchor.shouldBeNull()
        byUrl.getValue("/m/arr").readingAnchor.shouldBeNull()
        byUrl.getValue("/m/null").readingAnchor.shouldBeNull()
        byUrl.getValue("/m/missing").readingAnchor.shouldBeNull()
        byUrl.getValue("/m/badstr").readingAnchor shouldBe "not-json"
        byUrl.getValue("/m/valid").readingAnchor shouldBe validRaw

        // Merger filters bad-string anchor to null while keeping valid sibling anchor intact
        val reduced = MeowmiSyncMerger.reduceEnvelopes(listOf(decoded)).manga.associateBy { it.url }
        reduced.getValue("/m/badstr").readingAnchor.shouldBeNull()
        reduced.getValue("/m/valid").readingAnchor shouldBe validRaw

        // Re-encoding a manga with null readingAnchor omits the field (unchanged wire encoding)
        val reencodedNullOnly = MeowmiSyncJson.encodeToString(
            SyncEnvelopeV1.serializer(),
            SyncEnvelopeV1(manga = listOf(byUrl.getValue("/m/obj"))),
        )
        reencodedNullOnly shouldNotContain "readingAnchor"
    }

    @Test
    fun `merge picks latest valid timestamp deterministically with lexical max raw tie-break independent of clocks`() {
        val olderAnchor =
            """{"chapterUrl":"/ch/1","page":1,"pageCount":10,"offsetPpm":100000,"updatedAt":2000}"""
        val newerAnchor =
            """{"chapterUrl":"/ch/2","page":4,"pageCount":15,"offsetPpm":750000,"updatedAt":5000,"futureTag":"pc"}"""
        val tieLowRaw =
            """{"chapterUrl":"/ch/a","page":2,"pageCount":10,"offsetPpm":200000,"updatedAt":5000}"""
        val tieHighRaw =
            """{"chapterUrl":"/ch/z","page":2,"pageCount":10,"offsetPpm":200000,"updatedAt":5000}"""
        val invalidAnchor = """{"chapterUrl":"/ch/bad","page":99,"pageCount":10,"offsetPpm":0,"updatedAt":999999}"""

        fun env(
            mangaUpdatedAt: Long,
            chapterFlags: Long,
            chapterModifiedAt: Long,
            anchor: String?,
        ): SyncEnvelopeV1 = SyncEnvelopeV1(
            manga = listOf(
                SyncMangaV1(
                    source = 1L,
                    url = "/m/anchor",
                    title = "Anchor Title",
                    chapterFlags = chapterFlags,
                    updatedAt = mangaUpdatedAt,
                    chapters = listOf(
                        SyncChapterV1(
                            url = "/ch/1",
                            read = true,
                            lastPageRead = 9L,
                            lastModifiedAt = chapterModifiedAt,
                        ),
                    ),
                    readingAnchor = anchor,
                ),
            ),
        )

        // Newer readingAnchor wins even when manga.updatedAt and chapter.lastModifiedAt are older
        val phoneNewerAnchor = env(
            mangaUpdatedAt = 1_000L,
            chapterFlags = 1L,
            chapterModifiedAt = 1_000L,
            anchor = newerAnchor,
        )
        val pcNewerMetaAndChapter = env(
            mangaUpdatedAt = 9_000L,
            chapterFlags = 4L,
            chapterModifiedAt = 9_000L,
            anchor = olderAnchor,
        )

        val mergedVariants = listOf(
            MeowmiSyncMerger.merge(phoneNewerAnchor, pcNewerMetaAndChapter).manga.single(),
            MeowmiSyncMerger.merge(pcNewerMetaAndChapter, phoneNewerAnchor).manga.single(),
        )
        for (merged in mergedVariants) {
            merged.updatedAt shouldBe 9_000L
            merged.chapterFlags shouldBe 4L
            merged.readingAnchor shouldBe newerAnchor
        }

        // Equal timestamp tie-break picks lexically max raw deterministically (Kotlin UTF-16 order)
        val tieA = env(1_000L, 0L, 0L, tieLowRaw)
        val tieB = env(1_000L, 0L, 0L, tieHighRaw)
        MeowmiSyncMerger.merge(tieA, tieB).manga.single().readingAnchor shouldBe tieHighRaw
        MeowmiSyncMerger.merge(tieB, tieA).manga.single().readingAnchor shouldBe tieHighRaw

        // UTF-16 order: BMP U+E000 sorts above surrogate pair U+10000 (0xD800 0xDC00)
        val suppChar = "\uD800\uDC00"
        val bmpChar = "\uE000"
        val tieSupplementary =
            """{"chapterUrl":"/ch/$suppChar","page":0,"pageCount":2,"offsetPpm":0,"updatedAt":5000}"""
        val tieBmpHigh =
            """{"chapterUrl":"/ch/$bmpChar","page":0,"pageCount":2,"offsetPpm":0,"updatedAt":5000}"""
        MeowmiReadingAnchor.mergeRaw(tieSupplementary, tieBmpHigh) shouldBe tieBmpHigh
        MeowmiReadingAnchor.mergeRaw(tieBmpHigh, tieSupplementary) shouldBe tieBmpHigh

        // Valid beats invalid/oversize/null, and invalid-only filters to null
        val invalidEnv = env(10_000L, 0L, 0L, invalidAnchor)
        val nullEnv = env(10_000L, 0L, 0L, null)
        MeowmiSyncMerger.merge(invalidEnv, phoneNewerAnchor).manga.single().readingAnchor shouldBe newerAnchor
        MeowmiSyncMerger.merge(phoneNewerAnchor, invalidEnv).manga.single().readingAnchor shouldBe newerAnchor
        MeowmiSyncMerger.merge(nullEnv, phoneNewerAnchor).manga.single().readingAnchor shouldBe newerAnchor
        MeowmiSyncMerger.merge(invalidEnv, nullEnv).manga.single().readingAnchor.shouldBeNull()
        MeowmiSyncMerger.reduceEnvelopes(listOf(invalidEnv)).manga.single().readingAnchor.shouldBeNull()

        // 3-way N-order associativity & commutativity across all 6 permutations
        val e1 = env(1_000L, 0L, 0L, olderAnchor)
        val e2 = env(2_000L, 0L, 0L, tieLowRaw)
        val e3 = env(3_000L, 0L, 0L, tieHighRaw)
        val expected = listOf(tieHighRaw, tieLowRaw).max()
        val permutations = listOf(
            listOf(e1, e2, e3),
            listOf(e1, e3, e2),
            listOf(e2, e1, e3),
            listOf(e2, e3, e1),
            listOf(e3, e1, e2),
            listOf(e3, e2, e1),
        )
        for (perm in permutations) {
            MeowmiSyncMerger.reduceEnvelopes(perm).manga.single().readingAnchor shouldBe expected
        }
    }

    @Test
    fun `export and import by local mangaId enforce newer-wins guard and ignore invalid remote payloads`() {
        val store = InMemoryAnchorStore()
        val localMangaId = 77L

        MeowmiReadingAnchor.saveToStore(
            store = store,
            mangaId = localMangaId,
            chapterUrl = "/ch/3",
            page = 2,
            pageCount = 10,
            fraction = 0.25f,
            nowMs = 5_000L,
        ) shouldBe true

        val exported = MeowmiReadingAnchor.exportFromStore(store, localMangaId).shouldNotBeNull()

        // Older remote anchor must NOT overwrite newer local anchor
        val olderRemote =
            """{"chapterUrl":"/ch/1","page":0,"pageCount":10,"offsetPpm":900000,"updatedAt":4999}"""
        MeowmiReadingAnchor.importToStore(store, localMangaId, olderRemote) shouldBe false
        MeowmiReadingAnchor.exportFromStore(store, localMangaId) shouldBe exported
        MeowmiReadingAnchor.restoreFromStore(store, localMangaId, "/ch/3", 2, 10) shouldBe 0.25f

        // Invalid or null remote anchor must NOT overwrite valid local anchor
        MeowmiReadingAnchor.importToStore(store, localMangaId, null) shouldBe false
        MeowmiReadingAnchor.importToStore(store, localMangaId, "{bad") shouldBe false
        MeowmiReadingAnchor.restoreFromStore(store, localMangaId, "/ch/3", 2, 10) shouldBe 0.25f

        // Newer remote anchor WITH unknown future fields overwrites local and preserves raw verbatim
        val newerRemote =
            """{"chapterUrl":"/ch/4","page":6,"pageCount":14,"offsetPpm":800000,"updatedAt":8000,"origin":"pc"}"""
        MeowmiReadingAnchor.importToStore(store, localMangaId, newerRemote) shouldBe true
        MeowmiReadingAnchor.exportFromStore(store, localMangaId) shouldBe newerRemote
        MeowmiReadingAnchor.restoreFromStore(store, localMangaId, "/ch/4", 6, 14) shouldBe 0.8f

        // Equal timestamp tie-break on import uses lexically max raw
        val tieGreater =
            """{"chapterUrl":"/ch/9","page":1,"pageCount":14,"offsetPpm":100000,"updatedAt":8000,"origin":"pc"}"""
        val tieLesser =
            """{"chapterUrl":"/ch/0","page":1,"pageCount":14,"offsetPpm":100000,"updatedAt":8000,"origin":"pc"}"""
        MeowmiReadingAnchor.importToStore(store, localMangaId, tieLesser) shouldBe false
        MeowmiReadingAnchor.importToStore(store, localMangaId, tieGreater) shouldBe true
        MeowmiReadingAnchor.exportFromStore(store, localMangaId) shouldBe tieGreater

        // Corrupt local prefs entry is never exported and is cleanly replaced on valid import
        store.putString(MeowmiReadingAnchor.keyForManga(88L), "corrupt-not-json")
        MeowmiReadingAnchor.exportFromStore(store, 88L).shouldBeNull()
        MeowmiReadingAnchor.restoreFromStore(store, 88L, "/ch/4", 6, 14).shouldBeNull()
        MeowmiReadingAnchor.importToStore(store, 88L, newerRemote) shouldBe true
        MeowmiReadingAnchor.restoreFromStore(store, 88L, "/ch/4", 6, 14) shouldBe 0.8f
    }

    @Test
    fun `concurrent save restore export and import remain thread safe`() {
        val store = InMemoryAnchorStore()
        val executor = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { worker ->
                Callable {
                    for (step in 1..50) {
                        val page = step % 10
                        val fraction = (step % 100) / 100f
                        MeowmiReadingAnchor.saveToStore(
                            store = store,
                            mangaId = 500L,
                            chapterUrl = "/ch/concurrent",
                            page = page,
                            pageCount = 10,
                            fraction = fraction,
                            nowMs = 10_000L + worker * 100L + step,
                        )
                        MeowmiReadingAnchor.restoreFromStore(store, 500L, "/ch/concurrent", page, 10)
                        val raw = MeowmiReadingAnchor.exportFromStore(store, 500L)
                        if (raw != null) {
                            MeowmiReadingAnchor.parse(raw).shouldNotBeNull()
                        }
                        val remote = MeowmiReadingAnchor.encode(
                            MeowmiReadingAnchor.ParsedAnchor(
                                chapterUrl = "/ch/concurrent",
                                page = page,
                                pageCount = 10,
                                offsetPpm = 500_000,
                                updatedAt = 10_000L + step,
                            ),
                        )
                        MeowmiReadingAnchor.importToStore(store, 500L, remote)
                    }
                }
            }
            executor.invokeAll(tasks).forEach { it.get() }
            MeowmiReadingAnchor.parse(MeowmiReadingAnchor.exportFromStore(store, 500L)).shouldNotBeNull()
        } finally {
            executor.shutdownNow()
        }
    }
}
