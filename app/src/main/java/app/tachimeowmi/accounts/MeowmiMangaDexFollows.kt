package app.tachimeowmi.accounts

import java.net.URI
import java.net.URISyntaxException

/**
 * Rules for the MangaDex Follows screen. Pure logic only: nothing here talks to the network, reads a
 * token or touches the library, so every rule can be tested with made-up data.
 *
 * The screen is read-only toward MangaDex. It lists what the signed-in account follows or has a
 * reading status for, and the user picks which titles to copy into a shelf. Nothing is preselected.
 * Mirrors desktop-webui/js/mangadex-follows.js on the PC.
 */
object MeowmiMangaDexFollows {

    const val API_HOST = "api.mangadex.org"
    const val AUTH_HOST = "auth.mangadex.org"

    /** MangaDex accepts at most this many titles per request. */
    const val PAGE_SIZE = 100

    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val COVER_FILE = Regex("^[A-Za-z0-9._-]+$")
    private val AUTH_HOSTS = setOf(API_HOST, AUTH_HOST)

    /** The six reading statuses MangaDex documents. Anything else from the server is ignored. */
    enum class ReadingStatus(val apiValue: String) {
        READING("reading"),
        ON_HOLD("on_hold"),
        PLAN_TO_READ("plan_to_read"),
        DROPPED("dropped"),
        RE_READING("re_reading"),
        COMPLETED("completed"),
        ;

        companion object {
            fun fromApi(value: String?): ReadingStatus? = entries.firstOrNull { it.apiValue == value }
        }
    }

    /** A title as MangaDex describes it in the followed list or a details reply. */
    data class RemoteTitle(
        val id: String,
        val title: String,
        val coverFileName: String? = null,
        val contentRating: String? = null,
        val languages: List<String> = emptyList(),
    )

    /** One row on the screen. Following and reading status are separate facts on MangaDex. */
    data class Card(
        val id: String,
        val title: String,
        val coverFileName: String?,
        val contentRating: String?,
        val languages: List<String>,
        val followed: Boolean,
        val status: ReadingStatus?,
        val needsDetails: Boolean,
        val inLibrary: Boolean = false,
    )

    data class Filter(
        val status: ReadingStatus? = null,
        val followedOnly: Boolean = false,
        val query: String = "",
        val hideInLibrary: Boolean = true,
    )

    /** The ID in lower case, or null when [value] is not exactly a MangaDex ID. */
    fun normalizeId(value: String?): String? {
        return value?.takeIf { UUID.matches(it) }?.lowercase()
    }

    /**
     * The address a MangaDex title is saved under in the library, or null when [id] is not a plain
     * MangaDex ID. This string becomes a library identity, so anything that is not exactly an ID
     * (extra path pieces, query strings, stray spaces) is refused instead of cleaned up. The shape
     * matches what the MangaDex extension itself stores, so its normal refresh keeps working.
     */
    fun mangaUrl(id: String?): String? {
        return normalizeId(id)?.let { "/manga/$it" }
    }

    /** Small cover thumbnail for [id], or null when the ID or the file name looks wrong. */
    fun coverUrl(id: String?, fileName: String?): String? {
        val clean = normalizeId(id) ?: return null
        if (fileName == null || !COVER_FILE.matches(fileName) || ".." in fileName) return null
        return "https://uploads.mangadex.org/covers/$clean/$fileName.256.jpg"
    }

    /**
     * True only for https requests to the MangaDex API and sign-in hosts. The account token must
     * never go to the image hosts or to any other site, so every request is checked against this.
     */
    fun shouldSendAuth(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        val parsed = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
        return parsed.scheme == "https" &&
            parsed.userInfo == null &&
            parsed.port == -1 &&
            parsed.host != null &&
            parsed.host in AUTH_HOSTS
    }

    /**
     * One card per title from the followed list and the reading-status map. Neither fact is guessed
     * from the other: a title can be followed with no status, or have a status without being
     * followed. IDs or statuses that do not look right are dropped.
     */
    fun merge(follows: List<RemoteTitle>, statuses: Map<String, String>): List<Card> {
        val cards = LinkedHashMap<String, Card>()

        for (item in follows) {
            val id = normalizeId(item.id) ?: continue
            if (id in cards) continue
            cards[id] = Card(
                id = id,
                title = item.title,
                coverFileName = item.coverFileName,
                contentRating = item.contentRating,
                languages = item.languages,
                followed = true,
                status = null,
                needsDetails = false,
            )
        }

        for ((rawId, rawStatus) in statuses) {
            val id = normalizeId(rawId) ?: continue
            val status = ReadingStatus.fromApi(rawStatus) ?: continue
            val existing = cards[id]
            cards[id] = existing?.copy(status = status) ?: Card(
                id = id,
                title = "",
                coverFileName = null,
                contentRating = null,
                languages = emptyList(),
                followed = false,
                status = status,
                needsDetails = true,
            )
        }

        return cards.values.toList()
    }

    /** Fills in the name and cover of cards that were known only from the status map. */
    fun applyDetails(cards: List<Card>, details: List<RemoteTitle>): List<Card> {
        val byId = details.mapNotNull { detail -> normalizeId(detail.id)?.let { it to detail } }.toMap()
        return cards.map { card ->
            val detail = byId[card.id]
            if (detail == null || !card.needsDetails) {
                card
            } else {
                card.copy(
                    title = detail.title,
                    coverFileName = detail.coverFileName,
                    contentRating = detail.contentRating,
                    languages = detail.languages,
                    needsDetails = false,
                )
            }
        }
    }

    /** IDs of titles known only from the status map, whose name and cover still have to be fetched. */
    fun idsNeedingDetails(cards: List<Card>): List<String> {
        return cards.filter { it.needsDetails }.map { it.id }
    }

    /** Splits [ids] into batches of at most [PAGE_SIZE]. */
    fun chunkIds(ids: List<String>, size: Int = PAGE_SIZE): List<List<String>> {
        require(size in 1..PAGE_SIZE) { "Batch size must be between 1 and $PAGE_SIZE." }
        return ids.chunked(size)
    }

    /** How many follow pages a list of [total] titles takes. Always at least one request. */
    fun followPageCount(total: Int, pageSize: Int = PAGE_SIZE): Int {
        require(pageSize in 1..PAGE_SIZE) { "Page size must be between 1 and $PAGE_SIZE." }
        if (total <= 0) return 1
        return (total + pageSize - 1) / pageSize
    }

    /** The cards to show. Titles already in the library are hidden unless the filter says otherwise. */
    fun filter(cards: List<Card>, filter: Filter): List<Card> {
        val needle = filter.query.trim().lowercase()
        return cards.filter { card ->
            when {
                filter.hideInLibrary && card.inLibrary -> false
                filter.status != null && card.status != filter.status -> false
                filter.followedOnly && !card.followed -> false
                needle.isNotEmpty() && needle !in card.title.lowercase() -> false
                else -> true
            }
        }
    }

    /** True when the user may tick this card: not already saved, and its details have arrived. */
    fun isSelectable(card: Card): Boolean {
        return !card.inLibrary && !card.needsDetails
    }

    /**
     * IDs picked by "Select all". It only takes the cards passed in, which are the ones on screen
     * after filtering, so a hidden or filtered-out title can never be imported by accident.
     */
    fun selectAllFiltered(visibleCards: List<Card>): Set<String> {
        return visibleCards.filter(::isSelectable).map { it.id }.toSet()
    }

    /**
     * The ticks that survive a change of filter or search. A tick on a title that is no longer on
     * screen is dropped, so "Add" only ever takes titles the user can see at that moment.
     */
    fun pruneSelection(selected: Set<String>, visibleCards: List<Card>): Set<String> {
        return selected intersect selectAllFiltered(visibleCards)
    }

    /** Marks the cards whose library address is already saved. [libraryUrls] holds saved addresses. */
    fun markInLibrary(cards: List<Card>, libraryUrls: Set<String>): List<Card> {
        return cards.map { it.copy(inLibrary = mangaUrl(it.id) in libraryUrls) }
    }

    /**
     * Leaves out the titles that sit in a locked Vault shelf. While the Vault is locked this screen
     * must not show them at all, not even as "in library", or it would reveal what the Vault holds.
     * [vaultUrls] is empty while the Vault is unlocked.
     */
    fun withoutVaultTitles(cards: List<Card>, vaultUrls: Set<String>): List<Card> {
        if (vaultUrls.isEmpty()) return cards
        return cards.filterNot { mangaUrl(it.id) in vaultUrls }
    }

    /** An installed source, described just enough to tell whether it is the MangaDex extension. */
    data class SourceCandidate(val id: Long, val lang: String, val className: String)

    fun isMangaDexSource(className: String): Boolean = className.startsWith(EXTENSION_CLASS_PREFIX)

    /** Every installed language version of the MangaDex extension, and nothing else. */
    fun mangaDexSources(candidates: List<SourceCandidate>): List<SourceCandidate> {
        return candidates.filter { isMangaDexSource(it.className) }
    }

    /**
     * The MangaDex source new titles are saved under: English when it is installed, otherwise the
     * all-languages one, otherwise the first by language code so the choice is the same every time.
     * Null when the MangaDex extension is not installed.
     */
    fun pickSource(candidates: List<SourceCandidate>): SourceCandidate? {
        val own = mangaDexSources(candidates)
        return own.firstOrNull { it.lang == "en" }
            ?: own.firstOrNull { it.lang == "all" }
            ?: own.minWithOrNull(compareBy<SourceCandidate> { it.lang }.thenBy { it.id })
    }

    /**
     * True when a title is known to have no English chapters while the English source is the one in
     * use. Other languages are not judged, because the extension and MangaDex name them differently.
     */
    fun lacksEnglishChapters(card: Card, sourceLang: String): Boolean {
        return sourceLang == "en" && !card.needsDetails && "en" !in card.languages
    }

    private const val EXTENSION_CLASS_PREFIX = "eu.kanade.tachiyomi.extension.all.mangadex."
}
