package app.tachimeowmi.ui.home

import android.content.Context
import androidx.core.content.edit
import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.data.MeowmiReviewScoreFetcher
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.library.LibraryItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.core.metro.AppCoroutineScope
import mihon.domain.library.model.search.AndNode
import mihon.domain.library.model.search.ComparisonField
import mihon.domain.library.model.search.GeneralQueryNode
import mihon.domain.library.model.search.LibrarySearchLexer
import mihon.domain.library.model.search.LibrarySearchLexer.Token
import mihon.domain.library.model.search.LibrarySearchParser
import mihon.domain.library.model.search.MangaField
import mihon.domain.library.model.search.NotNode
import mihon.domain.library.model.search.OrNode
import mihon.domain.library.model.search.QueryNode
import mihon.feature.library.matches
import tachiyomi.core.common.util.lang.compareToWithCollator
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@Serializable
enum class SmartShelfSort {
    LIBRARY_DEFAULT,
    LAST_UPDATED,
    LAST_READ,
    REVIEW_AVG,
    REVIEW_ANILIST,
    REVIEW_MAL,
    REVIEW_MANGA_UPDATES,
    REVIEW_MANGADEX,
    ALPHABETICAL,
    UNREAD_COUNT,
    DATE_ADDED,
    TOTAL_CHAPTERS,
    DOWNLOADED,
    ;

    val defaultAscending: Boolean
        get() = this == ALPHABETICAL

    val isReviewSort: Boolean
        get() = this == REVIEW_AVG ||
            this == REVIEW_ANILIST ||
            this == REVIEW_MAL ||
            this == REVIEW_MANGA_UPDATES ||
            this == REVIEW_MANGADEX

    companion object {
        val PC_PARITY_ORDER: List<SmartShelfSort> = listOf(
            LAST_UPDATED,
            LAST_READ,
            REVIEW_AVG,
            REVIEW_ANILIST,
            REVIEW_MAL,
            REVIEW_MANGA_UPDATES,
            REVIEW_MANGADEX,
            ALPHABETICAL,
            UNREAD_COUNT,
            DATE_ADDED,
            TOTAL_CHAPTERS,
            DOWNLOADED,
        )
    }
}

@Serializable
data class SmartShelf(
    val name: String,
    val query: String,
    val automatic: Boolean = false,
    val sort: SmartShelfSort = SmartShelfSort.LIBRARY_DEFAULT,
    val sortAscending: Boolean = false,
)

@Serializable
data class SmartShelfSettings(
    val saved: List<SmartShelf> = emptyList(),
    val autoOrganize: Boolean = false,
) {
    fun replace(original: SmartShelf?, shelf: SmartShelf?): SmartShelfSettings {
        val others = saved.filterNot { it == original }
        if (shelf == null) return copy(saved = others)
        val clean = SmartShelf(
            name = shelf.name.trim(),
            query = shelf.query.trim(),
            automatic = false,
            sort = shelf.sort,
            sortAscending = shelf.sortAscending,
        )
        if (clean.name.isBlank() || clean.query.isBlank() || shelf.automatic ||
            others.any { it.name.equals(clean.name, ignoreCase = true) }
        ) {
            return this
        }
        return copy(saved = (others + clean).sortedBy { it.name.lowercase() })
    }
}

// A separate file, not the synced preferences or a physical category. Only definitions are stored.
@Inject
@SingleIn(AppScope::class)
class SmartShelfPreferences(context: Context, @AppCoroutineScope scope: CoroutineScope) {
    private val lock = Any()
    private var pendingSave: SmartShelfSettings? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val settings = MutableStateFlow<SmartShelfSettings?>(null)
    val state = settings.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            val prefs = context.applicationContext.getSharedPreferences("meowmi_smart_shelves", Context.MODE_PRIVATE)
            val stored = prefs.getString("settings", null)
            val loaded = stored?.let {
                runCatching { json.decodeFromString<SmartShelfSettings>(it) }.getOrNull()
            } ?: SmartShelfSettings()
            val initial = synchronized(lock) {
                pendingSave ?: loaded
            }
            settings.value = initial
            settings.filterNotNull().collect { value ->
                prefs.edit { putString("settings", json.encodeToString(SmartShelfSettings.serializer(), value)) }
            }
        }
    }

    fun save(value: SmartShelfSettings) {
        synchronized(lock) {
            pendingSave = value
            settings.value = value
        }
    }
}

internal val LibraryItem.progressKey: String
    get() = when {
        !libraryManga.hasStarted && libraryManga.lastRead == null -> "planned"
        unreadCount > 0 -> "reading"
        libraryManga.manga.status.toInt() == SManga.COMPLETED -> "completed"
        else -> "caughtup"
    }

internal fun sortSmartShelfItems(
    items: List<LibraryItem>,
    sort: SmartShelfSort,
    ascending: Boolean,
    scoresByMangaId: Map<Long, MangaReviewScores>,
): List<LibraryItem> {
    if (items.size <= 1) return items
    val titleTieBreaker: (LibraryItem, LibraryItem) -> Int = { a, b ->
        val byTitle = a.libraryManga.manga.title.compareToWithCollator(b.libraryManga.manga.title)
        if (byTitle != 0) byTitle else a.id.compareTo(b.id)
    }

    fun compareNullableDouble(a: Double?, b: Double?): Int {
        if (a == null && b == null) return 0
        if (a == null) return 1
        if (b == null) return -1
        return if (ascending) a.compareTo(b) else b.compareTo(a)
    }

    fun compareNullableLong(a: Long?, b: Long?): Int {
        if (a == null && b == null) return 0
        if (a == null) return 1
        if (b == null) return -1
        return if (ascending) a.compareTo(b) else b.compareTo(a)
    }

    val comparator = Comparator<LibraryItem> { a, b ->
        val primary = when (sort) {
            SmartShelfSort.LIBRARY_DEFAULT,
            SmartShelfSort.ALPHABETICAL,
            -> {
                val cmp = a.libraryManga.manga.title.compareToWithCollator(b.libraryManga.manga.title)
                if (sort == SmartShelfSort.ALPHABETICAL && !ascending) -cmp else cmp
            }
            SmartShelfSort.LAST_UPDATED -> compareNullableLong(
                a.libraryManga.latestUpload?.toEpochMilliseconds()?.takeIf { it > 0L }
                    ?: a.libraryManga.manga.lastUpdate?.toEpochMilliseconds()?.takeIf { it > 0L },
                b.libraryManga.latestUpload?.toEpochMilliseconds()?.takeIf { it > 0L }
                    ?: b.libraryManga.manga.lastUpdate?.toEpochMilliseconds()?.takeIf { it > 0L },
            )
            SmartShelfSort.REVIEW_AVG,
            SmartShelfSort.REVIEW_ANILIST,
            SmartShelfSort.REVIEW_MAL,
            SmartShelfSort.REVIEW_MANGA_UPDATES,
            SmartShelfSort.REVIEW_MANGADEX,
            -> compareNullableDouble(
                MeowmiReviewScoreFetcher.sortScoreFor(scoresByMangaId[a.id], sort),
                MeowmiReviewScoreFetcher.sortScoreFor(scoresByMangaId[b.id], sort),
            )
            SmartShelfSort.LAST_READ -> compareNullableLong(
                a.libraryManga.lastRead?.toEpochMilliseconds()?.takeIf { it > 0L },
                b.libraryManga.lastRead?.toEpochMilliseconds()?.takeIf { it > 0L },
            )
            SmartShelfSort.DATE_ADDED -> compareNullableLong(
                a.libraryManga.manga.favoriteAt?.toEpochMilliseconds()?.takeIf { it > 0L },
                b.libraryManga.manga.favoriteAt?.toEpochMilliseconds()?.takeIf { it > 0L },
            )
            SmartShelfSort.UNREAD_COUNT -> {
                if (ascending) a.unreadCount.compareTo(b.unreadCount) else b.unreadCount.compareTo(a.unreadCount)
            }
            SmartShelfSort.TOTAL_CHAPTERS -> {
                val totalA = a.libraryManga.totalChapters
                val totalB = b.libraryManga.totalChapters
                if (ascending) totalA.compareTo(totalB) else totalB.compareTo(totalA)
            }
            SmartShelfSort.DOWNLOADED -> {
                val dlA = a.downloadCount.takeIf { it > 0 } ?: if (a.isLocal) 1 else 0
                val dlB = b.downloadCount.takeIf { it > 0 } ?: if (b.isLocal) 1 else 0
                if (ascending) dlA.compareTo(dlB) else dlB.compareTo(dlA)
            }
        }
        if (primary != 0) primary else titleTieBreaker(a, b)
    }

    return items.sortedWith(comparator)
}

private typealias ShelfPredicate = (LibraryItem) -> Boolean

private val localSyntax = Regex("""(?:^|[\s,(])(?:-\S|["']|\|\||&&|([a-zA-Z_][a-zA-Z_0-9]*)[:<>=])""")
private val shelfFields = setOf("progress", "status", "downloaded", "bookmarked", "added")

/** Never offer local rules (even unfinished expressions) to extension search. */
internal fun globalLibraryQuery(query: String?): String? {
    if (query.isNullOrBlank()) return null
    val structured = localSyntax.findAll(query).any { match ->
        val field = match.groupValues[1].lowercase()
        field.isEmpty() || field in shelfFields ||
            MangaField.fromString(field) != null || ComparisonField.fromString(field) != null
    }
    return query.takeUnless { structured }
}

/**
 * Keep Mihon's lexer, grouping, boolean operators and normal field matching. Mark only actual
 * field tokens, so a quoted literal like "status:completed" stays a plain text search.
 */
internal fun smartShelfPredicate(query: String, now: Instant = Clock.System.now()): ShelfPredicate {
    if (':' !in query || '\u0000' in query) return QueryNode.from(query)::matches
    val rules = mutableMapOf<String, ShelfPredicate>()
    val tokens = LibrarySearchLexer.tokenize(query).map { token ->
        if (token !is Token.Field) return@map token
        val field = token.field.lowercase()
        val value = token.value.lowercase()
        if (field == "unread") {
            val match = unreadRule.matchEntire(value) ?: return@map token
            return@map Token.CompField(field, match.groupValues[1].ifEmpty { "=" }, match.groupValues[2])
        }
        val rule = extraRule(field, value, now) ?: return@map token
        val marker = "\u0000${rules.size}"
        rules[marker] = rule
        Token.General(marker)
    }
    val root = LibrarySearchParser(tokens).parse()
    if (rules.isEmpty()) return root::matches

    fun QueryNode.test(item: LibraryItem): Boolean = when (this) {
        is AndNode -> children.all { it.test(item) }
        is OrNode -> children.any { it.test(item) }
        is NotNode -> !child.test(item)
        is GeneralQueryNode -> rules[value]?.let { it(item) != negated } ?: matches(item)
        else -> matches(item)
    }
    return { root.test(it) }
}

private val unreadRule = Regex("""(>=|<=|>|<|=)?(\d+)""")

private fun extraRule(field: String, value: String, now: Instant): ShelfPredicate? {
    when (field) {
        "status" -> {
            val status = when (value) {
                "completed" -> SManga.COMPLETED
                "ongoing" -> SManga.ONGOING
                "hiatus", "on_hiatus" -> SManga.ON_HIATUS
                "cancelled" -> SManga.CANCELLED
                "publishing_finished" -> SManga.PUBLISHING_FINISHED
                "licensed" -> SManga.LICENSED
                "unknown" -> SManga.UNKNOWN
                else -> return null
            }
            return { item -> item.libraryManga.manga.status.toInt() == status }
        }
        "progress" -> return { item -> item.progressKey == value }
        "downloaded", "bookmarked" -> {
            val expected = value.toBooleanStrictOrNull() ?: return null
            return { item ->
                val actual = if (field == "downloaded") {
                    item.isLocal || item.downloadCount > 0
                } else {
                    item.libraryManga.hasBookmarks
                }
                actual == expected
            }
        }
        "added" -> {
            if (!value.endsWith('d')) return null
            val days = value.dropLast(1).toIntOrNull()?.takeIf { it > 0 } ?: return null
            val start = now - days.days
            return { item ->
                item.libraryManga.manga.favoriteAt?.let { it.toEpochMilliseconds() > 0 && it in start..now } == true
            }
        }
        else -> return null
    }
}
