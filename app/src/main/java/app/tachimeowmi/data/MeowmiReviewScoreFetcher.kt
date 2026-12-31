package app.tachimeowmi.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.core.content.edit
import app.tachimeowmi.sync.MeowmiSupabaseClient
import app.tachimeowmi.ui.home.SmartShelfSort
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
import mihon.core.metro.AppCoroutineScope
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToLong

@Serializable
data class ReviewSiteScore(
    val score: Double,
    val rawScore: Double,
    val scale: Int,
    val votes: Int? = null,
    val remoteId: Long? = null,
    val url: String? = null,
    val remoteKey: String? = null,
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
    val mangadex: ReviewSiteScore? = null,
    val review: ReviewExcerpt? = null,
    val reviewFetched: Boolean = false,
    val partial: Boolean = false,
)

@Immutable
data class ReviewScoreFetchProgress(
    val isRunning: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val lastUpdatedCount: Int? = null,
    val scoredCount: Int = 0,
    val uncheckedCount: Int = 0,
    val unratedCount: Int = 0,
)

internal class HostCircuitBreaker(
    private val failureThreshold: Int = MeowmiReviewScoreFetcher.CIRCUIT_FAILURE_THRESHOLD,
    private val openDurationMs: Long = MeowmiReviewScoreFetcher.CIRCUIT_OPEN_DURATION_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val consecutiveFailures = mutableMapOf<String, Int>()
    private val openUntilMs = mutableMapOf<String, Long>()

    fun isOpen(host: String): Boolean = synchronized(lock) {
        val until = openUntilMs[host] ?: return false
        if (nowMs() < until) {
            true
        } else {
            openUntilMs.remove(host)
            consecutiveFailures.remove(host)
            false
        }
    }

    fun recordSuccess(host: String) = synchronized(lock) {
        consecutiveFailures.remove(host)
        openUntilMs.remove(host)
    }

    fun recordFailure(host: String) = synchronized(lock) {
        val count = (consecutiveFailures[host] ?: 0) + 1
        consecutiveFailures[host] = count
        if (count >= failureThreshold) {
            openUntilMs[host] = nowMs() + openDurationMs
        }
    }
}

internal data class MangaDexMetadata(
    val uuid: String,
    val anilistId: Long? = null,
    val malId: Long? = null,
    val mangaUpdatesId: Long? = null,
    val altTitles: List<String> = emptyList(),
)

internal data class MangaUpdatesDetail(
    val seriesId: Long,
    val title: String? = null,
    val associatedTitles: List<String> = emptyList(),
    val score: ReviewSiteScore? = null,
)

internal data class MangaUpdatesFetchResult(
    val score: ReviewSiteScore? = null,
    val seriesId: Long? = null,
    val discoveredPrimaryTitle: String? = null,
    val discoveredAltTitles: List<String> = emptyList(),
)

internal data class SiteFetchResult<T>(
    val value: T,
    val hostOk: Boolean,
    val hostFailedOrSkipped: Boolean,
)

internal data class PhaseCBridgeOutcome(
    val mdStats: SiteFetchResult<ReviewSiteScore?>? = null,
    val anilist: SiteFetchResult<Pair<ReviewSiteScore?, ReviewExcerpt?>>? = null,
    val mal: SiteFetchResult<ReviewSiteScore?>? = null,
    val searchHostOk: Boolean = false,
    val searchHostFailedOrSkipped: Boolean = false,
    val matchedMetadata: MangaDexMetadata? = null,
)

private data class HostResponse(
    val body: String? = null,
    val ok: Boolean = false,
    val skipped: Boolean = false,
    val statusCode: Int = 0,
)

private data class MangaAccessCheck(
    val isPrivate: Boolean,
    val isVaultHidden: Boolean,
    val manga: Manga?,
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
    private val supabaseClient: MeowmiSupabaseClient,
    @AppCoroutineScope private val appScope: CoroutineScope,
) {
    private val prefs: SharedPreferences = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val circuitBreaker = HostCircuitBreaker()
    private val rateLimitMutex = Mutex()
    private val nextAllowedRequestMs = mutableMapOf<String, Long>()

    private val _scoresState = MutableStateFlow(loadAllCachedScores())
    val scoresState: StateFlow<Map<Long, MangaReviewScores>> = _scoresState.asStateFlow()

    fun getCachedScores(mangaId: Long, nowMs: Long = System.currentTimeMillis()): MangaReviewScores? {
        val current = _scoresState.value[mangaId]
        return current?.takeIf { isCacheValid(it, nowMs) }
    }

    suspend fun fetchScores(
        manga: Manga,
        includeReview: Boolean = true,
        forceRefresh: Boolean = false,
        isVaultUnlocked: Boolean = false,
    ): MangaReviewScores? = fetchScores(
        mangaId = manga.id,
        title = manga.title,
        includeReview = includeReview,
        forceRefresh = forceRefresh,
        isVaultUnlocked = isVaultUnlocked,
    )

    suspend fun fetchScores(
        mangaId: Long,
        title: String,
        includeReview: Boolean = true,
        forceRefresh: Boolean = false,
        isVaultUnlocked: Boolean = false,
    ): MangaReviewScores? = withContext(Dispatchers.IO) {
        if (basePreferences.incognitoMode.get()) return@withContext null
        val access = checkMangaAccess(mangaId, isVaultUnlocked)
        if (access.isPrivate) return@withContext null

        val nowMs = System.currentTimeMillis()
        val cached = getCachedScores(mangaId, nowMs)
        if (!forceRefresh && cached != null && (!includeReview || cached.reviewFetched)) {
            return@withContext cached
        }

        val cleanTitle = title.trim()
        val allowSharedCache = !access.isPrivate && !access.isVaultHidden
        if (!forceRefresh && allowSharedCache && cleanTitle.isNotEmpty() && supabaseClient.isConfigured) {
            val remoteHit = supabaseClient.fetchBatchReviewScores(
                titlesByMangaId = mapOf(mangaId to cleanTitle),
                nowMs = nowMs,
            )[mangaId]
            if (remoteHit != null && (!includeReview || remoteHit.reviewFetched)) {
                val adopted = remoteHit.copy(
                    version = CURRENT_SCHEMA_VERSION,
                    updatedAt = nowMs,
                )
                persistScore(mangaId, adopted)
                return@withContext adopted
            }
        }

        val tracks = try {
            getTracks.await(mangaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed reading tracks for manga=$mangaId" }
            emptyList()
        }

        val aniListId = tracks.firstOrNull {
            it.trackerId == trackerManager.aniList.id && it.remoteId > 0L
        }?.remoteId
        val malId = tracks.firstOrNull {
            it.trackerId == trackerManager.myAnimeList.id && it.remoteId > 0L
        }?.remoteId
        val muId = tracks.firstOrNull {
            it.trackerId == trackerManager.mangaUpdates.id && it.remoteId > 0L
        }?.remoteId
        val sourceUuid = extractMangaDexUuid(access.manga?.url)

        if (aniListId == null && malId == null && muId == null && sourceUuid == null && cleanTitle.isEmpty()) {
            return@withContext null
        }

        val initialQueryTitles = listOfNotNull(cleanTitle.takeIf { it.isNotEmpty() })

        // Phase A: MangaDex metadata + AniList lookup in parallel
        val (mdMetaResult, aniListPhaseA) = coroutineScope {
            val mdDeferred = async {
                if (sourceUuid != null || cleanTitle.isNotEmpty()) {
                    fetchMangaDexMetadata(sourceUuid, cleanTitle)
                } else {
                    SiteFetchResult(null, hostOk = false, hostFailedOrSkipped = false)
                }
            }
            val alDeferred = async {
                if (aniListId != null || cleanTitle.isNotEmpty()) {
                    fetchAniList(aniListId, initialQueryTitles, includeReview)
                } else {
                    SiteFetchResult(null to null, hostOk = false, hostFailedOrSkipped = false)
                }
            }
            mdDeferred.await() to alDeferred.await()
        }

        val mdMeta = mdMetaResult.value
        val expandedQueryTitles = mergeQueryTitles(cleanTitle, mdMeta?.altTitles.orEmpty())
        val effectiveMalId = malId ?: mdMeta?.malId
        val effectiveMuId = muId ?: mdMeta?.mangaUpdatesId
        val retryAniListId = if (aniListPhaseA.value.first == null && aniListId == null) {
            mdMeta?.anilistId
        } else {
            null
        }

        // Phase B: MangaDex stats + MangaUpdates + Jikan/MAL + AniList-by-ID retry in parallel
        val (mdStatsResult, muResult, malResult, aniListRetry) = coroutineScope {
            val mdStatsDeferred = async {
                val uuid = mdMeta?.uuid
                if (uuid != null) {
                    fetchMangaDexStats(uuid)
                } else {
                    SiteFetchResult(null, hostOk = false, hostFailedOrSkipped = false)
                }
            }
            val muDeferred = async {
                if (effectiveMuId != null || expandedQueryTitles.isNotEmpty()) {
                    fetchMangaUpdates(effectiveMuId, expandedQueryTitles)
                } else {
                    SiteFetchResult(MangaUpdatesFetchResult(), hostOk = false, hostFailedOrSkipped = false)
                }
            }
            val malDeferred = async {
                if (effectiveMalId != null || expandedQueryTitles.isNotEmpty()) {
                    fetchJikan(effectiveMalId, expandedQueryTitles)
                } else {
                    SiteFetchResult(null, hostOk = false, hostFailedOrSkipped = false)
                }
            }
            val alRetryDeferred = async {
                if (retryAniListId != null) {
                    fetchAniList(retryAniListId, expandedQueryTitles, includeReview)
                } else {
                    null
                }
            }
            QuadResult(
                mdStatsDeferred.await(),
                muDeferred.await(),
                malDeferred.await(),
                alRetryDeferred.await(),
            )
        }

        val finalAniListResult = if (aniListRetry?.value?.first != null || aniListRetry?.value?.second != null) {
            aniListRetry
        } else {
            aniListPhaseA
        }

        var aniListScore = finalAniListResult.value.first
        var reviewExcerpt = finalAniListResult.value.second
        var malScore = malResult.value
        val muFetch = muResult.value
        val muScore = muFetch.score
        var mdScore = mdStatsResult.value

        // Phase C: Cross-bridge via MangaUpdates discovered canonical title when Phase A missed MangaDex
        val phaseC = if (
            mdMeta == null &&
            muFetch.seriesId != null &&
            (!muFetch.discoveredPrimaryTitle.isNullOrBlank() || muFetch.discoveredAltTitles.isNotEmpty())
        ) {
            runPhaseCCrossBridge(
                originalTitle = cleanTitle,
                muMatch = muFetch,
                needsAniList = aniListScore == null,
                needsMal = malScore == null,
                searchMangaDex = { query, matchTitles ->
                    fetchMangaDexMetadata(
                        sourceUuid = null,
                        title = query,
                        matchTitles = matchTitles,
                    )
                },
                fetchStats = ::fetchMangaDexStats,
                fetchAniListById = { id, allKnownTitles ->
                    fetchAniList(id, allKnownTitles, includeReview)
                },
                fetchJikanById = { id, allKnownTitles ->
                    fetchJikan(id, allKnownTitles)
                },
            )
        } else {
            null
        }

        if (phaseC != null) {
            if (mdScore == null) mdScore = phaseC.mdStats?.value
            if (aniListScore == null) aniListScore = phaseC.anilist?.value?.first
            if (reviewExcerpt == null) reviewExcerpt = phaseC.anilist?.value?.second
            if (malScore == null) malScore = phaseC.mal?.value
        }

        val anyHostSucceeded = mdMetaResult.hostOk ||
            mdStatsResult.hostOk ||
            aniListPhaseA.hostOk ||
            aniListRetry?.hostOk == true ||
            malResult.hostOk ||
            muResult.hostOk ||
            phaseC?.searchHostOk == true ||
            phaseC?.mdStats?.hostOk == true ||
            phaseC?.anilist?.hostOk == true ||
            phaseC?.mal?.hostOk == true
        val anyHostFailedOrSkipped = mdMetaResult.hostFailedOrSkipped ||
            mdStatsResult.hostFailedOrSkipped ||
            aniListPhaseA.hostFailedOrSkipped ||
            aniListRetry?.hostFailedOrSkipped == true ||
            malResult.hostFailedOrSkipped ||
            muResult.hostFailedOrSkipped ||
            phaseC?.searchHostFailedOrSkipped == true ||
            phaseC?.mdStats?.hostFailedOrSkipped == true ||
            phaseC?.anilist?.hostFailedOrSkipped == true ||
            phaseC?.mal?.hostFailedOrSkipped == true

        val finalAniList = if (!forceRefresh) aniListScore ?: cached?.anilist else aniListScore
        val finalMal = if (!forceRefresh) malScore ?: cached?.mal else malScore
        val finalMu = if (!forceRefresh) muScore ?: cached?.mangaUpdates else muScore
        val finalMd = if (!forceRefresh) mdScore ?: cached?.mangadex else mdScore
        val avg = normalizeAndAverageScores(finalAniList, finalMal, finalMu, finalMd)

        if (avg == null && reviewExcerpt == null && !anyHostSucceeded) {
            return@withContext cached
        }

        val entry = MangaReviewScores(
            version = CURRENT_SCHEMA_VERSION,
            updatedAt = System.currentTimeMillis(),
            averageScore = avg,
            anilist = finalAniList,
            mal = finalMal,
            mangaUpdates = finalMu,
            mangadex = finalMd,
            review = if (includeReview) reviewExcerpt ?: cached?.review.takeIf { !forceRefresh } else cached?.review,
            reviewFetched = includeReview || cached?.reviewFetched == true,
            partial = anyHostFailedOrSkipped,
        )
        persistScore(mangaId, entry)
        if (cleanTitle.isNotEmpty() &&
            !basePreferences.incognitoMode.get() &&
            allowSharedCache &&
            supabaseClient.isConfigured &&
            (entry.averageScore != null || entry.review != null)
        ) {
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    supabaseClient.upsertReviewScores(listOf(cleanTitle to entry))
                }
            }
        }
        entry
    }

    suspend fun fetchScoresForLibrary(
        targets: List<Pair<Long, String>>,
        onlyMissing: Boolean = true,
        retryUnrated: Boolean = false,
        isVaultUnlocked: Boolean = false,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    ): Int = coroutineScope {
        val nowMs = System.currentTimeMillis()
        val uniqueTargets = targets.distinctBy { it.first }
        val validEntries = _scoresState.value.filterValues { isCacheValid(it, nowMs) }
        val queue = uniqueTargets.filter { (id, title) ->
            if (title.isBlank()) return@filter false
            when {
                retryUnrated -> {
                    val entry = validEntries[id]
                    entry != null && entry.averageScore == null
                }
                onlyMissing -> id !in validEntries
                else -> true
            }
        }

        onProgress(0, queue.size)
        if (queue.isEmpty()) return@coroutineScope 0

        val completed = AtomicInteger(0)
        val updatedCount = AtomicInteger(0)
        val supabaseHitIds = mutableSetOf<Long>()

        if (onlyMissing && !retryUnrated && !basePreferences.incognitoMode.get() && supabaseClient.isConfigured) {
            val publicTitlesByMangaId = LinkedHashMap<Long, String>()
            for ((mangaId, title) in queue) {
                val access = checkMangaAccess(mangaId, isVaultUnlocked)
                if (!access.isPrivate && !access.isVaultHidden) {
                    publicTitlesByMangaId[mangaId] = title.trim()
                }
            }
            if (publicTitlesByMangaId.isNotEmpty()) {
                val batchHits = supabaseClient.fetchBatchReviewScores(
                    titlesByMangaId = publicTitlesByMangaId,
                    nowMs = nowMs,
                )
                for ((mangaId, remoteScores) in batchHits) {
                    val adopted = remoteScores.copy(
                        version = CURRENT_SCHEMA_VERSION,
                        updatedAt = nowMs,
                    )
                    persistScore(mangaId, adopted)
                    supabaseHitIds.add(mangaId)
                    updatedCount.incrementAndGet()
                    onProgress(completed.incrementAndGet(), queue.size)
                }
            }
        }

        val remainingQueue = if (supabaseHitIds.isEmpty()) {
            queue
        } else {
            queue.filterNot { it.first in supabaseHitIds }
        }
        if (remainingQueue.isEmpty()) return@coroutineScope updatedCount.get()

        val semaphore = Semaphore(LIBRARY_FETCH_CONCURRENCY)

        remainingQueue.map { (mangaId, title) ->
            async {
                semaphore.withPermit {
                    val fetched = fetchScores(
                        mangaId = mangaId,
                        title = title,
                        includeReview = false,
                        forceRefresh = retryUnrated || !onlyMissing,
                        isVaultUnlocked = isVaultUnlocked,
                    )
                    if (fetched != null) {
                        updatedCount.incrementAndGet()
                    }
                    onProgress(completed.incrementAndGet(), queue.size)
                }
            }
        }.forEach { it.await() }

        updatedCount.get()
    }

    private suspend fun checkMangaAccess(mangaId: Long, isVaultUnlocked: Boolean): MangaAccessCheck {
        val manga = try {
            getManga.await(mangaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed reading manga=$mangaId" }
            return MangaAccessCheck(isPrivate = true, isVaultHidden = true, manga = null)
        }
        if (manga != null) {
            val sourceIncognito = try {
                getIncognitoState.await(manga.source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed checking incognito" }
                return MangaAccessCheck(isPrivate = true, isVaultHidden = true, manga = manga)
            }
            if (sourceIncognito) {
                return MangaAccessCheck(isPrivate = true, isVaultHidden = true, manga = manga)
            }
        }

        val hiddenCategoryIds = try {
            meowmiShelfRepository.hiddenCategoryIds()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed reading hidden categories" }
            return MangaAccessCheck(isPrivate = true, isVaultHidden = true, manga = manga)
        }
        val isVaultHidden = if (hiddenCategoryIds.isNotEmpty()) {
            try {
                getCategories.await(mangaId).any { it.id in hiddenCategoryIds }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher failed checking categories" }
                return MangaAccessCheck(isPrivate = true, isVaultHidden = true, manga = manga)
            }
        } else {
            false
        }
        val isPrivate = !isVaultUnlocked && isVaultHidden
        return MangaAccessCheck(isPrivate = isPrivate, isVaultHidden = isVaultHidden, manga = manga)
    }

    private suspend fun fetchMangaDexMetadata(
        sourceUuid: String?,
        title: String,
        matchTitles: List<String>? = null,
    ): SiteFetchResult<MangaDexMetadata?> {
        if (sourceUuid != null) {
            val request = Request.Builder()
                .url("$MANGADEX_API_BASE/manga/$sourceUuid")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
            val response = executeRequest(request, MANGADEX_MIN_INTERVAL_MS)
            val parsed = response.body?.let { parseMangaDexMetadataResponse(it, queryTitle = null) }
            return SiteFetchResult(
                value = parsed ?: MangaDexMetadata(uuid = sourceUuid),
                hostOk = response.ok,
                hostFailedOrSkipped = !response.ok,
            )
        }

        val url = "$MANGADEX_API_BASE/manga".toHttpUrl().newBuilder()
            .addQueryParameter("title", title)
            .addQueryParameter("limit", SEARCH_LIMIT.toString())
            .addQueryParameter("contentRating[]", "safe")
            .addQueryParameter("contentRating[]", "suggestive")
            .addQueryParameter("contentRating[]", "erotica")
            .addQueryParameter("contentRating[]", "pornographic")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        val response = executeRequest(request, MANGADEX_MIN_INTERVAL_MS)
        val effectiveMatchPrimary = matchTitles?.firstOrNull() ?: title
        val effectiveMatchAlts = if (matchTitles != null) matchTitles.drop(1) else emptyList()
        val parsed = response.body?.let {
            parseMangaDexMetadataResponse(
                jsonText = it,
                queryTitle = effectiveMatchPrimary,
                alternativeTitles = effectiveMatchAlts,
            )
        }
        return SiteFetchResult(
            value = parsed,
            hostOk = response.ok,
            hostFailedOrSkipped = !response.ok,
        )
    }

    private suspend fun fetchMangaDexStats(uuid: String): SiteFetchResult<ReviewSiteScore?> {
        val request = Request.Builder()
            .url("$MANGADEX_API_BASE/statistics/manga/$uuid")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        val response = executeRequest(request, MANGADEX_MIN_INTERVAL_MS)
        val parsed = response.body?.let { parseMangaDexStatsResponse(it, uuid) }
        return SiteFetchResult(
            value = parsed,
            hostOk = response.ok,
            hostFailedOrSkipped = !response.ok,
        )
    }

    private suspend fun fetchAniList(
        aniListId: Long?,
        queryTitles: List<String>,
        includeReview: Boolean,
    ): SiteFetchResult<Pair<ReviewSiteScore?, ReviewExcerpt?>> {
        val primaryTitle = queryTitles.firstOrNull().orEmpty()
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
                        put("search", primaryTitle)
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
        val response = executeRequest(request, ANILIST_MIN_INTERVAL_MS)
        val body = response.body ?: return SiteFetchResult(
            value = null to null,
            hostOk = response.ok,
            hostFailedOrSkipped = !response.ok,
        )
        val parsed = parseAniListScoreResponse(
            jsonText = body,
            queryTitle = if (aniListId == null) primaryTitle else null,
            includeReview = includeReview,
            alternativeTitles = if (aniListId == null) queryTitles.drop(1) else emptyList(),
        )
        return SiteFetchResult(
            value = parsed,
            hostOk = response.ok,
            hostFailedOrSkipped = !response.ok,
        )
    }

    private suspend fun fetchJikan(
        malId: Long?,
        queryTitles: List<String>,
    ): SiteFetchResult<ReviewSiteScore?> {
        if (malId != null) {
            val request = Request.Builder()
                .url("$JIKAN_API_BASE/manga/$malId")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
            val response = executeRequest(request, JIKAN_MIN_INTERVAL_MS)
            val parsed = response.body?.let { parseJikanScoreResponse(it, queryTitle = null) }
            return SiteFetchResult(
                value = parsed,
                hostOk = response.ok,
                hostFailedOrSkipped = !response.ok,
            )
        }

        var anyOk = false
        var anyFailed = false
        val primary = queryTitles.firstOrNull() ?: return SiteFetchResult(
            value = null,
            hostOk = false,
            hostFailedOrSkipped = false,
        )
        for (query in queryTitles.take(MAX_ALT_SEARCH_ATTEMPTS)) {
            val url = "$JIKAN_API_BASE/manga".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("limit", SEARCH_LIMIT.toString())
                .build()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
            val response = executeRequest(request, JIKAN_MIN_INTERVAL_MS)
            if (response.skipped) {
                anyFailed = true
                break
            }
            if (response.ok) anyOk = true else anyFailed = true
            val score = response.body?.let {
                parseJikanScoreResponse(it, queryTitle = primary, alternativeTitles = queryTitles.drop(1))
            }
            if (score != null) {
                return SiteFetchResult(value = score, hostOk = true, hostFailedOrSkipped = false)
            }
        }
        return SiteFetchResult(value = null, hostOk = anyOk, hostFailedOrSkipped = anyFailed && !anyOk)
    }

    private suspend fun fetchMangaUpdates(
        muId: Long?,
        queryTitles: List<String>,
    ): SiteFetchResult<MangaUpdatesFetchResult> {
        suspend fun fetchDetail(seriesId: Long): Pair<HostResponse, MangaUpdatesDetail?> {
            val detailRequest = Request.Builder()
                .url("$MANGAUPDATES_API_BASE/series/$seriesId")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
            val detailResponse = executeRequest(detailRequest, MANGAUPDATES_MIN_INTERVAL_MS)
            val detail = detailResponse.body?.let { parseMangaUpdatesSeriesDetail(it) }
            return detailResponse to detail
        }

        if (muId != null) {
            val (detailResponse, detail) = fetchDetail(muId)
            return SiteFetchResult(
                value = MangaUpdatesFetchResult(
                    score = detail?.score,
                    seriesId = detail?.seriesId ?: muId,
                    discoveredPrimaryTitle = detail?.title,
                    discoveredAltTitles = detail?.associatedTitles.orEmpty(),
                ),
                hostOk = detailResponse.ok,
                hostFailedOrSkipped = !detailResponse.ok,
            )
        }

        val primary = queryTitles.firstOrNull() ?: return SiteFetchResult(
            value = MangaUpdatesFetchResult(),
            hostOk = false,
            hostFailedOrSkipped = false,
        )
        val alts = queryTitles.drop(1)
        var anyOk = false
        var anyFailed = false
        var skipped = false
        var matchedId: Long? = null
        val fallbackCandidateIds = linkedSetOf<Long>()

        for (query in queryTitles.take(MAX_ALT_SEARCH_ATTEMPTS)) {
            val payload = buildJsonObject {
                put("search", query)
                put("perpage", SEARCH_LIMIT)
            }.toString()
            val searchRequest = Request.Builder()
                .url("$MANGAUPDATES_API_BASE/series/search")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val searchResponse = executeRequest(searchRequest, MANGAUPDATES_MIN_INTERVAL_MS)
            if (searchResponse.skipped) {
                anyFailed = true
                skipped = true
                break
            }
            if (searchResponse.ok) anyOk = true else anyFailed = true
            val body = searchResponse.body ?: continue
            matchedId = parseMangaUpdatesSearchBestId(body, primary, alts)
            if (matchedId != null) break
            for (candidateId in parseMangaUpdatesSearchCandidateIds(body, MU_DETAIL_CANDIDATE_LIMIT)) {
                fallbackCandidateIds.add(candidateId)
            }
        }

        if (matchedId != null) {
            val (detailResponse, detail) = fetchDetail(matchedId)
            return SiteFetchResult(
                value = MangaUpdatesFetchResult(
                    score = detail?.score,
                    seriesId = detail?.seriesId ?: matchedId,
                    discoveredPrimaryTitle = detail?.title,
                    discoveredAltTitles = detail?.associatedTitles.orEmpty(),
                ),
                hostOk = detailResponse.ok,
                hostFailedOrSkipped = !detailResponse.ok,
            )
        }

        if (!skipped) {
            for (candidateId in fallbackCandidateIds.take(MU_DETAIL_CANDIDATE_LIMIT)) {
                val (detailResponse, detail) = fetchDetail(candidateId)
                if (detailResponse.skipped) {
                    anyFailed = true
                    break
                }
                if (detailResponse.ok) anyOk = true else anyFailed = true
                if (detail != null && isMangaUpdatesDetailTitleMatch(detail, primary, alts)) {
                    return SiteFetchResult(
                        value = MangaUpdatesFetchResult(
                            score = detail.score,
                            seriesId = detail.seriesId,
                            discoveredPrimaryTitle = detail.title,
                            discoveredAltTitles = detail.associatedTitles,
                        ),
                        hostOk = true,
                        hostFailedOrSkipped = false,
                    )
                }
            }
        }

        return SiteFetchResult(
            value = MangaUpdatesFetchResult(),
            hostOk = anyOk,
            hostFailedOrSkipped = anyFailed && !anyOk,
        )
    }

    private suspend fun executeRequest(request: Request, minIntervalMs: Long): HostResponse {
        val host = request.url.host
        if (circuitBreaker.isOpen(host)) {
            return HostResponse(skipped = true)
        }
        awaitRateLimit(host, minIntervalMs)
        if (circuitBreaker.isOpen(host)) {
            return HostResponse(skipped = true)
        }
        return try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                when {
                    response.isSuccessful -> {
                        circuitBreaker.recordSuccess(host)
                        HostResponse(body = response.body.string(), ok = true, statusCode = code)
                    }
                    code == 404 -> {
                        circuitBreaker.recordSuccess(host)
                        HostResponse(body = null, ok = true, statusCode = code)
                    }
                    code == 429 -> {
                        logcat(LogPriority.WARN) { "MeowmiReviewScoreFetcher rate limited by $host" }
                        HostResponse(body = null, ok = false, statusCode = code)
                    }
                    code >= 500 -> {
                        circuitBreaker.recordFailure(host)
                        logcat(LogPriority.WARN) { "MeowmiReviewScoreFetcher HTTP $code from $host" }
                        HostResponse(body = null, ok = false, statusCode = code)
                    }
                    else -> {
                        HostResponse(body = null, ok = false, statusCode = code)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            circuitBreaker.recordFailure(host)
            logcat(LogPriority.WARN, e) { "MeowmiReviewScoreFetcher request failed: $host" }
            HostResponse(body = null, ok = false)
        }
    }

    private data class QuadResult<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )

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
        const val CURRENT_SCHEMA_VERSION = 2
        const val CACHE_VERSION = CURRENT_SCHEMA_VERSION
        const val CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        const val PARTIAL_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        const val CIRCUIT_FAILURE_THRESHOLD = 2
        const val CIRCUIT_OPEN_DURATION_MS = 5L * 60L * 1000L
        const val MAX_REVIEW_LENGTH = 260

        private const val KEY_PREFIX = "score_"
        private const val HOST_TIMEOUT_SECONDS = 5L
        private const val CALL_TIMEOUT_SECONDS = 6L
        private const val SEARCH_LIMIT = 5
        private const val MAX_ALT_SEARCH_ATTEMPTS = 2
        private const val MU_DETAIL_CANDIDATE_LIMIT = 2
        private const val PHASE_C_MAX_SEARCHES = 2
        private const val SUBTITLE_PREFIX_MIN_WORDS = 3
        private const val SUBTITLE_PREFIX_MIN_ALNUM = 18
        private const val VARIANT_MATCH_MIN_WORDS = 3
        private const val VARIANT_MATCH_MIN_ALNUM = 14
        private const val LIBRARY_FETCH_CONCURRENCY = 2

        private const val MANGADEX_MIN_INTERVAL_MS = 250L
        private const val ANILIST_MIN_INTERVAL_MS = 700L
        private const val MANGAUPDATES_MIN_INTERVAL_MS = 800L
        private const val JIKAN_MIN_INTERVAL_MS = 1200L

        private const val USER_AGENT = "TachiMeowmi-Android/1.0"
        private const val MANGADEX_API_BASE = "https://api.mangadex.org"
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val MANGAUPDATES_API_BASE = "https://api.mangaupdates.com/v1"
        private const val JIKAN_API_BASE = "https://api.jikan.moe/v4"

        private const val SOURCE_ANILIST = "AniList"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val lenientJson = Json { ignoreUnknownKeys = true }

        private val MANGADEX_UUID_REGEX = Regex(
            """/(?:title|manga)/""" +
                """([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})""" +
                """(?:[/?#]|$)""",
        )
        private val BARE_UUID_REGEX = Regex(
            """^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""",
        )
        private val SPOILER_REGEX = Regex("~!.*?!~", setOf(RegexOption.DOT_MATCHES_ALL))
        private val MARKDOWN_IMAGE_REGEX = Regex("""!\[[^]]*]\([^)]*\)""")
        private val MARKDOWN_LINK_REGEX = Regex("""\[([^]]+)]\([^)]*\)""")
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val MARKDOWN_DECORATION_REGEX = Regex("""(\*\*|__|~~|`+|#{1,6}\s+|>+\s*)""")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SUBTITLE_DELIMITER_REGEX = Regex("""(?::(?!\d)|~| - | \u2014 | \u2013 | \()""")
        private val HONORIFIC_SUFFIX_REGEX = Regex(
            """(?:-|\s+)(?:san|chan|kun|sama|sensei|senpai)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val ROMAJI_WO_REGEX = Regex("""\bwo\b""")
        private val LATIN_OR_HANGUL_REGEX = Regex("""[A-Za-z\uAC00-\uD7AF]""")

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
            mangadex: ReviewSiteScore? = null,
        ): Double? {
            val valid = listOfNotNull(anilist?.score, mal?.score, mangaUpdates?.score, mangadex?.score)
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

        internal fun isScoreTitleMatch(query: String, candidate: String): Boolean {
            // Step A: Exact strict normalized match
            if (isStrictTitleMatch(query, listOf(candidate))) return true

            // Step B: Safe subtitle-prefix match (>= 3 words AND >= 18 alphanumeric chars)
            val candidatePrefix = extractSubtitlePrefix(candidate)
            if (candidatePrefix != null && isSafeSubtitlePrefix(candidatePrefix) &&
                isStrictTitleMatch(candidatePrefix, listOf(query))
            ) {
                return true
            }
            val queryPrefix = extractSubtitlePrefix(query)
            if (queryPrefix != null && isSafeSubtitlePrefix(queryPrefix) &&
                isStrictTitleMatch(queryPrefix, listOf(candidate))
            ) {
                return true
            }

            // Step C: Safe honorific / romaji particle variant match (both sides >= 3 words & >= 14 alnum chars)
            val normQuery = MeowmiSynopsisFetcher.normalizeTitle(query)
            val normCandidate = MeowmiSynopsisFetcher.normalizeTitle(candidate)
            if (!isLongEnoughForVariantMatch(normQuery) || !isLongEnoughForVariantMatch(normCandidate)) {
                return false
            }

            val variantQuery = normalizeTitleVariant(query)
            val variantCandidate = normalizeTitleVariant(candidate)
            if (variantQuery.length >= 2 && variantQuery == variantCandidate) return true

            if (candidatePrefix != null) {
                val variantCandPrefix = normalizeTitleVariant(candidatePrefix)
                if (isSafeSubtitlePrefix(variantCandPrefix) && variantCandPrefix == variantQuery) return true
            }
            if (queryPrefix != null) {
                val variantQueryPrefix = normalizeTitleVariant(queryPrefix)
                if (isSafeSubtitlePrefix(variantQueryPrefix) && variantQueryPrefix == variantCandidate) return true
            }
            return false
        }

        internal fun matchesAnyTitle(
            queryTitle: String,
            candidateTitles: List<String>,
            alternativeTitles: List<String> = emptyList(),
        ): Boolean {
            val queries = (listOf(queryTitle) + alternativeTitles).filter { it.isNotBlank() }
            if (queries.isEmpty()) return false
            return candidateTitles.any { candidate ->
                candidate.isNotBlank() && queries.any { query -> isScoreTitleMatch(query, candidate) }
            }
        }

        private fun extractSubtitlePrefix(raw: String): String? {
            val match = SUBTITLE_DELIMITER_REGEX.find(raw) ?: return null
            return raw.substring(0, match.range.first).trim().takeIf { it.isNotEmpty() }
        }

        private fun countWordsAndAlnum(normalized: String): Pair<Int, Int> {
            val wordCount = normalized.split(' ').count { it.isNotEmpty() }
            val alnumCount = normalized.count { it != ' ' }
            return wordCount to alnumCount
        }

        private fun isSafeSubtitlePrefix(prefix: String): Boolean {
            val norm = MeowmiSynopsisFetcher.normalizeTitle(prefix)
            val (words, alnum) = countWordsAndAlnum(norm)
            return words >= SUBTITLE_PREFIX_MIN_WORDS && alnum >= SUBTITLE_PREFIX_MIN_ALNUM
        }

        private fun isLongEnoughForVariantMatch(normalized: String): Boolean {
            val (words, alnum) = countWordsAndAlnum(normalized)
            return words >= VARIANT_MATCH_MIN_WORDS && alnum >= VARIANT_MATCH_MIN_ALNUM
        }

        private fun normalizeTitleVariant(raw: String): String {
            val stripped = raw.replace(HONORIFIC_SUFFIX_REGEX, "")
            return MeowmiSynopsisFetcher.normalizeTitle(stripped)
                .replace(ROMAJI_WO_REGEX, "o")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
        }

        fun sortScoreFor(entry: MangaReviewScores?, sort: SmartShelfSort): Double? {
            if (entry == null) return null
            val raw = when (sort) {
                SmartShelfSort.REVIEW_AVG -> entry.averageScore
                SmartShelfSort.REVIEW_ANILIST -> entry.anilist?.score
                SmartShelfSort.REVIEW_MAL -> entry.mal?.score
                SmartShelfSort.REVIEW_MANGA_UPDATES -> entry.mangaUpdates?.score
                SmartShelfSort.REVIEW_MANGADEX -> entry.mangadex?.score
                else -> null
            }
            return raw?.takeIf { it.isFinite() && it > 0.0 }
        }

        internal fun isEntryVersionValid(entry: MangaReviewScores): Boolean {
            if (entry.version < 1 || entry.version > CURRENT_SCHEMA_VERSION) return false
            if (entry.version < CURRENT_SCHEMA_VERSION) {
                return entry.averageScore != null && entry.mangadex != null
            }
            return true
        }

        fun isCacheValid(
            entry: MangaReviewScores?,
            nowMs: Long,
            ttlMs: Long? = null,
        ): Boolean {
            if (entry == null || !isEntryVersionValid(entry)) return false
            val effectiveTtl = ttlMs ?: if (entry.partial) PARTIAL_CACHE_TTL_MS else CACHE_TTL_MS
            val age = nowMs - entry.updatedAt
            return age in 0L until effectiveTtl
        }

        fun encodeEntry(entry: MangaReviewScores): String {
            return lenientJson.encodeToString(MangaReviewScores.serializer(), entry)
        }

        fun decodeEntry(
            jsonText: String,
            nowMs: Long? = null,
            ttlMs: Long? = null,
        ): MangaReviewScores? {
            val entry = runCatching {
                lenientJson.decodeFromString(MangaReviewScores.serializer(), jsonText)
            }.getOrNull() ?: return null
            if (!isEntryVersionValid(entry)) return null
            if (nowMs != null && !isCacheValid(entry, nowMs, ttlMs)) return null
            return entry
        }

        internal fun extractMangaDexUuid(sourceUrl: String?): String? {
            if (sourceUrl.isNullOrBlank()) return null
            val trimmed = sourceUrl.trim()
            if (BARE_UUID_REGEX.matches(trimmed)) {
                return trimmed.lowercase(Locale.US)
            }
            val match = MANGADEX_UUID_REGEX.find(trimmed) ?: return null
            return match.groupValues[1].lowercase(Locale.US)
        }

        internal fun parseMangaUpdatesLinkId(raw: String?): Long? {
            val clean = raw?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
            return if (clean.all { it in '0'..'9' }) {
                clean.toLongOrNull(10)?.takeIf { it > 0L }
            } else if (clean.all { it in '0'..'9' || it in 'a'..'z' }) {
                clean.toLongOrNull(36)?.takeIf { it > 0L }
            } else {
                null
            }
        }

        internal fun mergeQueryTitles(primary: String, altTitles: List<String>): List<String> {
            val seen = mutableSetOf<String>()
            return buildList {
                (listOf(primary) + altTitles).forEach { raw ->
                    val trimmed = raw.trim()
                    if (trimmed.isNotEmpty() && seen.add(trimmed.lowercase(Locale.US))) {
                        add(trimmed)
                    }
                }
            }
        }

        internal fun buildPhaseCMangaDexQueries(
            originalTitle: String,
            discoveredPrimaryTitle: String?,
            discoveredAltTitles: List<String>,
            maxQueries: Int = PHASE_C_MAX_SEARCHES,
        ): List<String> {
            if (maxQueries <= 0) return emptyList()
            val seen = mutableSetOf<String>()
            val primary = discoveredPrimaryTitle?.trim()?.takeIf { it.isNotEmpty() }
            val result = mutableListOf<String>()
            if (primary != null && seen.add(primary.lowercase(Locale.US))) {
                result.add(primary)
            }
            if (result.size < maxQueries) {
                val origLower = originalTitle.trim().lowercase(Locale.US)
                val distinctAlts = discoveredAltTitles
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it.lowercase(Locale.US) !in seen }
                    .distinctBy { it.lowercase(Locale.US) }
                val preferredAlt = distinctAlts.firstOrNull {
                    it.lowercase(Locale.US) != origLower && LATIN_OR_HANGUL_REGEX.containsMatchIn(it)
                } ?: distinctAlts.firstOrNull {
                    it.lowercase(Locale.US) != origLower
                } ?: distinctAlts.firstOrNull()
                if (preferredAlt != null) {
                    seen.add(preferredAlt.lowercase(Locale.US))
                    result.add(preferredAlt)
                }
            }
            return result.take(maxQueries)
        }

        internal suspend fun runPhaseCCrossBridge(
            originalTitle: String,
            muMatch: MangaUpdatesFetchResult,
            needsAniList: Boolean,
            needsMal: Boolean,
            searchMangaDex: suspend (query: String, matchTitles: List<String>) -> SiteFetchResult<MangaDexMetadata?>,
            fetchStats: suspend (uuid: String) -> SiteFetchResult<ReviewSiteScore?>,
            fetchAniListById: suspend (
                id: Long,
                allKnownTitles: List<String>,
            ) -> SiteFetchResult<Pair<ReviewSiteScore?, ReviewExcerpt?>>,
            fetchJikanById: suspend (id: Long, allKnownTitles: List<String>) -> SiteFetchResult<ReviewSiteScore?>,
        ): PhaseCBridgeOutcome {
            if (muMatch.seriesId == null) return PhaseCBridgeOutcome()
            val searchQueries = buildPhaseCMangaDexQueries(
                originalTitle = originalTitle,
                discoveredPrimaryTitle = muMatch.discoveredPrimaryTitle,
                discoveredAltTitles = muMatch.discoveredAltTitles,
            )
            if (searchQueries.isEmpty()) return PhaseCBridgeOutcome()

            val allKnownTitles = mergeQueryTitles(
                originalTitle,
                listOfNotNull(muMatch.discoveredPrimaryTitle) + muMatch.discoveredAltTitles,
            )

            var anySearchOk = false
            var anySearchFailed = false
            var matchedMeta: MangaDexMetadata? = null
            for (query in searchQueries) {
                val searchResult = searchMangaDex(query, allKnownTitles)
                if (searchResult.hostOk) anySearchOk = true
                if (searchResult.hostFailedOrSkipped) anySearchFailed = true
                if (searchResult.value != null) {
                    matchedMeta = searchResult.value
                    break
                }
                if (searchResult.hostFailedOrSkipped && !searchResult.hostOk) {
                    break
                }
            }

            val meta = matchedMeta ?: return PhaseCBridgeOutcome(
                searchHostOk = anySearchOk,
                searchHostFailedOrSkipped = anySearchFailed && !anySearchOk,
            )

            val (mdStatsRes, alRes, malRes) = coroutineScope {
                val statsDeferred = async { fetchStats(meta.uuid) }
                val alDeferred = async {
                    val id = meta.anilistId
                    if (needsAniList && id != null) {
                        fetchAniListById(id, allKnownTitles)
                    } else {
                        null
                    }
                }
                val malDeferred = async {
                    val id = meta.malId
                    if (needsMal && id != null) {
                        fetchJikanById(id, allKnownTitles)
                    } else {
                        null
                    }
                }
                Triple(statsDeferred.await(), alDeferred.await(), malDeferred.await())
            }

            return PhaseCBridgeOutcome(
                mdStats = mdStatsRes,
                anilist = alRes,
                mal = malRes,
                searchHostOk = anySearchOk,
                searchHostFailedOrSkipped = anySearchFailed && !anySearchOk,
                matchedMetadata = meta,
            )
        }

        internal fun parseMangaDexMetadataResponse(
            jsonText: String,
            queryTitle: String?,
            alternativeTitles: List<String> = emptyList(),
        ): MangaDexMetadata? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val item = when (val data = root["data"]) {
                    is JsonObject -> data
                    is JsonArray -> selectStrictMangaDexItem(data, queryTitle, alternativeTitles)
                    else -> null
                } ?: return null

                val uuid = item.string("id")?.trim()?.lowercase(Locale.US)
                    ?.takeIf { BARE_UUID_REGEX.matches(it) } ?: return null
                val attributes = item["attributes"] as? JsonObject
                val links = attributes?.get("links") as? JsonObject
                val alId = links?.string("al")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                val malId = links?.string("mal")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                val muId = parseMangaUpdatesLinkId(links?.string("mu"))
                val altTitles = extractMangaDexBoostTitles(attributes)
                MangaDexMetadata(
                    uuid = uuid,
                    anilistId = alId,
                    malId = malId,
                    mangaUpdatesId = muId,
                    altTitles = altTitles,
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun selectStrictMangaDexItem(
            items: JsonArray,
            queryTitle: String?,
            alternativeTitles: List<String>,
        ): JsonObject? {
            if (queryTitle.isNullOrBlank()) return items.firstOrNull() as? JsonObject
            for (element in items) {
                val item = element as? JsonObject ?: continue
                val attributes = item["attributes"] as? JsonObject ?: continue
                val candidates = collectAllMangaDexTitles(attributes)
                if (matchesAnyTitle(queryTitle, candidates, alternativeTitles)) {
                    return item
                }
            }
            return null
        }

        private fun collectAllMangaDexTitles(attributes: JsonObject): List<String> {
            return buildList {
                (attributes["title"] as? JsonObject)?.values?.forEach { elem ->
                    (elem as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                }
                (attributes["altTitles"] as? JsonArray)?.forEach { entry ->
                    (entry as? JsonObject)?.values?.forEach { elem ->
                        (elem as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
        }

        private fun extractMangaDexBoostTitles(attributes: JsonObject?): List<String> {
            if (attributes == null) return emptyList()
            val seen = mutableSetOf<String>()
            fun isBoostLang(lang: String): Boolean {
                val lower = lang.lowercase(Locale.US)
                return lower == "en" || lower.startsWith("en-") || lower.endsWith("-ro")
            }
            return buildList {
                fun addIfNew(raw: String?) {
                    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
                    if (seen.add(trimmed.lowercase(Locale.US))) add(trimmed)
                }
                (attributes["title"] as? JsonObject)?.forEach { (lang, elem) ->
                    if (isBoostLang(lang)) addIfNew((elem as? JsonPrimitive)?.contentOrNull)
                }
                (attributes["altTitles"] as? JsonArray)?.forEach { entry ->
                    (entry as? JsonObject)?.forEach { (lang, elem) ->
                        if (isBoostLang(lang)) addIfNew((elem as? JsonPrimitive)?.contentOrNull)
                    }
                }
            }
        }

        internal fun parseMangaDexStatsResponse(jsonText: String, uuid: String): ReviewSiteScore? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val statsMap = root["statistics"] as? JsonObject ?: return null
                val normalizedUuid = uuid.lowercase(Locale.US)
                val entry = (statsMap[uuid] as? JsonObject)
                    ?: (statsMap[normalizedUuid] as? JsonObject)
                    ?: (statsMap.entries.singleOrNull()?.value as? JsonObject)
                    ?: return null
                val ratingObj = entry["rating"] as? JsonObject ?: return null
                val raw = ratingObj.double("bayesian")?.takeIf { it > 0.0 }
                    ?: ratingObj.double("average")
                val normalized = normalizeScore(raw, scale = 10) ?: return null
                ReviewSiteScore(
                    score = normalized,
                    rawScore = roundTo2Decimals(raw ?: normalized),
                    scale = 10,
                    votes = entry.int("follows")?.takeIf { it > 0 },
                    remoteId = null,
                    url = "https://mangadex.org/title/$normalizedUuid",
                    remoteKey = normalizedUuid,
                )
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseAniListScoreResponse(
            jsonText: String,
            queryTitle: String?,
            includeReview: Boolean,
            alternativeTitles: List<String> = emptyList(),
        ): Pair<ReviewSiteScore?, ReviewExcerpt?> {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null to null
                val data = root["data"] as? JsonObject ?: return null to null
                val media = (data["Media"] as? JsonObject) ?: run {
                    val page = data["Page"] as? JsonObject ?: return null to null
                    val items = page["media"] as? JsonArray ?: return null to null
                    selectStrictAniListMedia(items, queryTitle, alternativeTitles)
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

        private fun selectStrictAniListMedia(
            items: JsonArray,
            queryTitle: String?,
            alternativeTitles: List<String> = emptyList(),
        ): JsonObject? {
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
                if (matchesAnyTitle(queryTitle, candidates, alternativeTitles)) {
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
            alternativeTitles: List<String> = emptyList(),
        ): ReviewSiteScore? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val item = when (val data = root["data"]) {
                    is JsonObject -> data
                    is JsonArray -> selectStrictJikanItem(data, queryTitle, alternativeTitles)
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

        private fun selectStrictJikanItem(
            items: JsonArray,
            queryTitle: String?,
            alternativeTitles: List<String> = emptyList(),
        ): JsonObject? {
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
                if (matchesAnyTitle(queryTitle, candidates, alternativeTitles)) {
                    return item
                }
            }
            return null
        }

        internal fun parseMangaUpdatesSearchBestId(
            jsonText: String,
            queryTitle: String,
            alternativeTitles: List<String> = emptyList(),
        ): Long? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val results = root["results"] as? JsonArray ?: return null
                for (element in results) {
                    val entry = element as? JsonObject ?: continue
                    val record = entry["record"] as? JsonObject ?: continue
                    val seriesId = record.long("series_id")?.takeIf { it > 0L } ?: continue
                    val title = record.string("title") ?: continue
                    if (matchesAnyTitle(queryTitle, listOf(title), alternativeTitles)) {
                        return seriesId
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseMangaUpdatesSearchCandidateIds(
            jsonText: String,
            limit: Int = MU_DETAIL_CANDIDATE_LIMIT,
        ): List<Long> {
            if (limit <= 0) return emptyList()
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return emptyList()
                val results = root["results"] as? JsonArray ?: return emptyList()
                val seen = linkedSetOf<Long>()
                for (element in results) {
                    val entry = element as? JsonObject ?: continue
                    val record = entry["record"] as? JsonObject ?: continue
                    val seriesId = record.long("series_id")?.takeIf { it > 0L } ?: continue
                    seen.add(seriesId)
                    if (seen.size >= limit) break
                }
                seen.toList()
            } catch (_: Exception) {
                emptyList()
            }
        }

        internal fun parseMangaUpdatesSeriesDetail(jsonText: String): MangaUpdatesDetail? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val seriesId = root.long("series_id")?.takeIf { it > 0L } ?: return null
                val primaryTitle = root.string("title")?.trim()?.takeIf { it.isNotEmpty() }
                val seen = mutableSetOf<String>()
                primaryTitle?.let { seen.add(it.lowercase(Locale.US)) }
                val associated = buildList {
                    (root["associated"] as? JsonArray)?.forEach { elem ->
                        val title = (elem as? JsonObject)?.string("title")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: return@forEach
                        if (seen.add(title.lowercase(Locale.US))) {
                            add(title)
                        }
                    }
                }
                MangaUpdatesDetail(
                    seriesId = seriesId,
                    title = primaryTitle,
                    associatedTitles = associated,
                    score = parseMangaUpdatesSeriesScore(jsonText),
                )
            } catch (_: Exception) {
                null
            }
        }

        internal fun isMangaUpdatesDetailTitleMatch(
            detail: MangaUpdatesDetail,
            queryTitle: String,
            alternativeTitles: List<String> = emptyList(),
        ): Boolean {
            val candidates = listOfNotNull(detail.title) + detail.associatedTitles
            return matchesAnyTitle(queryTitle, candidates, alternativeTitles)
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
