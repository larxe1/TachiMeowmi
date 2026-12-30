package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.manga.TrackerTagRow
import tachiyomi.domain.track.interactor.GetTracks
import java.util.Locale
import java.util.concurrent.TimeUnit

data class TrackerTagEntry(
    val mangaId: Long,
    val tags: List<String>,
    val sources: List<String>,
    val updatedAt: Long,
)

sealed interface TagFetchResult {
    data class Updated(val tags: List<String>, val sources: List<String>) : TagFetchResult
    data object NotFound : TagFetchResult
    data class Error(val message: String) : TagFetchResult
}

@Inject
@SingleIn(AppScope::class)
class MeowmiTagFetcher(
    private val networkHelper: NetworkHelper,
    private val getTracks: GetTracks,
    private val trackerManager: TrackerManager,
    private val mangaRepositoryImpl: MangaRepositoryImpl,
) {
    private val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val rateLimitMutex = Mutex()
    private val nextAllowedRequestMs = mutableMapOf<String, Long>()

    fun observeAllTags(): Flow<Map<Long, TrackerTagEntry>> {
        return mangaRepositoryImpl.observeAllTrackerTags().map { rows ->
            rows.associate { row ->
                row.mangaId to row.toEntry()
            }
        }
    }

    fun observeTagsForManga(mangaId: Long): Flow<TrackerTagEntry?> {
        return mangaRepositoryImpl.observeTrackerTagsByMangaId(mangaId).map { row ->
            row?.toEntry()
        }
    }

    suspend fun fetchAndSaveTags(mangaId: Long, title: String): TagFetchResult = withContext(Dispatchers.IO) {
        val tracks = try {
            getTracks.await(mangaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiTagFetcher failed reading tracks for manga=$mangaId" }
            emptyList()
        }

        val collectedTagLists = mutableListOf<List<String>>()
        val sources = mutableListOf<String>()
        var lastError: String? = null

        val aniListId = tracks.firstOrNull {
            it.trackerId == trackerManager.aniList.id && it.remoteId > 0L
        }?.remoteId
        if (aniListId != null) {
            val outcome = fetchAniListById(aniListId)
            if (outcome.tags.isNotEmpty()) {
                collectedTagLists += outcome.tags
                sources += SOURCE_ANILIST
            }
            outcome.error?.let { lastError = it }
        }

        val muId = tracks.firstOrNull {
            it.trackerId == trackerManager.mangaUpdates.id && it.remoteId > 0L
        }?.remoteId
        if (muId != null) {
            val outcome = fetchMangaUpdatesById(muId)
            if (outcome.tags.isNotEmpty()) {
                collectedTagLists += outcome.tags
                sources += SOURCE_MANGA_UPDATES
            }
            outcome.error?.let { lastError = it }
        }

        val malId = tracks.firstOrNull {
            it.trackerId == trackerManager.myAnimeList.id && it.remoteId > 0L
        }?.remoteId
        if (malId != null) {
            val outcome = fetchJikanById(malId)
            if (outcome.tags.isNotEmpty()) {
                collectedTagLists += outcome.tags
                sources += SOURCE_MYANIMELIST
            }
            outcome.error?.let { lastError = it }
        }

        val cleanTitle = title.trim()
        if (collectedTagLists.isEmpty() && cleanTitle.isNotEmpty()) {
            val aniListSearch = fetchAniListBySearch(cleanTitle)
            if (aniListSearch.tags.isNotEmpty()) {
                collectedTagLists += aniListSearch.tags
                sources += SOURCE_ANILIST
            }
            aniListSearch.error?.let { lastError = it }

            if (mergeAndNormalizeTags(*collectedTagLists.toTypedArray()).size < RICH_TAG_THRESHOLD) {
                val muSearch = fetchMangaUpdatesBySearch(cleanTitle)
                if (muSearch.tags.isNotEmpty()) {
                    collectedTagLists += muSearch.tags
                    sources += SOURCE_MANGA_UPDATES
                }
                muSearch.error?.let { lastError = it }
            }

            if (mergeAndNormalizeTags(*collectedTagLists.toTypedArray()).size < RICH_TAG_THRESHOLD) {
                val jikanSearch = fetchJikanBySearch(cleanTitle)
                if (jikanSearch.tags.isNotEmpty()) {
                    collectedTagLists += jikanSearch.tags
                    sources += SOURCE_MYANIMELIST
                }
                jikanSearch.error?.let { lastError = it }
            }
        }

        val mergedTags = mergeAndNormalizeTags(*collectedTagLists.toTypedArray())
        val uniqueSources = sources.distinct()
        if (mergedTags.isNotEmpty()) {
            return@withContext try {
                mangaRepositoryImpl.upsertTrackerTags(
                    mangaId = mangaId,
                    tagsJson = encodeStringList(mergedTags),
                    sourcesJson = encodeStringList(uniqueSources),
                    updatedAt = System.currentTimeMillis(),
                )
                TagFetchResult.Updated(tags = mergedTags, sources = uniqueSources)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "MeowmiTagFetcher failed saving tags for manga=$mangaId" }
                TagFetchResult.Error(e.message ?: "Could not save tags")
            }
        }

        val error = lastError
        if (error != null) {
            TagFetchResult.Error(error)
        } else {
            TagFetchResult.NotFound
        }
    }

    suspend fun fetchAndSaveTagsForLibrary(
        mangas: List<Pair<Long, String>>,
        onlyMissing: Boolean = true,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    ): Int {
        val uniqueMangas = mangas.distinctBy { it.first }
        val existingIds = if (onlyMissing && uniqueMangas.isNotEmpty()) {
            try {
                mangaRepositoryImpl.getAllTrackerTags()
                    .filter { decodeStringList(it.tagsJson).isNotEmpty() }
                    .map { it.mangaId }
                    .toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiTagFetcher failed reading existing tags" }
                emptySet()
            }
        } else {
            emptySet()
        }

        val targets = uniqueMangas.filter { (id, title) ->
            title.isNotBlank() && (!onlyMissing || id !in existingIds)
        }

        onProgress(0, targets.size)
        var updatedCount = 0
        targets.forEachIndexed { index, (mangaId, title) ->
            when (fetchAndSaveTags(mangaId, title)) {
                is TagFetchResult.Updated -> updatedCount++
                TagFetchResult.NotFound, is TagFetchResult.Error -> Unit
            }
            onProgress(index + 1, targets.size)
        }
        return updatedCount
    }

    private suspend fun fetchAniListById(aniListId: Long): TagsOutcome {
        val payload = buildJsonObject {
            put("query", ANILIST_BY_ID_QUERY)
            put(
                "variables",
                buildJsonObject {
                    put("id", aniListId)
                },
            )
        }.toString()
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeRequest(request, ANILIST_MIN_INTERVAL_MS) { body ->
            parseAniListTags(body, queryTitle = null)
        }
    }

    private suspend fun fetchAniListBySearch(title: String): TagsOutcome {
        val payload = buildJsonObject {
            put("query", ANILIST_SEARCH_QUERY)
            put(
                "variables",
                buildJsonObject {
                    put("search", title)
                },
            )
        }.toString()
        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeRequest(request, ANILIST_MIN_INTERVAL_MS) { body ->
            parseAniListTags(body, queryTitle = title)
        }
    }

    private suspend fun fetchMangaUpdatesById(seriesId: Long): TagsOutcome {
        val request = Request.Builder()
            .url("$MANGAUPDATES_API_BASE/series/$seriesId")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        return executeRequest(request, MANGAUPDATES_MIN_INTERVAL_MS) { body ->
            parseMangaUpdatesTags(body)
        }
    }

    private suspend fun fetchMangaUpdatesBySearch(title: String): TagsOutcome {
        val payload = buildJsonObject {
            put("search", title)
            put("perpage", SEARCH_LIMIT)
        }.toString()
        val request = Request.Builder()
            .url("$MANGAUPDATES_API_BASE/series/search")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        var matchedId: Long? = null
        val searchOutcome = executeRequest(request, MANGAUPDATES_MIN_INTERVAL_MS) { body ->
            matchedId = MeowmiSynopsisFetcher.parseMangaUpdatesSearchBestId(body, title)
            emptyList()
        }
        val seriesId = matchedId ?: return searchOutcome
        return fetchMangaUpdatesById(seriesId)
    }

    private suspend fun fetchJikanById(malId: Long): TagsOutcome {
        val request = Request.Builder()
            .url("$JIKAN_API_BASE/manga/$malId")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        return executeRequest(request, JIKAN_MIN_INTERVAL_MS) { body ->
            parseJikanTags(body, queryTitle = null)
        }
    }

    private suspend fun fetchJikanBySearch(title: String): TagsOutcome {
        val url = "$JIKAN_API_BASE/manga".toHttpUrl().newBuilder()
            .addQueryParameter("q", title)
            .addQueryParameter("limit", SEARCH_LIMIT.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        return executeRequest(request, JIKAN_MIN_INTERVAL_MS) { body ->
            parseJikanTags(body, queryTitle = title)
        }
    }

    private suspend fun executeRequest(
        request: Request,
        minIntervalMs: Long,
        parser: (String) -> List<String>,
    ): TagsOutcome {
        awaitRateLimit(request.url.host, minIntervalMs)
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> {
                        val body = response.body.string()
                        TagsOutcome(tags = parser(body))
                    }
                    response.code == 404 -> TagsOutcome()
                    response.code == 429 -> TagsOutcome(error = "HTTP 429 rate limited")
                    response.code >= 500 -> TagsOutcome(error = "HTTP ${response.code}")
                    else -> TagsOutcome()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiTagFetcher request failed: ${request.url.host}" }
            TagsOutcome(error = e.message ?: e.javaClass.simpleName)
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

    private fun TrackerTagRow.toEntry(): TrackerTagEntry {
        return TrackerTagEntry(
            mangaId = mangaId,
            tags = decodeStringList(tagsJson),
            sources = decodeStringList(sourcesJson),
            updatedAt = updatedAt,
        )
    }

    private data class TagsOutcome(
        val tags: List<String> = emptyList(),
        val error: String? = null,
    )

    companion object {
        const val MAX_TAGS = 24
        private const val RICH_TAG_THRESHOLD = 5
        private const val SEARCH_LIMIT = 5
        private const val REQUEST_TIMEOUT_SECONDS = 12L

        private const val ANILIST_MIN_RANK = 55
        private const val MANGAUPDATES_MIN_VOTES = 3
        private const val MANGAUPDATES_MAX_CATEGORIES = 12
        private const val TITLE_MATCH_THRESHOLD = 0.80

        private const val ANILIST_MIN_INTERVAL_MS = 700L
        private const val MANGAUPDATES_MIN_INTERVAL_MS = 500L
        private const val JIKAN_MIN_INTERVAL_MS = 600L

        private const val USER_AGENT = "TachiMeowmi-Android/1.0"
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val MANGAUPDATES_API_BASE = "https://api.mangaupdates.com/v1"
        private const val JIKAN_API_BASE = "https://api.jikan.moe/v4"

        private const val SOURCE_ANILIST = "AniList"
        private const val SOURCE_MANGA_UPDATES = "MangaUpdates"
        private const val SOURCE_MYANIMELIST = "MyAnimeList"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val lenientJson = Json { ignoreUnknownKeys = true }

        private val ANILIST_BY_ID_QUERY = """
            query (${"$"}id: Int) {
              Media(id: ${"$"}id, type: MANGA) {
                title { romaji english native }
                genres
                tags { name rank isMediaSpoiler isGeneralSpoiler }
              }
            }
        """.trimIndent()

        private val ANILIST_SEARCH_QUERY = """
            query (${"$"}search: String) {
              Page(page: 1, perPage: 5) {
                media(search: ${"$"}search, type: MANGA) {
                  title { romaji english native }
                  genres
                  tags { name rank isMediaSpoiler isGeneralSpoiler }
                }
              }
            }
        """.trimIndent()

        fun parseAniListTags(jsonText: String, queryTitle: String? = null): List<String> {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return emptyList()
                val data = root["data"] as? JsonObject ?: return emptyList()
                val media = (data["Media"] as? JsonObject) ?: run {
                    val page = data["Page"] as? JsonObject ?: return emptyList()
                    val items = page["media"] as? JsonArray ?: return emptyList()
                    selectBestAniListMedia(items, queryTitle)
                } ?: return emptyList()

                val genres = (media["genres"] as? JsonArray)
                    .orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

                val rankedTags = (media["tags"] as? JsonArray)
                    .orEmpty()
                    .mapNotNull { element ->
                        val tag = element as? JsonObject ?: return@mapNotNull null
                        val isMediaSpoiler = (tag["isMediaSpoiler"] as? JsonPrimitive)?.booleanOrNull == true
                        val isGeneralSpoiler = (tag["isGeneralSpoiler"] as? JsonPrimitive)?.booleanOrNull == true
                        if (isMediaSpoiler || isGeneralSpoiler) return@mapNotNull null
                        val rank = (tag["rank"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                        if (rank < ANILIST_MIN_RANK) return@mapNotNull null
                        val name = (tag["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        name to rank
                    }
                    .sortedByDescending { it.second }
                    .map { it.first }

                mergeAndNormalizeTags(genres, rankedTags)
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun parseMangaUpdatesTags(jsonText: String): List<String> {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return emptyList()
                val genres = (root["genres"] as? JsonArray)
                    .orEmpty()
                    .mapNotNull { element ->
                        val obj = element as? JsonObject ?: return@mapNotNull null
                        (obj["genre"] as? JsonPrimitive)?.contentOrNull
                    }

                val categories = (root["categories"] as? JsonArray)
                    .orEmpty()
                    .mapNotNull { element ->
                        val obj = element as? JsonObject ?: return@mapNotNull null
                        val votes = (obj["votes"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                        if (votes < MANGAUPDATES_MIN_VOTES) return@mapNotNull null
                        val name = (obj["category"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        name to votes
                    }
                    .sortedByDescending { it.second }
                    .take(MANGAUPDATES_MAX_CATEGORIES)
                    .map { it.first }

                mergeAndNormalizeTags(genres, categories)
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun parseJikanTags(jsonText: String, queryTitle: String? = null): List<String> {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return emptyList()
                val item = when (val data = root["data"]) {
                    is JsonObject -> data
                    is JsonArray -> selectBestJikanItem(data, queryTitle)
                    else -> null
                } ?: return emptyList()

                val genres = extractNamedObjects(item["genres"])
                val themes = extractNamedObjects(item["themes"])
                val demographics = extractNamedObjects(item["demographics"])

                mergeAndNormalizeTags(genres, themes, demographics)
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun mergeAndNormalizeTags(vararg tagLists: List<String>, maxTags: Int = MAX_TAGS): List<String> {
            if (maxTags <= 0) return emptyList()
            val seen = HashSet<String>()
            val result = mutableListOf<String>()
            for (list in tagLists) {
                for (raw in list) {
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) continue
                    val key = trimmed.lowercase(Locale.ROOT)
                    if (seen.add(key)) {
                        result += trimmed
                        if (result.size >= maxTags) return result
                    }
                }
            }
            return result
        }

        internal fun encodeStringList(items: List<String>): String {
            return JsonArray(items.map(::JsonPrimitive)).toString()
        }

        internal fun decodeStringList(jsonText: String): List<String> {
            return try {
                val array = lenientJson.parseToJsonElement(jsonText) as? JsonArray ?: return emptyList()
                array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun selectBestAniListMedia(items: JsonArray, queryTitle: String?): JsonObject? {
            if (queryTitle.isNullOrBlank()) {
                return items.firstOrNull() as? JsonObject
            }
            var bestScore = 0.0
            var bestMedia: JsonObject? = null
            for (element in items) {
                val media = element as? JsonObject ?: continue
                val titleObj = media["title"] as? JsonObject ?: continue
                val candidateTitles = listOfNotNull(
                    (titleObj["romaji"] as? JsonPrimitive)?.contentOrNull,
                    (titleObj["english"] as? JsonPrimitive)?.contentOrNull,
                    (titleObj["native"] as? JsonPrimitive)?.contentOrNull,
                )
                val score = candidateTitles.maxOfOrNull {
                    MeowmiSynopsisFetcher.titleMatchScore(queryTitle, it)
                } ?: 0.0
                if (score >= TITLE_MATCH_THRESHOLD && score > bestScore) {
                    bestScore = score
                    bestMedia = media
                }
            }
            return bestMedia
        }

        private fun selectBestJikanItem(items: JsonArray, queryTitle: String?): JsonObject? {
            if (queryTitle.isNullOrBlank()) {
                return items.firstOrNull() as? JsonObject
            }
            var bestScore = 0.0
            var bestItem: JsonObject? = null
            for (element in items) {
                val item = element as? JsonObject ?: continue
                val candidateTitles = buildList {
                    (item["title"] as? JsonPrimitive)?.contentOrNull?.let(::add)
                    (item["title_english"] as? JsonPrimitive)?.contentOrNull?.let(::add)
                    (item["title_japanese"] as? JsonPrimitive)?.contentOrNull?.let(::add)
                    (item["titles"] as? JsonArray)?.forEach { titleObj ->
                        ((titleObj as? JsonObject)?.get("title") as? JsonPrimitive)
                            ?.contentOrNull
                            ?.let(::add)
                    }
                }
                val score = candidateTitles.maxOfOrNull {
                    MeowmiSynopsisFetcher.titleMatchScore(queryTitle, it)
                } ?: 0.0
                if (score >= TITLE_MATCH_THRESHOLD && score > bestScore) {
                    bestScore = score
                    bestItem = item
                }
            }
            return bestItem
        }

        private fun extractNamedObjects(element: JsonElement?): List<String> {
            return (element as? JsonArray)
                .orEmpty()
                .mapNotNull { entry ->
                    val obj = entry as? JsonObject ?: return@mapNotNull null
                    (obj["name"] as? JsonPrimitive)?.contentOrNull
                }
        }
    }
}
