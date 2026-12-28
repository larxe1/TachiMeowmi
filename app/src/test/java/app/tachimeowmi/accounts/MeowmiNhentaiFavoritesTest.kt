package app.tachimeowmi.accounts

import app.tachimeowmi.accounts.MeowmiNhentaiFavorites.SourceCandidate
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiNhentaiFavoritesTest {

    private class Check(name: String, state: Boolean = false) : Filter.CheckBox(name, state)
    private class TextField(name: String) : Filter.Text(name)
    private class Section(name: String, items: List<Filter<*>>) : Filter.Group<Filter<*>>(name, items)

    private val multi = SourceCandidate(
        id = 7309872737163460316L,
        lang = "all",
        className = "eu.kanade.tachiyomi.extension.all.nhentai.NHentai",
    )
    private val english = SourceCandidate(
        id = 3122156392225024195L,
        lang = "en",
        className = "eu.kanade.tachiyomi.extension.all.nhentai.NHentai",
    )
    private val lookAlikeTo = SourceCandidate(
        id = 1111L,
        lang = "en",
        className = "eu.kanade.tachiyomi.extension.all.nhentaito.NHentaiTo",
    )
    private val lookAlikeXxx = SourceCandidate(
        id = 2222L,
        lang = "all",
        className = "eu.kanade.tachiyomi.extension.all.nhentaixxx.NHentaiXxx",
    )
    private val unrelated = SourceCandidate(
        id = 3333L,
        lang = "en",
        className = "eu.kanade.tachiyomi.extension.all.mangadex.MangaDex",
    )

    @Test
    fun `prefers the all-languages nhentai source`() {
        MeowmiNhentaiFavorites.pickSourceId(listOf(unrelated, english, multi)) shouldBe multi.id
    }

    @Test
    fun `falls back to a single-language nhentai source`() {
        MeowmiNhentaiFavorites.pickSourceId(listOf(unrelated, english)) shouldBe english.id
    }

    @Test
    fun `recognises a future nhentai source by its package`() {
        val renumbered = multi.copy(id = 42L)
        MeowmiNhentaiFavorites.pickSourceId(listOf(unrelated, renumbered)) shouldBe 42L
    }

    @Test
    fun `never picks look-alike sites or unrelated sources`() {
        MeowmiNhentaiFavorites.pickSourceId(listOf(lookAlikeTo, lookAlikeXxx, unrelated)) shouldBe null
        MeowmiNhentaiFavorites.pickSourceId(emptyList()) shouldBe null
    }

    @Test
    fun `ticks only the favorites checkbox`() {
        val other = Check("Some other switch")
        val favorites = Check("Show favorites only")
        val filters = FilterList(TextField("Tags"), other, favorites)

        val result = MeowmiNhentaiFavorites.favoritesFilters(filters)

        (result === filters) shouldBe true
        favorites.state shouldBe true
        other.state shouldBe false
    }

    @Test
    fun `finds the favorites checkbox inside a group and ignores letter case`() {
        val favorites = Check("show FAVORITES only")
        val filters = FilterList(Section("Account", listOf(TextField("Tags"), favorites)))

        (MeowmiNhentaiFavorites.favoritesFilters(filters) === filters) shouldBe true
        favorites.state shouldBe true
    }

    @Test
    fun `accepts a renamed favorites checkbox when it is the only candidate`() {
        val other = Check("Uncensored")
        val favorites = Check("Favorites")
        val filters = FilterList(other, favorites)

        (MeowmiNhentaiFavorites.favoritesFilters(filters) === filters) shouldBe true
        favorites.state shouldBe true
        other.state shouldBe false
    }

    @Test
    fun `reports a missing or ambiguous favorites checkbox without changing anything`() {
        val plain = Check("Uncensored")
        MeowmiNhentaiFavorites.favoritesFilters(FilterList(TextField("Tags"), plain)) shouldBe null
        plain.state shouldBe false

        val first = Check("Favorite artists")
        val second = Check("Favorite tags")
        MeowmiNhentaiFavorites.favoritesFilters(FilterList(first, second)) shouldBe null
        first.state shouldBe false
        second.state shouldBe false
    }

    @Test
    fun `tells sign-in problems apart from other failures`() {
        MeowmiNhentaiFavorites.isSignInError(
            "Log in via WebView or add API key in the settings to view favorites",
        ) shouldBe true
        MeowmiNhentaiFavorites.isSignInError("Invalid API key") shouldBe true
        MeowmiNhentaiFavorites.isSignInError("HTTP error 401") shouldBe true

        MeowmiNhentaiFavorites.isSignInError("HTTP error 503") shouldBe false
        MeowmiNhentaiFavorites.isSignInError("Unable to resolve host \"nhentai.net\"") shouldBe false
        MeowmiNhentaiFavorites.isSignInError("") shouldBe false
        MeowmiNhentaiFavorites.isSignInError(null) shouldBe false
    }
}
