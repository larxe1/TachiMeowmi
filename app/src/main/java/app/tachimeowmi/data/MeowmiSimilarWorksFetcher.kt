package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.tachiyomi.data.track.TrackerManager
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.track.interactor.GetTracks
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SimilarWorkItem(
    val anilistId: Int,
    val title: String,
    val synonyms: List<String>,
    val coverUrl: String?,
    val averageScore: Int?,
    val chapters: Int?,
    val status: String?,
    val relation: String,
    val synopsis: String?,
    val tags: List<String>,
    val libraryMangaId: Long? = null,
)

@Inject
@SingleIn(AppScope::class)
class MeowmiSimilarWorksFetcher(
    private val networkHelper: NetworkHelper,
    private val getTracks: GetTracks,
    private val trackerManager: TrackerManager,
    private val getLibraryManga: GetLibraryManga,
    private val getCategories: GetCategories,
    private val meowmiShelfRepository: MeowmiShelfRepository,
    private val basePreferences: BasePreferences,
    private val getIncognitoState: GetIncognitoState,
    private val getManga: GetManga,
) {
    private val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val cacheMutex = Mutex()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    suspend fun fetchSimilarWorks(
        mangaId: Long,
        title: String,
        anilistId: Int? = null,
    ): List<SimilarWorkItem> = withContext(Dispatchers.IO) {
        if (basePreferences.incognitoMode.get()) return@withContext emptyList()

        val hiddenCategoryIds = try {
            meowmiShelfRepository.hiddenCategoryIds()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSimilarWorksFetcher failed reading hidden categories" }
            emptySet()
        }

        if (isPrivateManga(mangaId, hiddenCategoryIds)) {
            return@withContext emptyList()
        }

        val cleanTitle = title.trim()
        val resolvedId = resolveAniListId(mangaId, anilistId)
        if (resolvedId == null && cleanTitle.isEmpty()) {
            return@withContext emptyList()
        }

        val cacheKey = if (resolvedId != null) {
            "id:$resolvedId"
        } else {
            "title:${MeowmiSynopsisFetcher.normalizeTitle(cleanTitle)}"
        }

        val now = System.currentTimeMillis()
        val cached = getCached(cacheKey, now)
        val rawItems = if (cached != null) {
            cached
        } else {
            val fetched = executeAniListQuery(resolvedId, cleanTitle)
            if (fetched.isNotEmpty()) {
                putCached(cacheKey, fetched, System.currentTimeMillis())
            }
            fetched
        }

        if (rawItems.isEmpty()) return@withContext emptyList()
        annotateLibraryMatches(rawItems, hiddenCategoryIds)
    }

    private suspend fun isPrivateManga(mangaId: Long, hiddenCategoryIds: Set<Long>): Boolean {
        val manga = try {
            getManga.await(mangaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSimilarWorksFetcher failed reading manga=$mangaId" }
            return true
        }
        if (manga != null) {
            val isSourceIncognito = try {
                getIncognitoState.await(manga.source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiSimilarWorksFetcher failed checking incognito" }
                return true
            }
            if (isSourceIncognito) return true
        }

        if (hiddenCategoryIds.isNotEmpty()) {
            val isVault = try {
                getCategories.await(mangaId).any { it.id in hiddenCategoryIds }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiSimilarWorksFetcher failed checking categories" }
                return true
            }
            if (isVault) return true
        }

        return false
    }

    private suspend fun resolveAniListId(mangaId: Long, explicitId: Int?): Int? {
        if (explicitId != null && explicitId > 0) return explicitId
        val tracks = try {
            getTracks.await(mangaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSimilarWorksFetcher failed reading tracks for manga=$mangaId" }
            emptyList()
        }
        return tracks.firstOrNull {
            it.trackerId == trackerManager.aniList.id && it.remoteId in 1L..Int.MAX_VALUE.toLong()
        }?.remoteId?.toInt()
    }

    private fun executeAniListQuery(resolvedId: Int?, cleanTitle: String): List<SimilarWorkItem> {
        val payload = if (resolvedId != null) {
            buildJsonObject {
                put("query", ANILIST_BY_ID_QUERY)
                put(
                    "variables",
                    buildJsonObject {
                        put("id", resolvedId)
                    },
                )
            }.toString()
        } else {
            buildJsonObject {
                put("query", ANILIST_SEARCH_QUERY)
                put(
                    "variables",
                    buildJsonObject {
                        put("search", cleanTitle)
                    },
                )
            }.toString()
        }

        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body.string()
                parseSimilarWorks(
                    rawJson = body,
                    seedTitle = cleanTitle,
                    directId = resolvedId,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSimilarWorksFetcher request failed" }
            emptyList()
        }
    }

    private suspend fun annotateLibraryMatches(
        items: List<SimilarWorkItem>,
        hiddenCategoryIds: Set<Long>,
    ): List<SimilarWorkItem> {
        val library = try {
            getLibraryManga.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSimilarWorksFetcher failed reading library" }
            return items
        }

        val visibleByTitle = HashMap<String, Long>(library.size)
        for (entry in library) {
            if (hiddenCategoryIds.isNotEmpty() && entry.categories.any { it in hiddenCategoryIds }) {
                continue
            }
            val key = MeowmiSynopsisFetcher.normalizeTitle(entry.manga.title)
            if (key.isNotEmpty() && key !in visibleByTitle) {
                visibleByTitle[key] = entry.manga.id
            }
        }
        if (visibleByTitle.isEmpty()) return items

        return items.map { item ->
            val matchedId = (sequenceOf(item.title) + item.synonyms.asSequence())
                .map { MeowmiSynopsisFetcher.normalizeTitle(it) }
                .firstNotNullOfOrNull { key -> visibleByTitle[key] }
            if (matchedId != null) item.copy(libraryMangaId = matchedId) else item
        }
    }

    private suspend fun getCached(key: String, nowMs: Long): List<SimilarWorkItem>? {
        return cacheMutex.withLock {
            val iterator = cache.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (nowMs - entry.value.storedAtMs >= CACHE_TTL_MS) {
                    iterator.remove()
                }
            }
            cache[key]?.items
        }
    }

    private suspend fun putCached(key: String, items: List<SimilarWorkItem>, nowMs: Long) {
        cacheMutex.withLock {
            val iterator = cache.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (nowMs - entry.value.storedAtMs >= CACHE_TTL_MS) {
                    iterator.remove()
                }
            }
            cache[key] = CacheEntry(items = items, storedAtMs = nowMs)
        }
    }

    private data class CacheEntry(
        val items: List<SimilarWorkItem>,
        val storedAtMs: Long,
    )

    companion object {
        private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private const val USER_AGENT = "TachiMeowmi-Android/1.0"
        private const val REQUEST_TIMEOUT_SECONDS = 12L

        private const val CACHE_TTL_MS = 30L * 60L * 1000L
        private const val MAX_CACHE_ENTRIES = 50
        private const val MAX_SIMILAR_ITEMS = 16
        private const val MAX_TAGS = 8
        private const val MIN_TAG_RANK = 55
        private const val MAX_SYNOPSIS_LENGTH = 360
        private const val TITLE_MATCH_THRESHOLD = 0.80

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val lenientJson = Json { ignoreUnknownKeys = true }
        private val SCRIPT_OR_STYLE_REGEX = Regex(
            "<(script|style)(?:\\s[^>]*)?>.*?</\\1>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val MULTI_WHITESPACE_REGEX = Regex("\\s+")

        private val MEDIA_FIELDS = """
            id
            type
            format
            status
            chapters
            averageScore
            isAdult
            description(asHtml: false)
            coverImage { large medium }
            genres
            tags { name rank isMediaSpoiler isGeneralSpoiler }
            title { english romaji native }
            synonyms
        """.trimIndent()

        private val ANILIST_BY_ID_QUERY = """
            query (${"$"}id: Int) {
              Media(id: ${"$"}id, type: MANGA, isAdult: false) {
                id
                type
                isAdult
                title { english romaji native }
                synonyms
                relations {
                  edges {
                    relationType(version: 2)
                    node {
                      $MEDIA_FIELDS
                    }
                  }
                }
                recommendations(sort: RATING_DESC, perPage: 16) {
                  nodes {
                    mediaRecommendation {
                      $MEDIA_FIELDS
                    }
                  }
                }
              }
            }
        """.trimIndent()

        private val ANILIST_SEARCH_QUERY = """
            query (${"$"}search: String) {
              Page(page: 1, perPage: 5) {
                media(search: ${"$"}search, type: MANGA, isAdult: false, sort: SEARCH_MATCH) {
                  id
                  type
                  isAdult
                  title { english romaji native }
                  synonyms
                  relations {
                    edges {
                      relationType(version: 2)
                      node {
                        $MEDIA_FIELDS
                      }
                    }
                  }
                  recommendations(sort: RATING_DESC, perPage: 16) {
                    nodes {
                      mediaRecommendation {
                        $MEDIA_FIELDS
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        fun parseSimilarWorks(
            rawJson: String,
            seedTitle: String,
            directId: Int? = null,
        ): List<SimilarWorkItem> {
            return try {
                val root = lenientJson.parseToJsonElement(rawJson) as? JsonObject ?: return emptyList()
                val data = root["data"] as? JsonObject ?: return emptyList()
                val seedMedia = (data["Media"] as? JsonObject)?.takeIf { isAllowedSeed(it) } ?: run {
                    val page = data["Page"] as? JsonObject ?: return emptyList()
                    val mediaList = page["media"] as? JsonArray ?: return emptyList()
                    selectBestSeedMedia(mediaList, seedTitle)
                } ?: return emptyList()

                val seedId = directId?.takeIf { it > 0 } ?: seedMedia.int("id")
                val seenIds = HashSet<Int>()
                if (seedId != null && seedId > 0) {
                    seenIds.add(seedId)
                }

                val results = ArrayList<SimilarWorkItem>(MAX_SIMILAR_ITEMS)

                val relationsEdges = (seedMedia["relations"] as? JsonObject)
                    ?.get("edges") as? JsonArray
                if (relationsEdges != null) {
                    for (edgeElement in relationsEdges) {
                        if (results.size >= MAX_SIMILAR_ITEMS) break
                        val edge = edgeElement as? JsonObject ?: continue
                        val relation = mapRelationType(edge.string("relationType")) ?: continue
                        val node = edge["node"] as? JsonObject ?: continue
                        val item = parseMediaItem(node, relation, seenIds) ?: continue
                        results += item
                    }
                }

                val recommendationNodes = (seedMedia["recommendations"] as? JsonObject)
                    ?.get("nodes") as? JsonArray
                if (recommendationNodes != null) {
                    for (recElement in recommendationNodes) {
                        if (results.size >= MAX_SIMILAR_ITEMS) break
                        val recObj = recElement as? JsonObject ?: continue
                        val node = recObj["mediaRecommendation"] as? JsonObject ?: continue
                        val item = parseMediaItem(node, RELATION_SIMILAR, seenIds) ?: continue
                        results += item
                    }
                }

                results
            } catch (_: Exception) {
                emptyList()
            }
        }

        private const val RELATION_SIMILAR = "Similar"

        private fun isAllowedSeed(media: JsonObject): Boolean {
            if (media.bool("isAdult") == true) return false
            val type = media.string("type")
            if (type != null && !type.equals("MANGA", ignoreCase = true)) return false
            return true
        }

        private fun selectBestSeedMedia(items: JsonArray, seedTitle: String): JsonObject? {
            val cleanSeed = seedTitle.trim()
            if (cleanSeed.isEmpty()) return null
            var bestScore = 0.0
            var bestMedia: JsonObject? = null
            for (element in items) {
                val media = element as? JsonObject ?: continue
                if (!isAllowedSeed(media)) continue
                val candidateTitles = collectCandidateTitles(media)
                val score = candidateTitles.maxOfOrNull {
                    MeowmiSynopsisFetcher.titleMatchScore(cleanSeed, it)
                } ?: 0.0
                if (score >= TITLE_MATCH_THRESHOLD && score > bestScore) {
                    bestScore = score
                    bestMedia = media
                }
            }
            return bestMedia
        }

        private fun parseMediaItem(
            node: JsonObject,
            relation: String,
            seenIds: MutableSet<Int>,
        ): SimilarWorkItem? {
            val id = node.int("id")?.takeIf { it > 0 } ?: return null
            val type = node.string("type") ?: return null
            if (!type.equals("MANGA", ignoreCase = true)) return null
            if (node.bool("isAdult") != false) return null
            if (id in seenIds) return null

            val titleObj = node["title"] as? JsonObject
            val english = titleObj?.string("english")?.trim()?.takeIf { it.isNotEmpty() }
            val romaji = titleObj?.string("romaji")?.trim()?.takeIf { it.isNotEmpty() }
            val native = titleObj?.string("native")?.trim()?.takeIf { it.isNotEmpty() }
            val primaryTitle = english ?: romaji ?: native ?: return null

            val rawSynonyms = (node["synonyms"] as? JsonArray)
                .orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            val allAlternateTitles = listOfNotNull(english, romaji, native) + rawSynonyms
            val primaryKey = primaryTitle.lowercase(Locale.ROOT)
            val seenTitles = hashSetOf(primaryKey)
            val synonyms = buildList {
                for (candidate in allAlternateTitles) {
                    val key = candidate.lowercase(Locale.ROOT)
                    if (seenTitles.add(key)) {
                        add(candidate)
                    }
                }
            }

            val coverObj = node["coverImage"] as? JsonObject
            val coverUrl = listOfNotNull(coverObj?.string("large"), coverObj?.string("medium"))
                .map { it.trim() }
                .firstOrNull {
                    it.startsWith("https://", ignoreCase = true) ||
                        it.startsWith("http://", ignoreCase = true)
                }

            val genres = (node["genres"] as? JsonArray)
                .orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

            val rankedTags = (node["tags"] as? JsonArray)
                .orEmpty()
                .mapNotNull { element ->
                    val tag = element as? JsonObject ?: return@mapNotNull null
                    val isMediaSpoiler = tag.bool("isMediaSpoiler") == true
                    val isGeneralSpoiler = tag.bool("isGeneralSpoiler") == true
                    if (isMediaSpoiler || isGeneralSpoiler) return@mapNotNull null
                    val rank = tag.int("rank") ?: return@mapNotNull null
                    if (rank < MIN_TAG_RANK) return@mapNotNull null
                    val name = tag.string("name") ?: return@mapNotNull null
                    name to rank
                }
                .sortedByDescending { it.second }
                .map { it.first }

            val tags = MeowmiTagFetcher.mergeAndNormalizeTags(genres, rankedTags, maxTags = MAX_TAGS)
            val synopsis = cleanAndCapSynopsis(node.string("description"))

            seenIds.add(id)
            return SimilarWorkItem(
                anilistId = id,
                title = primaryTitle,
                synonyms = synonyms,
                coverUrl = coverUrl,
                averageScore = node.int("averageScore")?.takeIf { it in 0..100 },
                chapters = node.int("chapters")?.takeIf { it > 0 },
                status = node.string("status")?.trim()?.takeIf { it.isNotEmpty() },
                relation = relation,
                synopsis = synopsis,
                tags = tags,
            )
        }

        private fun collectCandidateTitles(media: JsonObject): List<String> {
            val titleObj = media["title"] as? JsonObject
            return buildList {
                titleObj?.string("english")?.let(::add)
                titleObj?.string("romaji")?.let(::add)
                titleObj?.string("native")?.let(::add)
                (media["synonyms"] as? JsonArray)?.forEach { element ->
                    (element as? JsonPrimitive)?.contentOrNull?.let(::add)
                }
            }
        }

        private fun mapRelationType(raw: String?): String? {
            return when (raw?.uppercase(Locale.ROOT)) {
                "PREQUEL" -> "Prequel"
                "SEQUEL" -> "Sequel"
                "SPIN_OFF" -> "Spin-off"
                "SIDE_STORY" -> "Side story"
                "ALTERNATIVE" -> "Alternative"
                "PARENT" -> "Parent story"
                "SUMMARY" -> "Summary"
                else -> null
            }
        }

        private fun cleanAndCapSynopsis(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val withoutScripts = raw.replace(SCRIPT_OR_STYLE_REGEX, " ")
            val cleaned = MeowmiSynopsisFetcher.cleanSynopsis(withoutScripts)
                .replace(MULTI_WHITESPACE_REGEX, " ")
                .trim()
            if (cleaned.isEmpty()) return null
            if (cleaned.length <= MAX_SYNOPSIS_LENGTH) return cleaned
            val sliced = cleaned.substring(0, MAX_SYNOPSIS_LENGTH - 1)
            val lastSpace = sliced.lastIndexOf(' ')
            val trimmed = if (lastSpace > MAX_SYNOPSIS_LENGTH / 2) {
                sliced.substring(0, lastSpace)
            } else {
                sliced
            }
            return trimmed.trimEnd('.', ',', ';', ':', ' ') + "\u2026"
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.bool(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull
    }
}
