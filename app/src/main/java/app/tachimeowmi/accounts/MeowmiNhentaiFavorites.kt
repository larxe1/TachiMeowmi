package app.tachimeowmi.accounts

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

/**
 * Read-only bridge to the favorites list of the installed nhentai.net extension.
 *
 * The app never talks to nhentai itself and never stores a password, cookie or API key. It asks the
 * installed extension for a normal search with the extension's own "Show favorites only" checkbox
 * ticked, which is the same request the Browse filter sheet makes.
 */
object MeowmiNhentaiFavorites {

    const val SITE_NAME = "nhentai"
    const val LOGIN_URL = "https://nhentai.net/login/"

    private const val EXTENSION_CLASS_PREFIX = "eu.kanade.tachiyomi.extension.all.nhentai."
    private const val FAVORITES_FILTER_NAME = "Show favorites only"
    private const val FAVORITES_FILTER_KEYWORD = "favorite"

    /**
     * Source IDs of the nhentai.net extension, most useful first: all languages, English, Japanese,
     * Chinese. The favorites list ignores the language, so the all-languages source is preferred.
     */
    val knownSourceIds: List<Long> = listOf(
        7309872737163460316L,
        3122156392225024195L,
        4726175775739752699L,
        2203215402871965477L,
    )

    data class SourceCandidate(
        val id: Long,
        val lang: String,
        val className: String,
    )

    /**
     * Picks the installed nhentai.net source, or null when the extension is not installed. Look-alike
     * sites such as NHentai.to or NHentai.xxx use other packages and IDs, so they never match.
     */
    fun pickSourceId(candidates: List<SourceCandidate>): Long? {
        return candidates
            .filter { it.id in knownSourceIds || it.className.startsWith(EXTENSION_CLASS_PREFIX) }
            .minByOrNull(::rank)
            ?.id
    }

    private fun rank(candidate: SourceCandidate): Int {
        val known = knownSourceIds.indexOf(candidate.id)
        if (known >= 0) return known
        return when (candidate.lang) {
            "all" -> knownSourceIds.size
            "en" -> knownSourceIds.size + 1
            else -> knownSourceIds.size + 2
        }
    }

    /**
     * Ticks the extension's favorites checkbox in [defaults] and returns the list, or null when this
     * version of the extension has no such checkbox. Every other filter keeps its default value.
     */
    fun favoritesFilters(defaults: FilterList): FilterList? {
        val checkBoxes = flattenCheckBoxes(defaults)
        val favorites = checkBoxes.firstOrNull { it.name.equals(FAVORITES_FILTER_NAME, ignoreCase = true) }
            ?: checkBoxes.singleOrNull { it.name.contains(FAVORITES_FILTER_KEYWORD, ignoreCase = true) }
            ?: return null
        favorites.state = true
        return defaults
    }

    private fun flattenCheckBoxes(filters: List<*>): List<Filter.CheckBox> {
        return filters.flatMap { filter ->
            when (filter) {
                is Filter.CheckBox -> listOf(filter)
                is Filter.Group<*> -> flattenCheckBoxes(filter.state)
                else -> emptyList()
            }
        }
    }

    /**
     * True when the extension's error means "nobody is signed in" rather than a network problem, so
     * the screen can offer the sign-in page instead of a plain retry.
     */
    fun isSignInError(message: String?): Boolean {
        val text = message?.lowercase() ?: return false
        return SIGN_IN_HINTS.any { it in text }
    }

    private val SIGN_IN_HINTS = listOf(
        "log in via webview",
        "api key",
        "http error 401",
        "unauthorized",
    )
}
