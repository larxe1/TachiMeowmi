package app.tachimeowmi.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.track.repository.TrackRepository
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

sealed interface SynopsisFetchResult {
    data class Updated(val synopsis: String, val source: String) : SynopsisFetchResult
    data object Skipped : SynopsisFetchResult
    data object NotFound : SynopsisFetchResult
    data class Error(val message: String) : SynopsisFetchResult
}

@Inject
@SingleIn(AppScope::class)
class MeowmiSynopsisFetcher(
    context: Context,
    private val networkHelper: NetworkHelper,
    private val trackRepository: TrackRepository,
    private val mangaRepository: MangaRepository,
    private val trackerManager: TrackerManager,
) {
    private val prefs: SharedPreferences = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _autoFetchSynopsisFlow = MutableStateFlow(
        prefs.getBoolean(KEY_AUTO_FETCH_SYNOPSIS, DEFAULT_AUTO_FETCH_SYNOPSIS),
    )
    val autoFetchSynopsisFlow: StateFlow<Boolean> = _autoFetchSynopsisFlow.asStateFlow()

    // Keep strong reference so SharedPreferences does not GC the listener.
    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPrefs, key ->
        if (key == KEY_AUTO_FETCH_SYNOPSIS || key == null) {
            _autoFetchSynopsisFlow.value = sharedPrefs.getBoolean(
                KEY_AUTO_FETCH_SYNOPSIS,
                DEFAULT_AUTO_FETCH_SYNOPSIS,
            )
        }
    }

    private val attemptedMangaIds: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    private val client: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
    }

    val autoFetchSynopsis: Boolean
        get() = prefs.getBoolean(KEY_AUTO_FETCH_SYNOPSIS, DEFAULT_AUTO_FETCH_SYNOPSIS)

    fun setAutoFetchSynopsis(enabled: Boolean) {
        prefs.edit {
            putBoolean(KEY_AUTO_FETCH_SYNOPSIS, enabled)
        }
        _autoFetchSynopsisFlow.value = enabled
    }

    suspend fun fetchAndApplyIfMissing(manga: Manga): SynopsisFetchResult {
        if (!shouldAutoFetch(manga, autoFetchSynopsis, attemptedMangaIds)) {
            return SynopsisFetchResult.Skipped
        }
        return try {
            fetchAndApplyInternal(manga)
        } catch (e: CancellationException) {
            attemptedMangaIds.remove(manga.id)
            throw e
        }
    }

    suspend fun fetchAndApplyManual(manga: Manga): SynopsisFetchResult {
        return fetchAndApplyInternal(manga)
    }

    private suspend fun fetchAndApplyInternal(manga: Manga): SynopsisFetchResult = withContext(Dispatchers.IO) {
        var lastError: String? = null
        val tracks = try {
            trackRepository.getTracksByMangaId(manga.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSynopsisFetcher failed reading tracks for manga=${manga.id}" }
            emptyList()
        }

        val muTrack = tracks.firstOrNull { it.trackerId == trackerManager.mangaUpdates.id && it.remoteId > 0L }
        if (muTrack != null) {
            val outcome = fetchMangaUpdatesById(muTrack.remoteId)
            if (outcome.synopsis != null) {
                return@withContext persistSynopsis(manga.id, outcome.synopsis, SOURCE_MANGA_UPDATES)
            }
            outcome.error?.let { lastError = it }
        }

        val malTrack = tracks.firstOrNull { it.trackerId == trackerManager.myAnimeList.id && it.remoteId > 0L }
        if (malTrack != null) {
            val outcome = fetchJikanById(malTrack.remoteId)
            if (outcome.synopsis != null) {
                return@withContext persistSynopsis(manga.id, outcome.synopsis, SOURCE_MYANIMELIST)
            }
            outcome.error?.let { lastError = it }
        }

        val title = manga.title.trim()
        if (title.isNotEmpty()) {
            val muSearchOutcome = fetchMangaUpdatesBySearch(title)
            if (muSearchOutcome.synopsis != null) {
                return@withContext persistSynopsis(manga.id, muSearchOutcome.synopsis, SOURCE_MANGA_UPDATES)
            }
            muSearchOutcome.error?.let { lastError = it }

            val jikanSearchOutcome = fetchJikanBySearch(title)
            if (jikanSearchOutcome.synopsis != null) {
                return@withContext persistSynopsis(manga.id, jikanSearchOutcome.synopsis, SOURCE_MYANIMELIST)
            }
            jikanSearchOutcome.error?.let { lastError = it }
        }

        val error = lastError
        if (error != null) {
            SynopsisFetchResult.Error(error)
        } else {
            SynopsisFetchResult.NotFound
        }
    }

    private suspend fun persistSynopsis(
        mangaId: Long,
        synopsis: String,
        sourceName: String,
    ): SynopsisFetchResult {
        return try {
            val latest = mangaRepository.getMangaById(mangaId)
            val updated = mangaRepository.updateRemote(
                MangaRemoteUpdate(
                    id = latest.id,
                    title = null,
                    author = null,
                    artist = null,
                    description = synopsis,
                    genre = null,
                    status = latest.status,
                    thumbnailUrl = null,
                    updateStrategy = latest.updateStrategy,
                    memo = latest.memo,
                    initialized = latest.initialized,
                    coverLastModified = null,
                ),
            )
            if (updated) {
                SynopsisFetchResult.Updated(synopsis = synopsis, source = sourceName)
            } else {
                SynopsisFetchResult.Error("Could not save synopsis")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "MeowmiSynopsisFetcher failed saving synopsis for manga=$mangaId" }
            SynopsisFetchResult.Error(e.message ?: "Could not save synopsis")
        }
    }

    private fun fetchMangaUpdatesById(seriesId: Long): LookupOutcome {
        val request = Request.Builder()
            .url("$MANGAUPDATES_API_BASE/series/$seriesId")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        return executeRequest(request) { body ->
            parseMangaUpdatesSeriesSynopsis(body)
        }
    }

    private fun fetchMangaUpdatesBySearch(title: String): LookupOutcome {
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

        var inlineFallback: String? = null
        var matchedId: Long? = null
        val searchOutcome = executeRequest(request) { body ->
            val match = parseMangaUpdatesSearchBestMatch(body, title)
            if (match != null) {
                matchedId = match.seriesId
                val cleanedInline = match.description?.let(::cleanSynopsis)?.takeIf { it.isNotBlank() }
                if (cleanedInline != null && cleanedInline.length >= MIN_INLINE_DESCRIPTION_LENGTH) {
                    return@executeRequest cleanedInline
                }
                inlineFallback = cleanedInline
            }
            null
        }
        if (searchOutcome.synopsis != null) return searchOutcome

        val seriesId = matchedId
        if (seriesId != null) {
            val detailOutcome = fetchMangaUpdatesById(seriesId)
            if (detailOutcome.synopsis != null) return detailOutcome
            if (inlineFallback != null) return LookupOutcome(synopsis = inlineFallback)
            return detailOutcome
        }
        return if (inlineFallback != null) LookupOutcome(synopsis = inlineFallback) else searchOutcome
    }

    private fun fetchJikanById(malId: Long): LookupOutcome {
        val request = Request.Builder()
            .url("$JIKAN_API_BASE/manga/$malId")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        return executeRequest(request) { body ->
            parseJikanSeriesSynopsis(body)
        }
    }

    private fun fetchJikanBySearch(title: String): LookupOutcome {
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
        return executeRequest(request) { body ->
            parseJikanSearchBestSynopsis(body, title)
        }
    }

    private fun executeRequest(
        request: Request,
        parser: (String) -> String?,
    ): LookupOutcome {
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> {
                        val body = response.body.string()
                        LookupOutcome(synopsis = parser(body))
                    }
                    response.code == 404 -> LookupOutcome()
                    response.code == 429 -> LookupOutcome(error = "HTTP 429 rate limited")
                    response.code >= 500 -> LookupOutcome(error = "HTTP ${response.code}")
                    else -> LookupOutcome()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MeowmiSynopsisFetcher request failed: ${request.url}" }
            LookupOutcome(error = e.message ?: e.javaClass.simpleName)
        }
    }

    private data class LookupOutcome(
        val synopsis: String? = null,
        val error: String? = null,
    )

    internal data class MangaUpdatesMatch(
        val seriesId: Long,
        val description: String?,
    )

    companion object {
        const val PREFS_NAME = "meowmi_synopsis_prefs"
        const val KEY_AUTO_FETCH_SYNOPSIS = "auto_fetch_synopsis"
        private const val DEFAULT_AUTO_FETCH_SYNOPSIS = true

        private const val USER_AGENT = "TachiMeowmi-Android/1.0"
        private const val MANGAUPDATES_API_BASE = "https://api.mangaupdates.com/v1"
        private const val JIKAN_API_BASE = "https://api.jikan.moe/v4"
        private const val SEARCH_LIMIT = 5
        private const val REQUEST_TIMEOUT_SECONDS = 12L
        private const val MIN_INLINE_DESCRIPTION_LENGTH = 40

        private const val SOURCE_MANGA_UPDATES = "MangaUpdates"
        private const val SOURCE_MYANIMELIST = "MyAnimeList"

        private const val TOKEN_JACCARD_THRESHOLD = 0.80
        private const val LEVENSHTEIN_RATIO_THRESHOLD = 0.85

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val lenientJson = Json { ignoreUnknownKeys = true }

        private val DIACRITICS_REGEX = Regex("\\p{M}+")
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val HORIZONTAL_SPACE_REGEX = Regex("[ \\t\\u00A0]+")
        private val MULTI_NEWLINE_REGEX = Regex("\\n{3,}")

        private val BR_TAG_REGEX = Regex("<br\\s*/?>[ \\t]*\\n?", RegexOption.IGNORE_CASE)
        private val BLOCK_END_TAG_REGEX = Regex("</(?:p|div|li|blockquote|h[1-6])>", RegexOption.IGNORE_CASE)
        private val LI_START_TAG_REGEX = Regex("<li(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val HTML_ENTITY_REGEX = Regex("&(?:#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")

        private val MAL_REWRITE_REGEX = Regex(
            "(?:\\(\\s*|\\[\\s*)?written\\s+by\\s+mal\\s+rewrite(?:\\s*\\)|\\s*])?",
            RegexOption.IGNORE_CASE,
        )
        private val BBCODE_TAG_REGEX = Regex(
            "\\[/?(?:b|i|u|s|spoiler|quote|url|color|size|list|center|right|left|img|code)(?:=[^\\]]*)?]",
            RegexOption.IGNORE_CASE,
        )
        private val BBCODE_LIST_ITEM_REGEX = Regex("\\[\\*]")
        private val TRAILING_SOURCE_LINE_REGEX = Regex(
            "^(?:\\(|\\[)?source\\s*:\\s*.+(?:\\)|\\])?$",
            RegexOption.IGNORE_CASE,
        )

        private val NAMED_ENTITIES = mapOf(
            "amp" to "&",
            "lt" to "<",
            "gt" to ">",
            "quot" to "\"",
            "apos" to "'",
            "nbsp" to " ",
            "mdash" to "\u2014",
            "ndash" to "\u2013",
            "hellip" to "\u2026",
            "rsquo" to "\u2019",
            "lsquo" to "\u2018",
            "rdquo" to "\u201D",
            "ldquo" to "\u201C",
            "copy" to "\u00A9",
            "reg" to "\u00AE",
            "trade" to "\u2122",
        )

        internal fun shouldAutoFetch(
            manga: Manga,
            autoFetchEnabled: Boolean,
            attemptedIds: MutableSet<Long>,
        ): Boolean {
            if (!autoFetchEnabled || !manga.description.isNullOrBlank()) {
                return false
            }
            return attemptedIds.add(manga.id)
        }

        internal fun cleanSynopsis(raw: String): String {
            if (raw.isBlank()) return ""

            var text = raw
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .replace(BR_TAG_REGEX, "\n")
                .replace(BLOCK_END_TAG_REGEX, "\n\n")
                .replace(LI_START_TAG_REGEX, "\n- ")
                .replace(HTML_TAG_REGEX, "")

            text = decodeHtmlEntities(text)
                .replace(MAL_REWRITE_REGEX, "")
                .replace(BBCODE_TAG_REGEX, "")
                .replace(BBCODE_LIST_ITEM_REGEX, "\n- ")

            val lines = text.lines()
                .map { line ->
                    line.replace(HORIZONTAL_SPACE_REGEX, " ").trim()
                }
                .toMutableList()

            while (lines.isNotEmpty()) {
                val last = lines.last()
                if (last.isEmpty() || TRAILING_SOURCE_LINE_REGEX.matches(last)) {
                    lines.removeAt(lines.lastIndex)
                } else {
                    break
                }
            }

            return lines.joinToString("\n")
                .replace(MULTI_NEWLINE_REGEX, "\n\n")
                .trim()
        }

        private fun decodeHtmlEntities(input: String): String {
            if ('&' !in input) return input
            return HTML_ENTITY_REGEX.replace(input) { match ->
                val token = match.value
                val body = token.substring(1, token.length - 1)
                when {
                    body.startsWith("#x", ignoreCase = true) -> {
                        val codePoint = body.substring(2).toIntOrNull(16)
                        if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                            String(Character.toChars(codePoint))
                        } else {
                            token
                        }
                    }
                    body.startsWith("#") -> {
                        val codePoint = body.substring(1).toIntOrNull(10)
                        if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                            String(Character.toChars(codePoint))
                        } else {
                            token
                        }
                    }
                    else -> NAMED_ENTITIES[body.lowercase(Locale.ROOT)] ?: token
                }
            }
        }

        internal fun normalizeTitle(raw: String): String {
            val replaced = raw
                .lowercase(Locale.ROOT)
                .replace("\u00D7", " x ")
                .replace("'", "")
                .replace("\u2019", "")
                .replace("\u2018", "")
            val decomposed = Normalizer.normalize(replaced, Normalizer.Form.NFD)
                .replace(DIACRITICS_REGEX, "")
            return decomposed
                .replace(NON_ALNUM_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }

        internal fun isTitleMatch(queryTitle: String, candidateTitle: String): Boolean {
            return titleMatchScore(queryTitle, candidateTitle) >= TOKEN_JACCARD_THRESHOLD
        }

        internal fun titleMatchScore(queryTitle: String, candidateTitle: String): Double {
            val normQuery = normalizeTitle(queryTitle)
            val normCandidate = normalizeTitle(candidateTitle)
            if (normQuery.isEmpty() || normCandidate.isEmpty()) return 0.0
            if (normQuery == normCandidate) return 1.0
            if (normQuery.length < 3 || normCandidate.length < 3) return 0.0

            val queryTokens = normQuery.split(' ').filter { it.isNotEmpty() }.toSet()
            val candidateTokens = normCandidate.split(' ').filter { it.isNotEmpty() }.toSet()
            val intersectionSize = queryTokens.intersect(candidateTokens).size
            val unionSize = queryTokens.union(candidateTokens).size
            val jaccard = if (unionSize > 0) intersectionSize.toDouble() / unionSize.toDouble() else 0.0

            val maxLen = maxOf(normQuery.length, normCandidate.length)
            val distance = levenshteinDistance(normQuery, normCandidate)
            val levRatio = 1.0 - (distance.toDouble() / maxLen.toDouble())

            return when {
                jaccard >= TOKEN_JACCARD_THRESHOLD -> maxOf(jaccard, levRatio)
                levRatio >= LEVENSHTEIN_RATIO_THRESHOLD -> levRatio
                else -> 0.0
            }
        }

        private fun levenshteinDistance(a: String, b: String): Int {
            val short = if (a.length <= b.length) a else b
            val long = if (a.length <= b.length) b else a
            var prev = IntArray(short.length + 1) { it }
            var curr = IntArray(short.length + 1)
            for (i in 1..long.length) {
                curr[0] = i
                for (j in 1..short.length) {
                    val cost = if (long[i - 1] == short[j - 1]) 0 else 1
                    curr[j] = minOf(
                        curr[j - 1] + 1,
                        prev[j] + 1,
                        prev[j - 1] + cost,
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[short.length]
        }

        internal fun parseMangaUpdatesSeriesSynopsis(jsonText: String): String? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val raw = (root["description"] as? JsonPrimitive)?.contentOrNull ?: return null
                cleanSynopsis(raw).takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseMangaUpdatesSearchBestId(jsonText: String, queryTitle: String): Long? {
            return parseMangaUpdatesSearchBestMatch(jsonText, queryTitle)?.seriesId
        }

        internal fun parseMangaUpdatesSearchBestMatch(
            jsonText: String,
            queryTitle: String,
        ): MangaUpdatesMatch? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val results = root["results"] as? JsonArray ?: return null
                var bestScore = 0.0
                var bestMatch: MangaUpdatesMatch? = null

                for (element in results) {
                    val entry = element as? JsonObject ?: continue
                    val record = (entry["record"] as? JsonObject) ?: continue
                    val seriesId = (record["series_id"] as? JsonPrimitive)?.longOrNull ?: continue
                    val title = (record["title"] as? JsonPrimitive)?.contentOrNull ?: continue
                    val score = titleMatchScore(queryTitle, title)
                    if (score >= TOKEN_JACCARD_THRESHOLD && score > bestScore) {
                        bestScore = score
                        bestMatch = MangaUpdatesMatch(
                            seriesId = seriesId,
                            description = (record["description"] as? JsonPrimitive)?.contentOrNull,
                        )
                    }
                }
                bestMatch
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseJikanSeriesSynopsis(jsonText: String): String? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val data = root["data"] as? JsonObject ?: return null
                val raw = (data["synopsis"] as? JsonPrimitive)?.contentOrNull ?: return null
                cleanSynopsis(raw).takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseJikanSearchBestSynopsis(jsonText: String, queryTitle: String): String? {
            return try {
                val root = lenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
                val data = root["data"] as? JsonArray ?: return null
                var bestScore = 0.0
                var bestSynopsis: String? = null

                for (element in data) {
                    val item = element as? JsonObject ?: continue
                    val rawSynopsis = (item["synopsis"] as? JsonPrimitive)?.contentOrNull ?: continue
                    val cleaned = cleanSynopsis(rawSynopsis).takeIf { it.isNotBlank() } ?: continue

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

                    val itemScore = candidateTitles.maxOfOrNull { titleMatchScore(queryTitle, it) } ?: 0.0
                    if (itemScore >= TOKEN_JACCARD_THRESHOLD && itemScore > bestScore) {
                        bestScore = itemScore
                        bestSynopsis = cleaned
                    }
                }
                bestSynopsis
            } catch (_: Exception) {
                null
            }
        }
    }
}
