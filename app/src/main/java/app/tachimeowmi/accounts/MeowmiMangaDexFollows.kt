package app.tachimeowmi.accounts

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    const val EXPORT_FORMAT = "tachimeowmi-mangadex-export-v1"

    /** MangaDex accepts at most this many titles per request. */
    const val PAGE_SIZE = 100

    private val UUID_PATTERN = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    private val UUID = Regex("^$UUID_PATTERN$")
    private val LIST_PATH = Regex("^/list/($UUID_PATTERN)(?:/[^/]*)?/?$")
    private val MANGA_PATH = Regex("^/(?:manga|title)/($UUID_PATTERN)(?:/.*)?$")
    private val LOCAL_MANGA_PATH = Regex("^/manga/($UUID_PATTERN)(?:[/?#].*)?$")
    private val COVER_FILE = Regex("^[A-Za-z0-9._-]+$")
    private val AUTH_HOSTS = setOf(API_HOST, AUTH_HOST)
    private val LIST_HOSTS = setOf("mangadex.org", "www.mangadex.org")
    private val LIST_SCHEMES = setOf("https", "http")
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Self-contained browser Console snippet that exports the signed-in user's MangaDex reading
     * statuses and followed titles to `mangadex-library-export.json` without including any tokens,
     * cookies, email addresses, or credentials. Mirrors desktop-webui/js/mangadex-follows.js.
     */
    const val BROWSER_EXPORT_SCRIPT: String = """(async () => {
  const API = "https://api.mangadex.org";
  const MAX = 10000;
  const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
  const VALID = new Set([
    "reading", "on_hold", "plan_to_read", "dropped", "re_reading", "completed",
  ]);
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const findToken = () => {
    for (const store of [localStorage, sessionStorage]) {
      for (let i = 0; i < store.length; i++) {
        const key = store.key(i) || "";
        if (!key.includes("oidc.user") || !key.toLowerCase().includes("mangadex")) continue;
        try {
          const data = JSON.parse(store.getItem(key) || "null");
          if (data && typeof data.access_token === "string" && data.access_token) {
            return data.access_token;
          }
        } catch {}
      }
    }
    return null;
  };
  const token = findToken();
  if (!token) {
    console.error("Sign in on mangadex.org first, then run this script again.");
    return;
  }
  const headers = { Authorization: "Bearer " + token };
  const statusRes = await fetch(API + "/manga/status", { headers });
  if (!statusRes.ok) throw new Error("Status request failed (" + statusRes.status + ")");
  const statusJson = await statusRes.json();
  const statuses = {};
  if (statusJson && statusJson.statuses && typeof statusJson.statuses === "object"
      && !Array.isArray(statusJson.statuses)) {
    for (const [id, st] of Object.entries(statusJson.statuses)) {
      if (UUID.test(id) && VALID.has(st)) statuses[id.toLowerCase()] = st;
    }
  }
  const follows = [];
  const seen = new Set();
  for (let offset = 0; offset < MAX; ) {
    await sleep(250);
    const limit = Math.min(100, MAX - offset);
    const url = API + "/user/follows/manga?limit=" + limit
      + "&offset=" + offset + "&includes[]=cover_art";
    const res = await fetch(url, { headers });
    if (!res.ok) throw new Error("Follows request failed (" + res.status + ")");
    const body = await res.json();
    const page = Array.isArray(body.data) ? body.data : [];
    if (page.length === 0) break;
    for (const item of page) {
      const id = item && typeof item.id === "string" && UUID.test(item.id)
        ? item.id.toLowerCase() : null;
      if (!id || seen.has(id)) continue;
      seen.add(id);
      const attrs = (item && item.attributes) || {};
      const t = attrs.title && typeof attrs.title === "object" ? attrs.title : {};
      const title = typeof t.en === "string"
        ? t.en : (Object.values(t).find((v) => typeof v === "string") || "");
      const rels = Array.isArray(item.relationships) ? item.relationships : [];
      const cover = rels.find((r) => r && r.type === "cover_art");
      const coverFileName = cover && cover.attributes && typeof cover.attributes.fileName === "string"
        ? cover.attributes.fileName : null;
      const contentRating = typeof attrs.contentRating === "string" ? attrs.contentRating : null;
      const languages = Array.isArray(attrs.availableTranslatedLanguages)
        ? attrs.availableTranslatedLanguages.filter((l) => typeof l === "string") : [];
      follows.push({ id, title, coverFileName, contentRating, languages });
    }
    offset += page.length;
    if (typeof body.total !== "number" || offset >= body.total) break;
  }
  const payload = {
    format: "tachimeowmi-mangadex-export-v1",
    exportedAt: new Date().toISOString(),
    statuses,
    follows,
  };
  const blob = new Blob([JSON.stringify(payload, null, 2)], { type: "application/json" });
  const a = document.createElement("a");
  const href = URL.createObjectURL(blob);
  a.href = href;
  a.download = "mangadex-library-export.json";
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(href), 5000);
  console.log("Exported " + follows.length + " follows and " + Object.keys(statuses).length + " statuses.");
})();"""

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

    /** Parsed result of an imported MangaDex JSON file. */
    data class ImportPayload(
        val follows: List<RemoteTitle>,
        val statuses: Map<String, String>,
        val extraIds: List<String>,
        val label: String? = null,
    )

    /** The ID in lower case, or null when [value] is not exactly a MangaDex ID. */
    fun normalizeId(value: String?): String? {
        return value?.takeIf { UUID.matches(it) }?.lowercase()
    }

    /**
     * Parses a bare MangaDex list UUID or an http/https `mangadex.org/list/<uuid>` URL into a
     * lowercase UUID, or returns null when [input] is not a valid list identifier.
     */
    fun parseListId(input: String?): String? {
        val trimmed = input?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        normalizeId(trimmed)?.let { return it }
        val parsed = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = parsed.scheme?.lowercase() ?: return null
        val host = parsed.host?.lowercase() ?: return null
        if (scheme !in LIST_SCHEMES || host !in LIST_HOSTS || parsed.userInfo != null || parsed.port != -1) {
            return null
        }
        val match = LIST_PATH.matchEntire(parsed.path.orEmpty()) ?: return null
        return match.groupValues[1].lowercase()
    }

    /**
     * Safely parses any supported MangaDex JSON export/list format without executing code or
     * reading credentials. Throws [IllegalArgumentException] with a plain-English message when the
     * JSON is invalid or yields zero valid MangaDex manga IDs.
     */
    fun parseImportJson(text: String): ImportPayload {
        if (text.isBlank()) {
            throw IllegalArgumentException("The selected file is empty.")
        }
        val root = try {
            json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            throw IllegalArgumentException("That file is not valid JSON.")
        }

        val payload = when (root) {
            is JsonArray -> parseArrayImport(root)
            is JsonObject -> parseObjectImport(root)
            else -> throw IllegalArgumentException("That JSON file does not match a supported MangaDex format.")
        }

        if (payload.follows.isEmpty() && payload.statuses.isEmpty() && payload.extraIds.isEmpty()) {
            throw IllegalArgumentException("No valid MangaDex manga IDs were found in that JSON file.")
        }
        return payload
    }

    private fun parseArrayImport(array: JsonArray): ImportPayload {
        val follows = LinkedHashMap<String, RemoteTitle>()
        val statuses = LinkedHashMap<String, String>()
        val extraIds = LinkedHashSet<String>()

        for (element in array) {
            when (element) {
                is JsonPrimitive -> {
                    val raw = if (element.isString) element.content else continue
                    val id = normalizeId(raw.trim()) ?: extractMangaIdFromUrl(raw) ?: continue
                    extraIds += id
                }
                is JsonObject -> {
                    val id = normalizeId(element.stringOrNull("id")?.trim())
                        ?: normalizeId(element.stringOrNull("mangaId")?.trim())
                        ?: element.stringOrNull("url")?.let(::extractMangaIdFromUrl)
                        ?: continue
                    val rawStatus = element.stringOrNull("status")
                    if (rawStatus != null && ReadingStatus.fromApi(rawStatus) != null) {
                        statuses[id] = rawStatus
                    }
                    val title = element.stringOrNull("title")
                    if (!title.isNullOrBlank()) {
                        follows.putIfAbsent(id, parseNormalizedTitle(element, id))
                        extraIds.remove(id)
                    } else if (id !in follows) {
                        extraIds += id
                    }
                }
                else -> Unit
            }
        }

        return ImportPayload(
            follows = follows.values.toList(),
            statuses = statuses,
            extraIds = extraIds.toList(),
        )
    }

    private fun parseObjectImport(root: JsonObject): ImportPayload {
        val data = root["data"]
        if (data is JsonObject && data.stringOrNull("type") == "custom_list") {
            val label = (data["attributes"] as? JsonObject)?.stringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }
            val extraIds = (data["relationships"] as? JsonArray).orEmpty()
                .mapNotNull { it as? JsonObject }
                .filter { it.stringOrNull("type") == "manga" }
                .mapNotNull { normalizeId(it.stringOrNull("id")) }
                .distinct()
            return ImportPayload(
                follows = emptyList(),
                statuses = emptyMap(),
                extraIds = extraIds,
                label = label,
            )
        }

        if (data is JsonArray) {
            val follows = LinkedHashMap<String, RemoteTitle>()
            for (item in data) {
                val parsed = parseMangaDexTitle(item) ?: continue
                follows.putIfAbsent(parsed.id, parsed)
            }
            return ImportPayload(
                follows = follows.values.toList(),
                statuses = emptyMap(),
                extraIds = emptyList(),
            )
        }

        val format = root.stringOrNull("format")
        val hasExportShape = format == EXPORT_FORMAT || root.containsKey("follows") || root.containsKey("statuses")
        if (!hasExportShape) {
            throw IllegalArgumentException("That JSON file does not match a supported MangaDex format.")
        }

        val follows = LinkedHashMap<String, RemoteTitle>()
        val extraIds = LinkedHashSet<String>()
        for (element in (root["follows"] as? JsonArray).orEmpty()) {
            val obj = element as? JsonObject ?: continue
            val parsed = if (obj["attributes"] is JsonObject) {
                parseMangaDexTitle(obj)
            } else {
                val id = normalizeId(obj.stringOrNull("id")) ?: continue
                parseNormalizedTitle(obj, id)
            } ?: continue
            if (parsed.title.isBlank()) {
                if (parsed.id !in follows) extraIds += parsed.id
            } else {
                follows.putIfAbsent(parsed.id, parsed)
                extraIds.remove(parsed.id)
            }
        }

        val statuses = LinkedHashMap<String, String>()
        val rawStatuses = root["statuses"] as? JsonObject
        if (rawStatuses != null) {
            for ((rawId, value) in rawStatuses) {
                val id = normalizeId(rawId) ?: continue
                val status = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                if (ReadingStatus.fromApi(status) != null) {
                    statuses[id] = status
                }
            }
        }

        return ImportPayload(
            follows = follows.values.toList(),
            statuses = statuses,
            extraIds = extraIds.toList(),
        )
    }

    private fun parseNormalizedTitle(item: JsonObject, id: String): RemoteTitle {
        val title = item.stringOrNull("title").orEmpty()
        val coverFileName = item.stringOrNull("coverFileName")?.takeIf { it.isNotBlank() }
        val contentRating = item.stringOrNull("contentRating")?.takeIf { it.isNotBlank() }
        val languages = (item["languages"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        return RemoteTitle(
            id = id,
            title = title,
            coverFileName = coverFileName,
            contentRating = contentRating,
            languages = languages,
        )
    }

    internal fun parseMangaDexTitle(element: JsonElement): RemoteTitle? {
        val item = element as? JsonObject ?: return null
        val type = item.stringOrNull("type")
        if (type != null && type != "manga") return null
        val id = normalizeId(item.stringOrNull("id")) ?: return null
        val attributes = item["attributes"] as? JsonObject
        val titles = attributes?.get("title") as? JsonObject
        val title = titles?.stringOrNull("en")
            ?: titles?.values?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?: ""
        val coverFileName = (item["relationships"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it.stringOrNull("type") == "cover_art" }
            ?.let { it["attributes"] as? JsonObject }
            ?.stringOrNull("fileName")
        val languages = (attributes?.get("availableTranslatedLanguages") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        return RemoteTitle(
            id = id,
            title = title,
            coverFileName = coverFileName,
            contentRating = attributes?.stringOrNull("contentRating"),
            languages = languages,
        )
    }

    private fun extractMangaIdFromUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        LOCAL_MANGA_PATH.matchEntire(trimmed)?.let { return it.groupValues[1].lowercase() }
        val candidate = if (trimmed.startsWith("mangadex.org/", ignoreCase = true) ||
            trimmed.startsWith("www.mangadex.org/", ignoreCase = true)
        ) {
            "https://$trimmed"
        } else {
            trimmed
        }
        val parsed = try {
            URI(candidate)
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = parsed.scheme?.lowercase() ?: return null
        val host = parsed.host?.lowercase() ?: return null
        if (scheme !in LIST_SCHEMES || host !in LIST_HOSTS || parsed.userInfo != null || parsed.port != -1) {
            return null
        }
        val match = MANGA_PATH.matchEntire(parsed.path.orEmpty()) ?: return null
        return match.groupValues[1].lowercase()
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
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
