package app.tachimeowmi.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.core.content.edit
import app.tachimeowmi.ui.home.SmartShelfSort
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.track.interactor.GetTracks
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

@Serializable
data class ReviewSiteScore(
    val score: Double,
    val rawScore: Double,
    val scale: Int,
    val votes: Int? = null,
    val remoteId: Long? = null,
    val url: String? = null,
)

@Serializable
data class ReviewExcerpt(
    val source: String,
    val summary: String,
    val rating: Int? = null,
    val author: String? = null,
    val url: String? = null,
)

@Serializable
data class MangaReviewScores(
    val version: Int = MeowmiReviewScoreFetcher.CACHE_VERSION,
    val updatedAt: Long,
    val averageScore: Double?,
    val anilist: ReviewSiteScore? = null,
    val mal: ReviewSiteScore? = null,
    val mangaUpdates: ReviewSiteScore? = null,
    val review: ReviewExcerpt? = null,
    val reviewFetched: Boolean = false,
)

@Immutable
data class ReviewScoreFetchProgress(
    val isRunning: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val lastUpdatedCount: Int? = null,
)

@Inject
@SingleIn(AppScope::class)
class MeowmiReviewScoreFetcher(
    context: Context,
    private val networkHelper: NetworkHelper,
    private val getTracks: GetTracks,
    private val trackerManager: TrackerManager,
    private val getCategories: GetCategories,
    private val meowmiShelfRepository: MeowmiShelfRepository,
    private val basePreferences: BasePreferences,
    private val getIncognitoState: GetIncognitoState,
    private val getManga: GetManga,
) {
    private val prefs: SharedPreferences = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val rateLimitMutex = Mutex()
    private val nextAllowedRequestMs = mutableMapOf<String, Long>()

    private val _scoresState = MutableStateFlow(loadAllCachedScores())
    val scoresState: StateFlow<Map<Long, MangaReviewScores>> = _scoresState.asStateFlow()

    fun getCachedScores(mangaId: Long, nowMs: Long = System.currentTimeMillis()): MangaReviewScores? {
        val current = _scoresState.value[mangaId]
        return current?.takeIf { isCacheValid(it, nowMs) }
    }

    suspend fun fetchScores(
        mangaId: Long,
        title: String,
        includeReview: Boolean = true,
        forceRefresh: Boolean = false,
        isVaultUnlocked: Boolean = false,
    ): MangaReviewScores? = withContext(Dispatchers.IO) {
        if (basePreferences.incognitoMode.get()) return@withContext null
        if (isPrivateManga(mangaId, isVaultUnlocked)) return@withContext null

        val nowMs = System.currentTimeMillis()
        val cached = getCachedScores(mangaId, nowMs)
        if (!forceRefresh && cached != null && (!includeReview || cached.reviewFetched)) {
            return@withContext cached
        }

        val tracks = try {
            getTracks.await(mangaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed reading tracks for manga=$mangaId" }
            emptyList()
        }

        val cleanTitle = title.trim()
        val aniListId = tracks.firstOrNull {
            it.trackerId == trackerManager.aniList.id && it.remoteId > 0L
        }?.remoteId
        val malId = tracks.firstOrNull {
            it.trackerId == trackerManager.myAnimeList.id && it.remoteId > 0L
        }?.remoteId
        val muId = tracks.firstOrNull {
            it.trackerId == trackerManager.mangaUpdates.id && it.remoteId > 0L
        }?.remoteId

        if (aniListId == null && malId == null && muId == null && cleanTitle.isEmpty()) {
            return@withContext null
        }

        var aniListScore: ReviewSiteScore? = null
        var reviewExcerpt: ReviewExcerpt? = null
        if (aniListId != null || cleanTitle.isNotEmpty()) {
            val aniListResult = fetchAniList(aniListId, cleanTitle, includeReview)
            aniListScore = aniListResult.first
            reviewExcerpt = aniListResult.second
        }

        val malScore = if (malId != null || cleanTitle.isNotEmpty()) {
            fetchJikan(malId, cleanTitle)
        } else {
            null
        }

        val muScore = if (muId != null || cleanTitle.isNotEmpty()) {
            fetchMangaUpdates(muId, cleanTitle)
        } else {
            null
        }

        val finalAniList = if (!forceRefresh) aniListScore ?: cached?.anilist else aniListScore
        val finalMal = if (!forceRefresh) malScore ?: cached?.mal else malScore
        val finalMu = if (!forceRefresh) muScore ?: cached?.mangaUpdates else muScore
        val avg = normalizeAndAverageScores(finalAniList, finalMal, finalMu)
        if (avg == null && reviewExcerpt == null) {
            if (includeReview && cached != null) {
                val updated = cached.copy(reviewFetched = true)
                persistScore(mangaId, updated)
                return@withContext updated
            }
            return@withContext null
        }

        val entry = MangaReviewScores(
            version = CACHE_VERSION,
            updatedAt = System.currentTimeMillis(),
            averageScore = avg,
            anilist = finalAniList,
            mal = finalMal,
            mangaUpdates = finalMu,
            review = if (includeReview) reviewExcerpt else cached?.review,
            reviewFetched = includeReview || cached?.reviewFetched == true,
        )
        persistScore(mangaId, entry)
        entry
    }

    suspend fun fetchScoresForLibrary(
        targets: List<Pair<Long, String>>,
        onlyMissing: Boolean = true,
        isVaultUnlocked: Boolean = false,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    ): Int {
        val nowMs = System.currentTimeMillis()
        val uniqueTargets = targets.distinctBy { it.first }
        val existingIds = if (onlyMissing) {
            _scoresState.value.filterValues { isCacheValid(it, nowMs) }.keys
        } else {
            emptySet()
        }
        val queue = uniqueTargets.filter { (id, title) ->
            title.isNotBlank() && (!onlyMissing || id !in existingIds)
        }

        onProgress(0, queue.size)
        var updatedCount = 0
        queue.forEachIndexed { index, (mangaId, title) ->
            val fetched = fetchScores(
                mangaId = mangaId,
                title = title,
                includeReview = false,
                forceRefresh = !onlyMissing,
                isVaultUnlocked = isVaultUnlocked,
            )
            if (fetched != null) {
                updatedCount++
            }
            onProgress(index + 1, queue.size)
        }
        return updatedCount
    }

    private suspend fun isPrivateManga(mangaId: Long, isVaultUnlocked: Boolean): Boolean {
        val manga = try {
            getManga.await(mangaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed reading manga=$mangaId" }
            return true
        }
        if (manga != null) {
            val sourceIncognito = try {
                getIncognitoState.await(manga.source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed checking incognito" }
                return true
            }
            if (sourceIncognito) return true
        }

        if (!isVaultUnlocked) {
            val hiddenCategoryIds = try {
                meowmiShelfRepository.hiddenCategoryIds()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed reading hidden categories" }
                return true
            }
            if (hiddenCategoryIds.isNotEmpty()) {
                val isVault = try {
                    getCategories.await(mangaId).any { it.id in hiddenCategoryIds }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed checking categories" }
                    return true
                }
                if (isVault) return true
            }
        }
        return false
    }

    private suspend fun fetchAniList(
        aniListId: Long?,
        title: String,
        includeReview: Boolean,
    ): Pair<ReviewSiteScore?, ReviewExcerpt?> {
        val query = when {
            aniListId != null && includeReview -> ANILIST_BY_ID_WITH_REVIEW_QUERY
            aniListId != null -> ANILIST_BY_ID_QUERY
            includeReview -> ANILIST_SEARCH_WITH_REVIEW_QUERY
            else -> ANILIST_SEARCH_QUERY
        }
        val payload = buildJsonObject {
            put("query", query)
            put(
                "variables",
                buildJsonObject {
                    if (aniListId != null) {
                        put("id", aniListId)
                    } else {
                        put("search", title)
                    }
                },
            )
        }.toString()
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeRequest(request, ANILIST_MIN_INTERVAL_MS) ?: return null to null
        return parseAniListScoreResponse(
            jsonText = body,
            queryTitle = if (aniListId == null) title else null,
            includeReview = includeReview,
        )
    }

    private suspend fun fetchJikan(malId: Long?, title: String): ReviewSiteScore? {
        val request = if (malId != null) {
            Request.Builder()
                .url("$JIKAN_API_BASE/manga/$malId")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
        } else {
            val url = "$JIKAN_API_BASE/manga".toHttpUrl().newBuilder()
                .addQueryParameter("q", title)
                .addQueryParameter("limit", SEARCH_LIMIT.toString())
                .build()
            Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
        }
        val body = executeRequest(request, JIKAN_MIN_INTERVAL_MS) ?: return null
        return parseJikanScoreResponse(body, queryTitle = if (malId == null) title else null)
    }

    private suspend fun fetchMangaUpdates(muId: Long?, title: String): ReviewSiteScore? {
        val seriesId = if (muId != null) {
            muId
        } else {
            val payload = buildJsonObject {
                put("search", title)
                put("perpage", SEARCH_LIMIT)
            }.toString()
            val searchRequest = Request.Builder()
                .url("$MANGAUPDATES_API_BASE/series/search")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val searchBody = executeRequest(searchRequest, MANGAUPDATES_MIN_INTERVAL_MS) ?: return null
            parseMangaUpdatesSearchBestId(searchBody, title) ?: return null
        }

        val detailRequest = Request.Builder()
            .url("$MANGAUPDATES_API_BASE/series/$seriesId")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        val detailBody = executeRequest(detailRequest, MANGAUPDATES_MIN_INTERVAL_MS) ?: return null
        return parseMangaUpdatesSeriesScore(detailBody)
    }

    private suspend fun executeRequest(request: Request, minIntervalMs: Long): String? {
        awaitRateLimit(request.url.host, minIntervalMs)
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 429) {
                        logcat(LogPriority.WARN) { "MeowmiReviewScoreFetcher rate limited by ${request.url.host}" }
                    }
                    return null
                }
                response.body.string()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher request failed: ${request.url.host}" }
            null
        }
    }

    private suspend fun awaitRateLimit(host: String, minIntervalMs: Long) {
        val waitMs = rateLimitMutex.withLock {
            val now = System.currentTimeMillis()
            val allowedAt = nextAllowedRequestMs[host] ?: now
            val scheduledAt = maxOf(now, allowedAt)
            nextAllowedRequestMs[host] = scheduledAt + minIntervalMs
            scheduledAt - now
        }
        if (waitMs > 0L) {
            delay(waitMs)
        }
    }

    private fun loadAllCachedScores(): Map<Long, MangaReviewScores> {
        val nowMs = System.currentTimeMillis()
        val result = mutableMapOf<Long, MangaReviewScores>()
        val expiredKeys = mutableListOf<String>()
        for ((key, raw) in prefs.all) {
            if (!key.startsWith(KEY_PREFIX)) continue
            val mangaId = key.removePrefix(KEY_PREFIX).toLongOrNull() ?: continue
            val jsonText = raw as? String ?: continue
            val entry = decodeEntry(jsonText, nowMs)
            if (entry != null) {
                result[mangaId] = entry
            } else {
                expiredKeys += key
            }
        }
        if (expiredKeys.isNotEmpty()) {
            prefs.edit {
                expiredKeys.forEach(::remove)
            }
        }
        return result
    }

    private fun persistScore(mangaId: Long, entry: MangaReviewScores) {
        prefs.edit {
            putString("$KEY_PREFIX$mangaId", encodeEntry(entry))
        }
        _scoresState.update { current ->
            current + (mangaId to entry)
        }
    }

    companion object {
        const val PREFS_NAME = "meowmi_review_scores"
        const val CACHE_VERSION = 1
        const val CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        const val MAX_REVIEW_LENGTH = 260

        private const val KEY_PREFIX = "score_"
        private const val REQUEST_TIMEOUT_SECONDS = 12L
        private const val SEARCH_LIMIT = 5

        private const val ANILIST_MIN_INTERVAL_MS = 700L
        private const val MANGAUPDATES_MIN_INTERVAL_MS = 800L
        private const val JIKAN_MIN_INTERVAL_MS = 1200L

        private const val USER_AGENT = "TachiMeowmi-Android/1.0"
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val MANGAUPDATES_API_BASE = "https://api.mangaupdates.com/v1"
        private const val JIKAN_API_BASE = "https://api.jikan.moe/v4"

        private const val SOURCE_ANILIST = "AniList"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val lenientJson = Json { ignoreUnknownKeys = true }

        private val SPOILER_REGEX = Regex("~!.*?!~", setOf(RegexOption.DOT_MATCHES_ALL))
        private val MARKDOWN_IMAGE_REGEX = Regex("""!\[[^]]*]\([^)]*\)""")
        private val MARKDOWN_LINK_REGEX = Regex("""\[([^]]+)]\([^)]*\)""")
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val MARKDOWN_DECORATION_REGEX = Regex("""(\*\*|__|~~|`+|#{1,6}\s+|>+\s*)""")
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val ANILIST_SCORE_FIELDS = """
            id
            siteUrl
            title { romaji english native }
            synonyms
            averageScore
            meanScore
            popularity
        """.trimIndent()

        private val ANILIST_REVIEW_FIELDS = """
            reviews(sort: RATING_DESC, perPage: 3) {
              nodes {
                summary
                score
                siteUrl
                user { name }
              }
            }
        """.trimIndent()

        private val ANILIST_BY_ID_QUERY = """
            query (${"$"}id: Int) {
              Media(id: ${"$"}id, type: MANGA) {
                $ANILIST_SCORE_FIELDS
              }
            }
        """.trimIndent()

        private val ANILIST_BY_ID_WITH_REVIEW_QUERY = """
            query (${"$"}id: Int) {
              Media(id: ${"$"}id, type: MANGA) {
                $ANILIST_SCORE_FIELDS
                $ANILIST_REVIEW_FIELDS
              }
            }
        """.trimIndent()

        private val ANILIST_SEARCH_QUERY = """
            query (${"$"}search: String) {
              Page(page: 1, perPage: 5) {
                media(search: ${"$"}search, type: MANGA, sort: SEARCH_MATCH) {
                  $ANILIST_SCORE_FIELDS
                }
              }
            }
        """.trimIndent()

        private val ANILIST_SEARCH_WITH_REVIEW_QUERY = """
            query (${"$"}search: String) {
              Page(page: 1, perPage: 5) {
                media(search: ${"$"}search, type: MANGA, sort: SEARCH_MATCH) {
                  $ANILIST_SCORE_FIELDS
                  $ANILIST_REVIEW_FIELDS
                }
              }
            }
        """.trimIndent()

        fun roundTo2Decimals(value: Double): Double {
            return (value * 100.0).roundToLong() / 100.0
        }

        fun normalizeScore(raw: Double?, scale: Int): Double? {
            if (raw == null || scale <= 0 || !raw.isFinite()) return null
            if (raw <= 0.0 || raw > scale.toDouble()) return null
            val scaled = if (scale == 10) raw else (raw / scale.toDouble()) * 10.0
            val rounded = roundTo2Decimals(scaled)
            return rounded.takeIf { it > 0.0 }
        }

        fun normalizeAndAverageScores(
            anilist: ReviewSiteScore?,
            mal: ReviewSiteScore?,
            mangaUpdates: ReviewSiteScore?,
        ): Double? {
            val valid = listOfNotNull(anilist?.score, mal?.score, mangaUpdates?.score)
                .filter { it.isFinite() && it > 0.0 }
            if (valid.isEmpty()) return null
            return roundTo2Decimals(valid.average())
        }

        fun sanitizeReviewExcerpt(raw: String?, maxLength: Int = MAX_REVIEW_LENGTH): String? {
            if (raw.isNullOrBlank() || maxLength <= 0) return null
            val cleaned = raw
                .replace(SPOILER_REGEX, " ")
                .replace(MARKDOWN_IMAGE_REGEX, " ")
                .replace(MARKDOWN_LINK_REGEX, "$1")
                .replace(HTML_TAG_REGEX, " ")
                .replace(MARKDOWN_DECORATION_REGEX, " ")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
            if (cleaned.isEmpty()) return null
            if (cleaned.length <= maxLength) return cleaned
            val sliced = cleaned.substring(0, (maxLength - 1).coerceAtLeast(1))
            val lastSpace = sliced.lastIndexOf(' ')
            val trimmed = if (lastSpace > maxLength / 2) {
                sliced.substring(0, lastSpace)
            } else {
                sliced
            }
            return trimmed.trimEnd('.', ',', ';', ':', ' ') + "\u2026"
        }

        fun isStrictTitleMatch(
            queryTitle: String,
            candidateTitles: List<String>,
            alternativeTitles: List<String> = emptyList(),
        ): Boolean {
            val normalizedQueries = (listOf(queryTitle) + alternativeTitles)
                .map { MeowmiSynopsisFetcher.normalizeTitle(it) }
                .filter { it.length >= 2 }
                .toSet()
            if (normalizedQueries.isEmpty()) return false
            return candidateTitles.any { candidate ->
                val normCandidate = MeowmiSynopsisFetcher.normalizeTitle(candidate)
                normCandidate.length >= 2 && normCandidate in normalizedQueries
            }
        }

        fun sortScoreFor(entry: MangaReviewScores?, sort: SmartShelfSort): Double? {
            if (entry == null) return null
            val raw = when (sort) {
                SmartShelfSort.REVIEW_AVG -> entry.averageScore
                SmartShelfSort.REVIEW_ANILIST -> entry.anilist?.score
                SmartShelfSort.REVIEW_MAL -> entry.mal?.score
                SmartShelfSort.REVIEW_MANGA_UPDATES -> entry.mangaUpdates?.score
                else -> null
            }
            return raw?.takeIf { it.isFinite() && it > 0.0 }
        }

        fun isCacheValid(
            entry: MangaReviewScores?,
            nowMs: Long,
            ttlMs: Long = CACHE_TTL_MS,
        ): Boolean {
            if (entry == null || entry.version != CACHE_VERSION) return false
            val age = nowMs - entry.updatedAt
            return age in 0L until ttlMs
        }

        fun encodeEntry(entry: MangaReviewScores): String {
            return lenientJson.encodeToString(MangaReviewScores.serializer(), entry)
        }

        fun decodeEntry(
            jsonText: String,
            nowMs: Long? = null,
            ttlMs: Long = CACHE_TTL_MS,
        ): MangaReviewScores? {
            val entry = runCatching {
                lenientJson.decodeFromString(MangaReviewScores.serializer(), jsonText)
            }.getOrNull() ?: return null
            if (entry.version != CACHE_VERSION) return null
            if (nowMs != null && !isCacheValid(entry, nowMs, ttlMs)) return null
            return entry
        }

        internal fun parseAniListScoreResponse(
            jsonText: String,
            queryTitle: String?,
            includeReview: Boolean,
        ): Pair<ReviewSiteScore?, ReviewExcerpt?> {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null to null
                val data = root["data"] as? JsonObject ?: return null to null
                val media = (data["Media"] as? JsonObject) ?: run {
                    val page = data["Page"] as? JsonObject ?: return null to null
                    val items = page["media"] as? JsonArray ?: return null to null
                    selectStrictAniListMedia(items, queryTitle)
                } ?: return null to null

                val remoteId = media.long("id")?.takeIf { it > 0L }
                val raw = media.double("averageScore")?.takeIf { it > 0.0 } ?: media.double("meanScore")
                val normalized = normalizeScore(raw, scale = 100)
                val siteScore = if (normalized != null && raw != null) {
                    ReviewSiteScore(
                        score = normalized,
                        rawScore = roundTo2Decimals(raw),
                        scale = 100,
                        votes = media.int("popularity")?.takeIf { it > 0 },
                        remoteId = remoteId,
                        url = media.string("siteUrl") ?: remoteId?.let { "https://anilist.co/manga/$it" },
                    )
                } else {
                    null
                }

                val review = if (includeReview) parseAniListReview(media) else null
                siteScore to review
            } catch (_: Exception) {
                null to null
            }
        }

        private fun selectStrictAniListMedia(items: JsonArray, queryTitle: String?): JsonObject? {
            if (queryTitle.isNullOrBlank()) return items.firstOrNull() as? JsonObject
            for (element in items) {
                val media = element as? JsonObject ?: continue
                val titleObj = media["title"] as? JsonObject
                val candidates = buildList {
                    titleObj?.string("romaji")?.let(::add)
                    titleObj?.string("english")?.let(::add)
                    titleObj?.string("native")?.let(::add)
                    (media["synonyms"] as? JsonArray)?.forEach { syn ->
                        (syn as? JsonPrimitive)?.contentOrNull?.let(::add)
                    }
                }
                if (isStrictTitleMatch(queryTitle, candidates)) {
                    return media
                }
            }
            return null
        }

        private fun parseAniListReview(media: JsonObject): ReviewExcerpt? {
            val nodes = (media["reviews"] as? JsonObject)?.get("nodes") as? JsonArray ?: return null
            for (nodeElement in nodes) {
                val node = nodeElement as? JsonObject ?: continue
                val summary = sanitizeReviewExcerpt(node.string("summary")) ?: continue
                val rating = node.int("score")?.takeIf { it in 1..100 }
                val author = (node["user"] as? JsonObject)?.string("name")?.trim()?.takeIf { it.isNotEmpty() }
                val url = node.string("siteUrl")?.trim()?.takeIf { it.isNotEmpty() }
                return ReviewExcerpt(
                    source = SOURCE_ANILIST,
                    summary = summary,
                    rating = rating,
                    author = author,
                    url = url,
                )
            }
            return null
        }

        internal fun parseJikanScoreResponse(
            jsonText: String,
            queryTitle: String?,
        ): ReviewSiteScore? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val item = when (val data = root["data"]) {
                    is JsonObject -> data
                    is JsonArray -> selectStrictJikanItem(data, queryTitle)
                    else -> null
                } ?: return null

                val raw = item.double("score")
                val normalized = normalizeScore(raw, scale = 10) ?: return null
                val remoteId = item.long("mal_id")?.takeIf { it > 0L }
                ReviewSiteScore(
                    score = normalized,
                    rawScore = roundTo2Decimals(raw ?: normalized),
                    scale = 10,
                    votes = item.int("scored_by")?.takeIf { it > 0 },
                    remoteId = remoteId,
                    url = item.string("url") ?: remoteId?.let { "https://myanimelist.net/manga/$it" },
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun selectStrictJikanItem(items: JsonArray, queryTitle: String?): JsonObject? {
            if (queryTitle.isNullOrBlank()) return items.firstOrNull() as? JsonObject
            for (element in items) {
                val item = element as? JsonObject ?: continue
                val candidates = buildList {
                    item.string("title")?.let(::add)
                    item.string("title_english")?.let(::add)
                    item.string("title_japanese")?.let(::add)
                    (item["titles"] as? JsonArray)?.forEach { obj ->
                        ((obj as? JsonObject)?.get("title") as? JsonPrimitive)?.contentOrNull?.let(::add)
                    }
                    (item["title_synonyms"] as? JsonArray)?.forEach { syn ->
                        (syn as? JsonPrimitive)?.contentOrNull?.let(::add)
                    }
                }
                if (isStrictTitleMatch(queryTitle, candidates)) {
                    return item
                }
            }
            return null
        }

        internal fun parseMangaUpdatesSearchBestId(jsonText: String, queryTitle: String): Long? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val results = root["results"] as? JsonArray ?: return null
                for (element in results) {
                    val entry = element as? JsonObject ?: continue
                    val record = entry["record"] as? JsonObject ?: continue
                    val seriesId = record.long("series_id")?.takeIf { it > 0L } ?: continue
                    val title = record.string("title") ?: continue
                    if (isStrictTitleMatch(queryTitle, listOf(title))) {
                        return seriesId
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseMangaUpdatesSeriesScore(jsonText: String): ReviewSiteScore? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val raw = root.double("bayesian_rating")
                val normalized = normalizeScore(raw, scale = 10) ?: return null
                val remoteId = root.long("series_id")?.takeIf { it > 0L }
                val votes = root.int("bayesian_rating_votes")?.takeIf { it > 0 }
                    ?: root.int("rating_votes")?.takeIf { it > 0 }
                    ?: root.int("votes")?.takeIf { it > 0 }
                ReviewSiteScore(
                    score = normalized,
                    rawScore = roundTo2Decimals(raw ?: normalized),
                    scale = 10,
                    votes = votes,
                    remoteId = remoteId,
                    url = root.string("url")?.trim()?.takeIf { it.isNotEmpty() },
                )
            } catch (_: Exception) {
                null
            }
        }

        fun formatScore(score: Double): String {
            return String.format(Locale.US, "%.2f", score).trimEnd('0').trimEnd('.')
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private fun JsonObject.double(key: String): Double? =
            (this[key] as? JsonPrimitive)?.doubleOrNull
    }
}
