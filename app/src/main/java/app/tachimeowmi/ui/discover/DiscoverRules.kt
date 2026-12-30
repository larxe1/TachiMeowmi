package app.tachimeowmi.ui.discover

import app.tachimeowmi.data.UnifiedWork
import kotlinx.serialization.Serializable
import mihon.domain.extension.model.ContentWarning
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga
import java.text.Normalizer

internal const val MAX_SOURCES = 8

@Serializable
internal data class SavedSearch(val name: String, val query: String, val sources: Set<Long>)

@Serializable
internal data class DiscoverSettings(
    val selected: Set<Long>? = null,
    val searches: List<SavedSearch> = emptyList(),
) {
    fun selection(available: Set<Long>): Set<Long> =
        (selected?.intersect(available) ?: available.take(3)).take(MAX_SOURCES).toSet()

    fun replace(original: SavedSearch?, next: SavedSearch?): DiscoverSettings {
        val remaining = searches.filterNot { it == original }
        if (next == null) return copy(searches = remaining)
        require(next.name.isNotBlank() && next.query.isNotBlank() && next.sources.size in 1..MAX_SOURCES)
        require(remaining.none { it.name.equals(next.name, ignoreCase = true) })
        return copy(searches = listOf(next) + remaining)
    }
}

internal enum class Feed { LATEST, POPULAR, PERSONAL, SEARCH }

internal data class DiscoveryRequest(
    val feed: Feed,
    val sources: Set<Long>,
    val query: String = "",
)

internal data class Match(val manga: Manga, val reason: String = "", val score: Int = 0)

internal fun titleKey(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKD).lowercase().filter(Char::isLetterOrDigit)

internal fun eligibleSource(
    enabled: Boolean,
    language: String,
    incognito: Boolean,
    warning: ContentWarning,
    allowed: Set<ContentWarning>,
): Boolean = enabled && !incognito && (language == "en" || language == "all") &&
    warning == ContentWarning.SAFE && warning in allowed

private val adultTag = Regex("""(?i)\b(adult|hentai|erotica|pornographic|nsfw|smut|explicit|18\+)(?!\w)""")
private val explicitTitle = Regex("""(?i)\b(hentai|nsfw|18\+)(?!\w)""")

internal fun Manga.suitable(): Boolean =
    titleKey(title).isNotEmpty() && !explicitTitle.containsMatchIn(title) &&
        genre.orEmpty().none(adultTag::containsMatchIn)

/** A private edition also blocks its aliases, other linked editions and matches from unrelated sources. */
internal class DiscoveryLibrary(
    rows: List<LibraryManga>,
    hiddenCategories: Set<Long>,
    private val eligibleSources: Set<Long>,
    works: Collection<UnifiedWork>,
    aliases: List<Manga>,
) {
    private val library = rows.map { it.manga }
    private val editions = (library + aliases).distinctBy { it.id }
    private val blockedIds = buildSet {
        val resolved = editions.mapTo(hashSetOf()) { it.id }
        addAll(rows.filter { it.categories.any(hiddenCategories::contains) }.map { it.id })
        addAll(editions.filterNot { it.source in eligibleSources && it.suitable() }.map { it.id })
        for (work in works) {
            val privateLink = work.sources.any {
                it.mangaId !in resolved || it.mangaId in this || it.sourceId !in eligibleSources
            }
            if (work.primaryMangaId !in resolved || work.primaryMangaId in this || privateLink) {
                add(work.primaryMangaId)
                addAll(work.sources.map { it.mangaId })
            }
        }
    }
    private val blocked = editions.filter { it.id in blockedIds }.mapTo(hashSetOf()) { titleKey(it.title) }
    private val blockedUrls = editions.filter { it.id in blockedIds }.mapTo(hashSetOf()) { it.source to it.url }
    private val owned = editions.mapTo(hashSetOf()) { titleKey(it.title) }
    private val ownedUrls = editions.mapTo(hashSetOf()) { it.source to it.url }
    val visible = library.filter(::allows).distinctBy { titleKey(it.title) }
    val byTitle = visible.associateBy { titleKey(it.title) }

    fun allowsTitle(title: String): Boolean =
        !explicitTitle.containsMatchIn(title) && titleKey(title).let { it.isNotEmpty() && it !in blocked }

    fun allows(manga: Manga): Boolean = manga.source in eligibleSources && manga.id !in blockedIds &&
        (manga.source to manga.url) !in blockedUrls && manga.suitable() && allowsTitle(manga.title)

    fun ownsTitle(title: String): Boolean = titleKey(title) in owned

    fun owns(manga: Manga): Boolean = ownsTitle(manga.title) || (manga.source to manga.url) in ownedUrls
}

/** Only positive metadata matches count. A popular but unrelated title must never look personalized. */
internal fun rankMatches(
    profile: List<Manga>,
    candidates: List<Manga>,
    exclude: (Manga) -> Boolean,
): List<Match> {
    val genres = profile.flatMap { it.genre.orEmpty() }.map(::titleKey).groupingBy { it }.eachCount()
    val authors = profile.mapNotNull { it.author }.map(::titleKey).filterNot {
        it.isBlank() || it == "unknown"
    }.toSet()
    return candidates.asSequence()
        .filterNot(exclude)
        .filter { it.suitable() }
        .mapNotNull { manga ->
            val author = manga.author?.takeIf { titleKey(it) in authors }
            val shared = manga.genre.orEmpty().distinctBy(::titleKey)
                .filter { it.isNotBlank() && titleKey(it) in genres }
                .sortedByDescending { genres[titleKey(it)] }
            val reason = author ?: shared.firstOrNull() ?: return@mapNotNull null
            val score = shared.sumOf { genres.getValue(titleKey(it)).coerceAtMost(4) } +
                if (author != null) 12 else 0
            Match(manga, reason, score)
        }
        .sortedByDescending { it.score }
        .distinctBy { titleKey(it.manga.title) }
        .toList()
}

internal fun <T> interleave(pages: List<List<T>>): List<T> = buildList {
    repeat(pages.maxOfOrNull { it.size } ?: 0) { index ->
        for (page in pages) if (index < page.size) add(page[index])
    }
}
