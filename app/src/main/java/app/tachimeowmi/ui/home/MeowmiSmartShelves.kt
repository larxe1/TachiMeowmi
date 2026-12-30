package app.tachimeowmi.ui.home

import android.content.Context
import androidx.core.content.edit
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@Serializable
data class SmartShelf(val name: String, val query: String, val automatic: Boolean = false)

@Serializable
data class SmartShelfSettings(
    val saved: List<SmartShelf> = emptyList(),
    val autoOrganize: Boolean = false,
) {
    fun replace(original: SmartShelf?, shelf: SmartShelf?): SmartShelfSettings {
        val others = saved.filterNot { it == original }
        if (shelf == null) return copy(saved = others)
        val clean = SmartShelf(shelf.name.trim(), shelf.query.trim())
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
    private val settings = MutableStateFlow<SmartShelfSettings?>(null)
    val state = settings.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            val prefs = context.applicationContext.getSharedPreferences("meowmi_smart_shelves", Context.MODE_PRIVATE)
            val stored = prefs.getString("settings", null)
            settings.value = stored?.let {
                runCatching { Json.decodeFromString<SmartShelfSettings>(it) }.getOrNull()
            } ?: SmartShelfSettings()
            settings.filterNotNull().collect { value ->
                prefs.edit { putString("settings", Json.encodeToString(SmartShelfSettings.serializer(), value)) }
            }
        }
    }

    fun save(value: SmartShelfSettings) {
        if (settings.value != null) settings.value = value
    }
}

internal val LibraryItem.progressKey: String
    get() = when {
        !libraryManga.hasStarted && libraryManga.lastRead == null -> "planned"
        unreadCount > 0 -> "reading"
        libraryManga.manga.status.toInt() == SManga.COMPLETED -> "completed"
        else -> "caughtup"
    }

private typealias ShelfPredicate = (LibraryItem) -> Boolean

private val localSyntax = Regex("""(?:^|[\s,(])(?:-\S|["']|\|\||&&|([a-zA-Z_][a-zA-Z_0-9]*)[:<>=])""")
private val shelfFields = setOf("progress", "status", "downloaded", "bookmarked")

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
