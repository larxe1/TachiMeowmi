package app.tachimeowmi.ui.discover

import android.content.Context
import android.util.AtomicFile
import app.tachimeowmi.data.MeowmiMultiSourceRepository
import app.tachimeowmi.data.MeowmiShelfRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.source.interactor.GetEnabledSources
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mihon.domain.manga.model.toDomainManga
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit

internal data class CatalogScope(
    val sources: Map<Long, Source>,
    val library: DiscoveryLibrary,
    val incognito: Boolean,
    val seed: Manga?,
)

internal data class FeedPage(val items: List<Match>, val unavailable: Int, val partialDetails: Boolean)

internal data class Relation(
    val title: String,
    val type: String,
    val animeId: Int?,
    val localId: Long?,
)

// A linked source can disappear before the work index catches up. Never discard the entire scope for it.
internal suspend fun lookupEdition(id: Long, lookup: suspend (Long) -> Manga): Manga? = try {
    lookup(id)
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    null
}

@Inject
@SingleIn(AppScope::class)
class DiscoverCatalog(
    private val context: Context,
    private val base: BasePreferences,
    private val preferences: SourcePreferences,
    private val enabled: GetEnabledSources,
    private val extensions: ExtensionManager,
    private val shelves: MeowmiShelfRepository,
    private val multiSource: MeowmiMultiSourceRepository,
    private val repository: MangaRepository,
    private val categories: GetCategories,
    private val networkToLocal: NetworkToLocalManga,
    private val network: NetworkHelper,
) {
    // Kept out of app preferences, Drive sync and Android Auto Backup.
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "discover.json")) }
    private val changes = MutableStateFlow<DiscoverSettings?>(null)
    private val fileLock = Mutex()
    private val permits = Semaphore(3)
    private val publicClient by lazy {
        network.client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    internal suspend fun settings(): Flow<DiscoverSettings> {
        fileLock.withLock {
            if (changes.value == null) {
                changes.value = try {
                    Json.decodeFromString<DiscoverSettings>(file.readFully().decodeToString())
                } catch (_: FileNotFoundException) {
                    DiscoverSettings()
                }
            }
        }
        return changes.filterNotNull()
    }

    internal suspend fun update(transform: (DiscoverSettings) -> DiscoverSettings) = fileLock.withLock {
        val next = transform(checkNotNull(changes.value))
        val bytes = Json.encodeToString(DiscoverSettings.serializer(), next).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        changes.value = next
    }

    private val sources = combine(
        enabled.subscribe(),
        extensions.loadedExtensionsFlow,
        preferences.incognitoExtensions.changes(),
        preferences.enabledContentWarnings.changes(),
        preferences.pinnedSources.changes(),
    ) { enabledSources, installed, privatePackages, warnings, pinned ->
        val available = enabledSources.mapTo(hashSetOf()) { it.id }
        installed.flatMap { extension ->
            extension.sources.filter {
                eligibleSource(
                    enabled = it.id in available,
                    language = it.lang,
                    incognito = extension.pkgName in privatePackages,
                    warning = extension.contentWarning,
                    allowed = warnings,
                )
            }
        }
            .sortedWith(compareBy({ it.id.toString() !in pinned }, { it.name.lowercase() }))
            .associateBy { it.id }
    }.distinctUntilChanged()

    internal fun scope(seedId: Long?): Flow<CatalogScope> = combine(
        sources,
        repository.getLibraryMangaAsFlow().distinctUntilChanged(),
        shelves.hiddenCategoryIdsFlow,
        multiSource.worksFlow,
        base.incognitoMode.changes(),
    ) { sources, rows, hidden, works, incognito ->
        val known = rows.mapTo(hashSetOf()) { it.id }
        val aliases = works.values.flatMap { work -> work.sources.map { it.mangaId } + work.primaryMangaId }
            .distinct().filterNot { it in known }.mapNotNull { lookupEdition(it, repository::getMangaById) }
        val library = DiscoveryLibrary(rows, hidden, sources.keys, works.values, aliases)
        val seed = seedId?.takeUnless { incognito || categories.await(it).any { category -> category.id in hidden } }
            ?.let { lookupEdition(it, repository::getMangaById) }?.takeIf(library::allows)
        CatalogScope(sources, library, incognito, seed)
    }

    internal suspend fun open(manga: Manga): Long {
        val current = scope(null).first()
        check(!current.incognito && current.library.allows(manga))
        val item = if (manga.id > 0) repository.getMangaById(manga.id) else networkToLocal(manga)
        check(current.library.allows(item))
        check(categories.await(item.id).none { it.id in shelves.hiddenCategoryIds() })
        return item.id
    }

    private suspend fun <T> bounded(block: suspend () -> T): T? = permits.withPermit {
        try {
            withTimeout(12_000) { block() }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    internal suspend fun load(scope: CatalogScope, request: DiscoveryRequest): FeedPage = coroutineScope {
        val library = scope.library
        val personal = request.feed == Feed.PERSONAL
        val profile = scope.seed?.let { listOf(it) } ?: library.visible
        val hideOwned = personal || preferences.hideInLibraryItems.get()
        check(!scope.incognito && !base.incognitoMode.get() && request.sources.size in 1..MAX_SOURCES)
        if (request.feed == Feed.SEARCH) check(library.allowsTitle(request.query))
        if (personal && profile.none { !it.author.isNullOrBlank() || !it.genre.isNullOrEmpty() }) {
            return@coroutineScope FeedPage(emptyList(), 0, false)
        }
        val pages: List<List<Manga>?> = request.sources.map { id ->
            async {
                val source = scope.sources[id] ?: return@async null
                bounded<List<Manga>?> {
                    check(!base.incognitoMode.get() && id.toString() !in preferences.disabledSources.get())
                    if (request.feed == Feed.LATEST && !source.supportsLatest) return@bounded null
                    val page = when (request.feed) {
                        Feed.LATEST -> source.getLatestUpdates(1)
                        Feed.POPULAR, Feed.PERSONAL -> source.getPopularManga(1)
                        Feed.SEARCH -> source.getSearchManga(1, request.query, source.getFilterList())
                    }
                    page.mangas.take(36).map { it.toDomainManga(id) }
                        .filter { library.allows(it) && (!hideOwned || !library.owns(it)) }
                }
            }
        }.awaitAll()
        val candidates = interleave(pages.filterNotNull())
        val unavailable = pages.count { it == null }
        if (!personal) {
            val unique = candidates.distinctBy { titleKey(it.title) }
            return@coroutineScope FeedPage(unique.map { Match(it) }, unavailable, false)
        }

        // Many list endpoints return only a cover and title. Enrich a small, interleaved sample on demand.
        val sparse = candidates.filter { it.author.isNullOrBlank() && it.genre.isNullOrEmpty() }.take(8)
        val details = sparse.map { candidate ->
            async {
                bounded {
                    val source = scope.sources.getValue(candidate.source)
                    val info = source.getMangaUpdate(candidate.toSManga(), emptyList(), true, false).manga
                    candidate.copy(author = info.author, genre = info.getGenres())
                }
            }
        }.awaitAll()
        val seedKey = scope.seed?.let { titleKey(it.title) }
        val matches = rankMatches(profile, candidates + details.filterNotNull()) {
            !library.allows(it) || library.owns(it) || titleKey(it.title) == seedKey
        }
        FeedPage(matches, unavailable, details.any { it == null })
    }

    internal suspend fun relations(seedId: Long): List<Relation> {
        // Re-read visibility at consent time, even when the Vault is currently open.
        val current = scope(seedId).first()
        val seed = checkNotNull(current.seed)
        check(!current.incognito && !base.incognitoMode.get())
        val body = buildJsonObject {
            put("query", RELATIONS_QUERY)
            put("variables", buildJsonObject { put("title", seed.title) })
        }
        val request = Request.Builder().url("https://graphql.anilist.co")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return publicClient.newCall(request).awaitSuccess().use {
            parseRelations(it.body.string(), seed.title, current.library)
        }
    }
}

private const val RELATIONS_QUERY = """
    query Discover(${'$'}title: String!) {
      Page(page: 1, perPage: 4) {
        media(search: ${'$'}title, type: MANGA, isAdult: false, sort: SEARCH_MATCH) {
          ...Identity
          relations { edges { relationType(version: 3) node { ...Identity } } }
          recommendations(sort: RATING_DESC, perPage: 10) { nodes { mediaRecommendation { ...Identity } } }
        }
      }
    }
    fragment Identity on Media { id type isAdult title { english romaji native } synonyms }
"""

internal fun parseRelations(raw: String, title: String, library: DiscoveryLibrary): List<Relation> {
    fun JsonObject.names(): List<String> {
        val titles = this["title"] as? JsonObject ?: return emptyList()
        val synonyms = this["synonyms"] as? JsonArray
        return (listOf(titles["english"], titles["romaji"], titles["native"]) + synonyms.orEmpty())
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
    }
    fun JsonObject.safe() = (this["isAdult"] as? JsonPrimitive)?.booleanOrNull == false
    fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    val root = Json.parseToJsonElement(raw).jsonObject
    val data = root["data"] as? JsonObject ?: error("Missing data")
    check((root["errors"] as? JsonArray).isNullOrEmpty())
    val page = data["Page"] as? JsonObject ?: error("Missing page")
    val candidates = page["media"] as? JsonArray ?: error("Missing media")
    val key = titleKey(title)
    val media = candidates.filterIsInstance<JsonObject>().singleOrNull { candidate ->
        candidate.safe() && candidate.text("type") == "MANGA" && candidate.names().any { titleKey(it) == key }
    } ?: return emptyList()
    if (!media.names().all(library::allowsTitle)) return emptyList()

    val found = mutableListOf<Relation>()
    fun append(node: JsonObject, kind: String) {
        val aliases = node.names()
        if (!node.safe() || aliases.isEmpty() || !aliases.all(library::allowsTitle)) return
        val id = (node["id"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return
        if (id.toString() == media.text("id")) return
        val anime = node.text("type") == "ANIME"
        if (!anime && node.text("type") != "MANGA") return
        val local = aliases.firstNotNullOfOrNull { library.byTitle[titleKey(it)] }
        if (kind == "RECOMMENDATION" && (anime || aliases.any(library::ownsTitle))) return
        found += Relation(aliases.first(), kind, id.takeIf { anime }, local?.id?.takeUnless { anime })
    }
    val edges = (media["relations"] as? JsonObject)?.get("edges") as? JsonArray
    for (edge in edges.orEmpty().filterIsInstance<JsonObject>()) {
        append(edge["node"] as? JsonObject ?: continue, edge.text("relationType") ?: "OTHER")
    }
    val nodes = (media["recommendations"] as? JsonObject)?.get("nodes") as? JsonArray
    for (node in nodes.orEmpty().filterIsInstance<JsonObject>()) {
        append(node["mediaRecommendation"] as? JsonObject ?: continue, "RECOMMENDATION")
    }
    return found.distinctBy { titleKey(it.title) to (it.animeId != null) }
}
