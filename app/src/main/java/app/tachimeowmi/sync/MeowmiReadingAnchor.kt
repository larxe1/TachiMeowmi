package app.tachimeowmi.sync

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * Thread-safe, non-blocking persistence and sync codec for per-manga precise reading resume anchors.
 *
 * Wire format stored in app-private [SharedPreferences] and carried in [SyncMangaV1.readingAnchor]
 * is raw JSON text:
 * `{"chapterUrl": string, "page": int, "pageCount": int, "offsetPpm": int, "updatedAt": long}`
 * where `page` is zero-based (`0 until pageCount`), `offsetPpm` is `0..1_000_000`, and `updatedAt`
 * is a positive epoch millisecond timestamp bounded by JS `Number.MAX_SAFE_INTEGER` (`9007199254740991`).
 */
object MeowmiReadingAnchor {
    internal const val PREFS_NAME = "meowmi_reading_anchors"
    internal const val MAX_RAW_BYTES = 8192
    internal const val OFFSET_PPM_MAX = 1_000_000
    internal const val MAX_UPDATED_AT_MS = 9_007_199_254_740_991L

    private val lock = Any()
    private val anchorJson: Json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    internal data class ParsedAnchor(
        val chapterUrl: String,
        val page: Int,
        val pageCount: Int,
        val offsetPpm: Int,
        val updatedAt: Long,
    )

    internal interface Store {
        fun getString(key: String): String?
        fun putString(key: String, value: String)
    }

    private class SharedPrefsStore(
        private val prefs: SharedPreferences,
    ) : Store {
        override fun getString(key: String): String? = prefs.getString(key, null)

        override fun putString(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }
    }

    fun save(
        context: Context,
        mangaId: Long,
        chapterUrl: String,
        page: Int,
        pageCount: Int,
        fraction: Float,
    ) {
        saveToStore(
            store = SharedPrefsStore(resolvePrefs(context)),
            mangaId = mangaId,
            chapterUrl = chapterUrl,
            page = page,
            pageCount = pageCount,
            fraction = fraction,
        )
    }

    fun restore(
        context: Context,
        mangaId: Long,
        chapterUrl: String,
        page: Int,
        pageCount: Int,
    ): Float? {
        return restoreFromStore(
            store = SharedPrefsStore(resolvePrefs(context)),
            mangaId = mangaId,
            chapterUrl = chapterUrl,
            page = page,
            pageCount = pageCount,
        )
    }

    internal fun exportRaw(context: Context, mangaId: Long): String? {
        return exportFromStore(
            store = SharedPrefsStore(resolvePrefs(context)),
            mangaId = mangaId,
        )
    }

    internal fun importRaw(context: Context, mangaId: Long, rawAnchor: String?): Boolean {
        return importToStore(
            store = SharedPrefsStore(resolvePrefs(context)),
            mangaId = mangaId,
            rawAnchor = rawAnchor,
        )
    }

    internal fun saveToStore(
        store: Store,
        mangaId: Long,
        chapterUrl: String,
        page: Int,
        pageCount: Int,
        fraction: Float,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!isValidMangaId(mangaId)) return false
        if (chapterUrl.isBlank()) return false
        if (pageCount <= 0 || page !in 0 until pageCount) return false
        if (!fraction.isFinite()) return false

        val offsetPpm = fractionToOffsetPpm(fraction)
        val key = keyForManga(mangaId)

        synchronized(lock) {
            val existing = parse(store.getString(key))
            if (existing != null &&
                existing.chapterUrl == chapterUrl &&
                existing.page == page &&
                existing.pageCount == pageCount &&
                existing.offsetPpm == offsetPpm
            ) {
                return false
            }

            val baseNow = nowMs.coerceIn(1L, MAX_UPDATED_AT_MS)
            val updatedAt = when {
                existing == null -> baseNow
                existing.updatedAt >= baseNow && existing.updatedAt < MAX_UPDATED_AT_MS -> existing.updatedAt + 1L
                existing.updatedAt >= baseNow -> MAX_UPDATED_AT_MS
                else -> baseNow
            }

            val encoded = encode(
                ParsedAnchor(
                    chapterUrl = chapterUrl,
                    page = page,
                    pageCount = pageCount,
                    offsetPpm = offsetPpm,
                    updatedAt = updatedAt,
                ),
            )
            if (!isWithinSizeLimit(encoded)) return false

            store.putString(key, encoded)
            return true
        }
    }

    internal fun restoreFromStore(
        store: Store,
        mangaId: Long,
        chapterUrl: String,
        page: Int,
        pageCount: Int,
    ): Float? {
        if (!isValidMangaId(mangaId)) return null
        if (chapterUrl.isBlank()) return null
        if (pageCount <= 0 || page !in 0 until pageCount) return null

        val raw = synchronized(lock) {
            store.getString(keyForManga(mangaId))
        }
        val parsed = parse(raw) ?: return null
        if (parsed.chapterUrl != chapterUrl || parsed.page != page || parsed.pageCount != pageCount) {
            return null
        }
        return parsed.offsetPpm.toFloat() / OFFSET_PPM_MAX.toFloat()
    }

    internal fun exportFromStore(store: Store, mangaId: Long): String? {
        if (!isValidMangaId(mangaId)) return null
        val raw = synchronized(lock) {
            store.getString(keyForManga(mangaId))
        }
        return sanitizeRaw(raw)
    }

    internal fun importToStore(
        store: Store,
        mangaId: Long,
        rawAnchor: String?,
    ): Boolean {
        if (!isValidMangaId(mangaId)) return false
        val incoming = parse(rawAnchor) ?: return false
        val incomingRaw = rawAnchor!!
        val key = keyForManga(mangaId)

        synchronized(lock) {
            val currentRaw = store.getString(key)
            val current = parse(currentRaw)
            val shouldWrite = when {
                current == null -> true
                incoming.updatedAt > current.updatedAt -> true
                incoming.updatedAt < current.updatedAt -> false
                else -> incomingRaw > currentRaw!!
            }
            if (!shouldWrite) return false
            store.putString(key, incomingRaw)
            return true
        }
    }

    internal fun parse(raw: String?): ParsedAnchor? {
        if (raw == null || raw.isBlank()) return null
        if (!isWithinSizeLimit(raw)) return null

        val element = runCatching { anchorJson.parseToJsonElement(raw) }.getOrNull() ?: return null
        val obj = element as? JsonObject ?: return null

        val chapterUrlPrim = obj["chapterUrl"] as? JsonPrimitive ?: return null
        if (!chapterUrlPrim.isString) return null
        val chapterUrl = chapterUrlPrim.content
        if (chapterUrl.isBlank()) return null

        val page = strictInt(obj, "page") ?: return null
        val pageCount = strictInt(obj, "pageCount") ?: return null
        val offsetPpm = strictInt(obj, "offsetPpm") ?: return null
        val updatedAt = strictLong(obj, "updatedAt") ?: return null

        if (pageCount <= 0) return null
        if (page !in 0 until pageCount) return null
        if (offsetPpm !in 0..OFFSET_PPM_MAX) return null
        if (updatedAt !in 1L..MAX_UPDATED_AT_MS) return null

        return ParsedAnchor(
            chapterUrl = chapterUrl,
            page = page,
            pageCount = pageCount,
            offsetPpm = offsetPpm,
            updatedAt = updatedAt,
        )
    }

    internal fun sanitizeRaw(raw: String?): String? {
        return if (parse(raw) != null) raw else null
    }

    internal fun encode(anchor: ParsedAnchor): String {
        val obj = buildJsonObject {
            put("chapterUrl", anchor.chapterUrl)
            put("page", anchor.page)
            put("pageCount", anchor.pageCount)
            put("offsetPpm", anchor.offsetPpm)
            put("updatedAt", anchor.updatedAt)
        }
        return anchorJson.encodeToString(JsonObject.serializer(), obj)
    }

    /**
     * Deterministic, commutative, associative, and idempotent merge of two raw anchor JSON strings.
     *
     * Filters invalid and oversized (`> 8192`) payloads, picks the latest valid `updatedAt`,
     * breaks equal-timestamp ties by lexicographically maximum raw string (Kotlin UTF-16 order),
     * and preserves the winning raw payload verbatim so unknown/future fields forward harmlessly.
     */
    internal fun mergeRaw(localRaw: String?, remoteRaw: String?): String? {
        val localParsed = parse(localRaw)
        val remoteParsed = parse(remoteRaw)
        return when {
            localParsed != null && remoteParsed != null -> {
                val a = localRaw!!
                val b = remoteRaw!!
                when {
                    localParsed.updatedAt > remoteParsed.updatedAt -> a
                    remoteParsed.updatedAt > localParsed.updatedAt -> b
                    else -> if (a >= b) a else b
                }
            }
            localParsed != null -> localRaw
            remoteParsed != null -> remoteRaw
            else -> null
        }
    }

    internal fun keyForManga(mangaId: Long): String = "manga_$mangaId"

    private fun isValidMangaId(mangaId: Long): Boolean = mangaId > 0L

    private fun isWithinSizeLimit(raw: String): Boolean {
        return raw.length <= MAX_RAW_BYTES && raw.toByteArray(Charsets.UTF_8).size <= MAX_RAW_BYTES
    }

    private fun fractionToOffsetPpm(fraction: Float): Int {
        val clamped = fraction.coerceIn(0f, 1f).toDouble()
        return (clamped * OFFSET_PPM_MAX).roundToInt().coerceIn(0, OFFSET_PPM_MAX)
    }

    private fun strictInt(obj: JsonObject, key: String): Int? {
        val prim = obj[key] as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.content.toIntOrNull()
    }

    private fun strictLong(obj: JsonObject, key: String): Long? {
        val prim = obj[key] as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.content.toLongOrNull()
    }

    private fun resolvePrefs(context: Context): SharedPreferences {
        val appContext = context.applicationContext ?: context
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
