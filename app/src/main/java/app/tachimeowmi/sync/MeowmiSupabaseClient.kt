package app.tachimeowmi.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.data.MeowmiReviewScoreFetcher
import app.tachimeowmi.data.ReviewExcerpt
import app.tachimeowmi.data.ReviewSiteScore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit
import kotlin.time.Instant

data class SupabaseSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    val userId: String,
) {
    fun isValid(
        nowMs: Long = System.currentTimeMillis(),
        marginMs: Long = MeowmiSupabaseClient.SESSION_EXPIRY_MARGIN_MS,
    ): Boolean {
        return accessToken.isNotBlank() && userId.isNotBlank() && (expiresAtMs - nowMs) > marginMs
    }
}

@Inject
@SingleIn(AppScope::class)
class MeowmiSupabaseClient(
    context: Context,
    private val networkHelper: NetworkHelper,
) {
    private val prefs: SharedPreferences = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .connectTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val sessionMutex = Mutex()

    @Volatile
    private var cachedSession: SupabaseSession? = null

    @Volatile
    private var sessionLoadedFromPrefs: Boolean = false

    val isConfigured: Boolean
        get() = MeowmiSupabaseConfig.isConfigured

    fun getCachedSession(): SupabaseSession? {
        if (!sessionLoadedFromPrefs) {
            cachedSession = loadSessionFromPrefs()
            sessionLoadedFromPrefs = true
        }
        return cachedSession
    }

    fun clearSession() {
        cachedSession = null
        sessionLoadedFromPrefs = true
        runCatching {
            prefs.edit {
                clear()
            }
        }
    }

    suspend fun ensureValidSession(
        googleAccessToken: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SupabaseSession? = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext null
        val baseUrl = MeowmiSupabaseConfig.url
        val apiKey = MeowmiSupabaseConfig.publishableKey

        sessionMutex.withLock {
            val current = getCachedSession()
            if (current != null && current.isValid(nowMs)) {
                return@withLock current
            }

            if (current != null && current.refreshToken.isNotBlank()) {
                val refreshed = refreshSession(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    refreshToken = current.refreshToken,
                    nowMs = nowMs,
                )
                if (refreshed != null) {
                    saveSession(refreshed)
                    return@withLock refreshed
                }
            }

            val cleanGoogleToken = googleAccessToken?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withLock null

            val exchanged = exchangeGoogleToken(
                baseUrl = baseUrl,
                apiKey = apiKey,
                googleAccessToken = cleanGoogleToken,
                nowMs = nowMs,
            )
            if (exchanged != null) {
                saveSession(exchanged)
                return@withLock exchanged
            }

            null
        }
    }

    /**
     * Batch-reads shared review scores from Supabase in chunks of <= 40 normalized keys.
     * Falls back silently to an empty map on any error, timeout, or unconfigured environment.
     */
    suspend fun fetchBatchReviewScores(
        titlesByMangaId: Map<Long, String>,
        nowMs: Long = System.currentTimeMillis(),
    ): Map<Long, MangaReviewScores> = withContext(Dispatchers.IO) {
        if (!isConfigured || titlesByMangaId.isEmpty()) return@withContext emptyMap()

        val keyToMangaIds = LinkedHashMap<String, MutableList<Long>>()
        for ((mangaId, title) in titlesByMangaId) {
            val key = MeowmiSupabaseConfig.normalizeScoreCacheTitleKey(title)
            if (key.isEmpty()) continue
            keyToMangaIds.getOrPut(key) { mutableListOf() }.add(mangaId)
        }
        if (keyToMangaIds.isEmpty()) return@withContext emptyMap()

        val baseUrl = MeowmiSupabaseConfig.url
        val apiKey = MeowmiSupabaseConfig.publishableKey
        val bearer = getCachedSession()?.takeIf { it.isValid(nowMs) }?.accessToken ?: apiKey
        val resolved = LinkedHashMap<Long, MangaReviewScores>()

        for (chunk in keyToMangaIds.keys.chunked(MeowmiSupabaseConfig.SCORE_CACHE_BATCH_SIZE)) {
            val requestUrl = buildReviewScoreCacheUrl(baseUrl, chunk) ?: continue
            val request = Request.Builder()
                .url(requestUrl)
                .header("apikey", apiKey)
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "application/json")
                .get()
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        logcat(LogPriority.WARN) {
                            "MeowmiSupabaseClient score cache GET HTTP ${response.code}"
                        }
                        return@use
                    }
                    val body = response.body.string()
                    val parsed = parseReviewScoreRows(body, nowMs)
                    for ((titleKey, scores) in parsed) {
                        val ids = keyToMangaIds[titleKey].orEmpty()
                        for (mangaId in ids) {
                            resolved[mangaId] = scores
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiSupabaseClient score cache batch read failed" }
            }
        }

        resolved
    }

    /**
     * Pushes non-private review scores to the shared Supabase cache via Edge Function.
     * Only runs when a valid Supabase session exists; swallows errors gracefully.
     */
    suspend fun upsertReviewScores(
        entries: List<Pair<String, MangaReviewScores>>,
        googleAccessToken: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isConfigured || entries.isEmpty()) return@withContext false
        val session = ensureValidSession(googleAccessToken) ?: return@withContext false
        val baseUrl = MeowmiSupabaseConfig.url
        val apiKey = MeowmiSupabaseConfig.publishableKey
        var allOk = true

        for (chunk in entries.chunked(MeowmiSupabaseConfig.SCORE_CACHE_BATCH_SIZE)) {
            val payload = buildScoreCacheUpsertBody(chunk) ?: continue
            val request = Request.Builder()
                .url("$baseUrl/functions/v1/meowmi-score-cache")
                .header("apikey", apiKey)
                .header("Authorization", "Bearer ${session.accessToken}")
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        allOk = false
                        logcat(LogPriority.WARN) {
                            "MeowmiSupabaseClient score cache POST HTTP ${response.code}"
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                allOk = false
                logcat(LogPriority.WARN, e) { "MeowmiSupabaseClient score cache upsert failed" }
            }
        }

        allOk
    }

    /**
     * Publishes a live sync or reading position pulse for the current device.
     * Silently ignores all errors so Google Drive sync and reading are never disrupted.
     */
    suspend fun publishSyncPulse(
        deviceId: String,
        eventKind: String,
        mangaKey: String? = null,
        mangaTitle: String? = null,
        chapterNumber: Double? = null,
        pageIndex: Int? = null,
        pageCount: Int? = null,
        driveSyncedAt: Long? = null,
        googleAccessToken: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isConfigured || deviceId.isBlank() || eventKind.isBlank()) return@withContext false
        val session = ensureValidSession(googleAccessToken, nowMs) ?: return@withContext false
        val baseUrl = MeowmiSupabaseConfig.url
        val apiKey = MeowmiSupabaseConfig.publishableKey

        val body = buildSyncPulseBody(
            userId = session.userId,
            deviceId = deviceId,
            eventKind = eventKind,
            mangaKey = mangaKey,
            mangaTitle = mangaTitle,
            chapterNumber = chapterNumber,
            pageIndex = pageIndex,
            pageCount = pageCount,
            driveSyncedAt = driveSyncedAt,
            nowMs = nowMs,
        )

        val request = Request.Builder()
            .url("$baseUrl/rest/v1/meowmi_sync_pulses?on_conflict=user_id,device_id")
            .header("apikey", apiKey)
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("Prefer", "resolution=merge-duplicates,return=minimal")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logcat(LogPriority.WARN) {
                        "MeowmiSupabaseClient pulse POST HTTP ${response.code}"
                    }
                    return@withContext false
                }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSupabaseClient pulse publish failed" }
            false
        }
    }

    private fun exchangeGoogleToken(
        baseUrl: String,
        apiKey: String,
        googleAccessToken: String,
        nowMs: Long,
    ): SupabaseSession? {
        val payload = buildJsonObject {
            put("googleAccessToken", googleAccessToken)
        }.toString()
        val request = Request.Builder()
            .url("$baseUrl/functions/v1/meowmi-sync-auth")
            .header("apikey", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logcat(LogPriority.WARN) {
                        "MeowmiSupabaseClient auth exchange HTTP ${response.code}"
                    }
                    return null
                }
                parseSessionResponse(response.body.string(), nowMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSupabaseClient auth exchange failed" }
            null
        }
    }

    private fun refreshSession(
        baseUrl: String,
        apiKey: String,
        refreshToken: String,
        nowMs: Long,
    ): SupabaseSession? {
        val payload = buildJsonObject {
            put("refresh_token", refreshToken)
        }.toString()
        val request = Request.Builder()
            .url("$baseUrl/auth/v1/token?grant_type=refresh_token")
            .header("apikey", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    logcat(LogPriority.WARN) {
                        "MeowmiSupabaseClient token refresh HTTP ${response.code}"
                    }
                    if (response.code == 400 || response.code == 401 || response.code == 403) {
                        clearSession()
                    }
                    return null
                }
                parseSessionResponse(response.body.string(), nowMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSupabaseClient token refresh failed" }
            null
        }
    }

    private fun loadSessionFromPrefs(): SupabaseSession? {
        val accessToken = prefs.getString(KEY_ACCESS_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null).orEmpty()
        val expiresAtMs = prefs.getLong(KEY_EXPIRES_AT_MS, 0L)
        val userId = prefs.getString(KEY_USER_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        return SupabaseSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = expiresAtMs,
            userId = userId,
        )
    }

    private fun saveSession(session: SupabaseSession) {
        cachedSession = session
        sessionLoadedFromPrefs = true
        runCatching {
            prefs.edit {
                putString(KEY_ACCESS_TOKEN, session.accessToken)
                putString(KEY_REFRESH_TOKEN, session.refreshToken)
                putLong(KEY_EXPIRES_AT_MS, session.expiresAtMs)
                putString(KEY_USER_ID, session.userId)
            }
        }
    }

    companion object {
        const val PREFS_NAME = "meowmi_supabase_session"
        const val EVENT_DRIVE_SYNCED = "drive_synced"
        const val EVENT_READING_POSITION = "reading_position"
        const val SESSION_EXPIRY_MARGIN_MS = 60_000L
        const val MAX_FUTURE_CLOCK_SKEW_MS = 86_400_000L

        private const val PLATFORM_ANDROID = "android"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT_MS = "expires_at_ms"
        private const val KEY_USER_ID = "user_id"
        private const val REQUEST_TIMEOUT_SECONDS = 8L
        private const val CALL_TIMEOUT_SECONDS = 10L
        private const val SCORE_CACHE_SELECT =
            "title_key,display_title,schema_version,average_score,sites,review,review_fetched,partial,updated_at"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val lenientJson = Json { ignoreUnknownKeys = true }

        internal fun parseSessionResponse(
            jsonText: String,
            nowMs: Long = System.currentTimeMillis(),
        ): SupabaseSession? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val accessToken = root.string("access_token")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val refreshToken = root.string("refresh_token")?.trim().orEmpty()
                val userId = root.string("user_id")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: (root["user"] as? JsonObject)?.string("id")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return null
                val rawExpiresAt = root.long("expires_at")
                val expiresIn = root.long("expires_in")
                val expiresAtMs = when {
                    rawExpiresAt != null && rawExpiresAt > 10_000_000_000L -> rawExpiresAt
                    rawExpiresAt != null && rawExpiresAt > 0L -> rawExpiresAt * 1000L
                    expiresIn != null && expiresIn > 0L -> nowMs + (expiresIn * 1000L)
                    else -> nowMs + 3_600_000L
                }
                SupabaseSession(
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    expiresAtMs = expiresAtMs,
                    userId = userId,
                )
            } catch (_: Exception) {
                null
            }
        }

        internal fun buildReviewScoreCacheUrl(
            baseUrl: String,
            titleKeys: List<String>,
        ): String? {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val cleanKeys = titleKeys
                .map { MeowmiSupabaseConfig.normalizeScoreCacheTitleKey(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            if (cleanBase.isEmpty() || cleanKeys.isEmpty()) return null
            val httpUrl = "$cleanBase/rest/v1/meowmi_review_score_cache".toHttpUrlOrNull() ?: return null
            return httpUrl.newBuilder()
                .addEncodedQueryParameter("title_key", MeowmiSupabaseConfig.encodePostgrestInQuery(cleanKeys))
                .addQueryParameter("select", SCORE_CACHE_SELECT)
                .build()
                .toString()
        }

        internal fun parseReviewScoreRows(
            jsonText: String,
            nowMs: Long = System.currentTimeMillis(),
            ttlMs: Long = MeowmiSupabaseConfig.SCORE_CACHE_TTL_MS,
        ): Map<String, MangaReviewScores> {
            return try {
                val arr = lenientJson.parseToJsonElement(jsonText) as? JsonArray ?: return emptyMap()
                val result = LinkedHashMap<String, MangaReviewScores>()
                for (element in arr) {
                    val obj = element as? JsonObject ?: continue
                    val titleKey = obj.string("title_key")
                        ?.let { MeowmiSupabaseConfig.normalizeScoreCacheTitleKey(it) }
                        ?.takeIf { it.isNotEmpty() }
                        ?: continue
                    val updatedAtMs = parseIsoToEpochMs(obj.string("updated_at")) ?: continue
                    val age = nowMs - updatedAtMs
                    if (age < -MAX_FUTURE_CLOCK_SKEW_MS || age >= ttlMs) continue

                    val schemaVersion = obj.int("schema_version") ?: 1
                    if (schemaVersion < 1) continue

                    val sitesObj = obj["sites"] as? JsonObject
                    val anilist = parseSiteScore(sitesObj?.get("anilist") as? JsonObject)
                    val mal = parseSiteScore(sitesObj?.get("mal") as? JsonObject)
                    val mangaUpdates = parseSiteScore(sitesObj?.get("mangaupdates") as? JsonObject)
                    val mangadex = parseSiteScore(sitesObj?.get("mangadex") as? JsonObject)

                    val avgFromSites = MeowmiReviewScoreFetcher.normalizeAndAverageScores(
                        anilist = anilist,
                        mal = mal,
                        mangaUpdates = mangaUpdates,
                        mangadex = mangadex,
                    )
                    val avgFromRow = obj.double("average_score")
                        ?.takeIf { it.isFinite() && it > 0.0 && it <= 10.0 }
                        ?.let { MeowmiReviewScoreFetcher.roundTo2Decimals(it) }
                    val averageScore = avgFromSites ?: avgFromRow
                    val review = parseReviewExcerpt(obj["review"] as? JsonObject)
                    val reviewFetched = obj.boolean("review_fetched") == true || review != null
                    val partial = obj.boolean("partial") == true

                    result[titleKey] = MangaReviewScores(
                        version = MeowmiReviewScoreFetcher.CURRENT_SCHEMA_VERSION,
                        updatedAt = updatedAtMs,
                        averageScore = averageScore,
                        anilist = anilist,
                        mal = mal,
                        mangaUpdates = mangaUpdates,
                        mangadex = mangadex,
                        review = review,
                        reviewFetched = reviewFetched,
                        partial = partial,
                    )
                }
                result
            } catch (_: Exception) {
                emptyMap()
            }
        }

        internal fun buildScoreCacheUpsertBody(
            entries: List<Pair<String, MangaReviewScores>>,
        ): String? {
            val items = buildJsonArray {
                for ((rawTitle, scores) in entries) {
                    val displayTitle = rawTitle.trim().take(240)
                    val titleKey = MeowmiSupabaseConfig.normalizeScoreCacheTitleKey(displayTitle)
                    if (titleKey.isEmpty()) continue
                    val sites = buildJsonObject {
                        scores.anilist?.let { put("anilist", encodeSiteScore(it)) }
                        scores.mal?.let { put("mal", encodeSiteScore(it)) }
                        scores.mangaUpdates?.let { put("mangaupdates", encodeSiteScore(it)) }
                        scores.mangadex?.let { put("mangadex", encodeSiteScore(it)) }
                    }
                    add(
                        buildJsonObject {
                            put("title_key", titleKey)
                            put("display_title", displayTitle)
                            put("schema_version", scores.version)
                            scores.averageScore?.let {
                                if (it.isFinite() && it > 0.0 && it <= 10.0) {
                                    put("average_score", MeowmiReviewScoreFetcher.roundTo2Decimals(it))
                                }
                            }
                            put("sites", sites)
                            scores.review?.let { rev ->
                                put(
                                    "review",
                                    buildJsonObject {
                                        put("source", rev.source)
                                        put("summary", rev.summary)
                                        rev.rating?.let { put("rating", it) }
                                        rev.author?.let { put("author", it) }
                                        rev.url?.let { put("url", it) }
                                    },
                                )
                            }
                            put("review_fetched", scores.reviewFetched)
                            put("partial", scores.partial)
                        },
                    )
                }
            }
            if (items.isEmpty()) return null
            return buildJsonObject {
                put("items", items)
            }.toString()
        }

        internal fun buildSyncPulseBody(
            userId: String,
            deviceId: String,
            eventKind: String,
            mangaKey: String? = null,
            mangaTitle: String? = null,
            chapterNumber: Double? = null,
            pageIndex: Int? = null,
            pageCount: Int? = null,
            driveSyncedAt: Long? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): String {
            return buildJsonObject {
                put("user_id", userId)
                put("device_id", deviceId)
                put("platform", PLATFORM_ANDROID)
                put("event_kind", eventKind)
                driveSyncedAt?.let { put("drive_synced_at", it) }
                mangaKey?.takeIf { it.isNotBlank() }?.let { put("manga_key", it) }
                mangaTitle?.takeIf { it.isNotBlank() }?.let { put("manga_title", it.take(240)) }
                chapterNumber?.takeIf { it.isFinite() && it >= 0.0 }?.let { put("chapter_number", it) }
                pageIndex?.takeIf { it >= 0 }?.let { put("page_index", it) }
                pageCount?.takeIf { it >= 0 }?.let { put("page_count", it) }
                put("updated_at", formatEpochMsToIso(nowMs))
            }.toString()
        }

        internal fun parseIsoToEpochMs(raw: String?): Long? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching {
                Instant.parse(clean).toEpochMilliseconds()
            }.getOrNull()
        }

        internal fun formatEpochMsToIso(epochMs: Long): String {
            return Instant.fromEpochMilliseconds(epochMs).toString()
        }

        private fun parseSiteScore(obj: JsonObject?): ReviewSiteScore? {
            if (obj == null) return null
            val score = obj.double("score")
                ?.takeIf { it.isFinite() && it > 0.0 && it <= 10.0 }
                ?.let { MeowmiReviewScoreFetcher.roundTo2Decimals(it) }
                ?: return null
            val rawScore = obj.double("rawScore")
                ?.takeIf { it.isFinite() && it >= 0.0 && it <= 100.0 }
                ?.let { MeowmiReviewScoreFetcher.roundTo2Decimals(it) }
                ?: score
            val scale = obj.int("scale")?.takeIf { it in 1..100 } ?: 10
            return ReviewSiteScore(
                score = score,
                rawScore = rawScore,
                scale = scale,
                votes = obj.int("votes")?.takeIf { it > 0 },
                remoteId = obj.long("remoteId")?.takeIf { it > 0L },
                url = obj.string("url")?.takeIf { it.startsWith("https://") },
                remoteKey = obj.string("remoteKey")?.takeIf { it.isNotBlank() },
            )
        }

        private fun encodeSiteScore(site: ReviewSiteScore): JsonObject = buildJsonObject {
            put("score", MeowmiReviewScoreFetcher.roundTo2Decimals(site.score))
            if (site.rawScore.isFinite() && site.rawScore >= 0.0 && site.rawScore <= 100.0) {
                put("rawScore", MeowmiReviewScoreFetcher.roundTo2Decimals(site.rawScore))
            }
            if (site.scale in 1..100) {
                put("scale", site.scale)
            }
            site.votes?.takeIf { it >= 0 }?.let { put("votes", it) }
            site.remoteId?.takeIf { it > 0L }?.let { put("remoteId", it) }
            site.remoteKey?.takeIf { it.isNotBlank() }?.let { put("remoteKey", it) }
            site.url?.takeIf { it.startsWith("https://") }?.let { put("url", it) }
        }

        private fun parseReviewExcerpt(obj: JsonObject?): ReviewExcerpt? {
            if (obj == null) return null
            val summary = obj.string("summary")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val source = obj.string("source")?.trim()?.takeIf { it.isNotEmpty() } ?: "AniList"
            return ReviewExcerpt(
                source = source,
                summary = summary,
                rating = obj.int("rating")?.takeIf { it in 0..100 },
                author = obj.string("author")?.trim()?.takeIf { it.isNotEmpty() },
                url = obj.string("url")?.takeIf { it.startsWith("https://") },
            )
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private fun JsonObject.double(key: String): Double? =
            (this[key] as? JsonPrimitive)?.doubleOrNull

        private fun JsonObject.boolean(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull
    }
}
