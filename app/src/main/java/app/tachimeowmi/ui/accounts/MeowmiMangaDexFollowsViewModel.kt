package app.tachimeowmi.ui.accounts

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.accounts.MeowmiMangaDexAccount
import app.tachimeowmi.accounts.MeowmiMangaDexApi.MangaDexException
import app.tachimeowmi.accounts.MeowmiMangaDexCredentialStore.CredentialStoreException
import app.tachimeowmi.accounts.MeowmiMangaDexFollows
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.Card
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.Filter
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.ReadingStatus
import app.tachimeowmi.data.MeowmiShelfRepository
import app.tachimeowmi.data.MeowmiVaultController
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.manga.interactor.UpdateManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.source.service.SourceManager
import java.io.IOException
import kotlin.time.Clock

/**
 * Lists what the signed-in MangaDex account follows or has a reading status for, and copies only the
 * titles the user ticks into a shelf. Nothing is ticked to begin with. It only reads from MangaDex:
 * nothing is changed on the account, and no local title, download or history entry is ever removed.
 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class MeowmiMangaDexFollowsViewModel(
    private val account: MeowmiMangaDexAccount,
    private val sourceManager: SourceManager,
    private val networkToLocalManga: NetworkToLocalManga,
    private val getLibraryManga: GetLibraryManga,
    private val getCategories: GetCategories,
    private val setMangaCategories: SetMangaCategories,
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags,
    private val updateManga: UpdateManga,
    private val shelfRepository: MeowmiShelfRepository,
    private val vaultController: MeowmiVaultController,
) : ViewModel() {

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Everything the account returned, before Vault titles are left out and saved ones are marked. */
    private var accountCards: List<Card> = emptyList()
    private var mangaDexSourceIds: Set<Long> = emptySet()
    private var loadJob: Job? = null

    init {
        start()
        // Locking or unlocking the Vault changes which titles may be shown here.
        viewModelScope.launch(Dispatchers.IO) {
            vaultController.isUnlocked.drop(1).collect {
                if (_state.value.phase is Phase.Ready) {
                    try {
                        showCards()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The list stays as it was; the next reload marks it again.
                    }
                }
            }
        }
    }

    /** Finds the MangaDex extension, then shows the list when signed in or the sign-in form when not. */
    fun start() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(phase = Phase.Loading, selected = emptySet()) }
            val sources = sourceManager.getOnlineSources()
            val candidates = sources.map {
                MeowmiMangaDexFollows.SourceCandidate(id = it.id, lang = it.lang, className = it::class.java.name)
            }
            mangaDexSourceIds = MeowmiMangaDexFollows.mangaDexSources(candidates).map { it.id }.toSet()
            val picked = MeowmiMangaDexFollows.pickSource(candidates)
            val source = sources.firstOrNull { it.id == picked?.id }
            if (source == null) {
                _state.update { it.copy(phase = Phase.ExtensionMissing, source = null) }
                return@launch
            }
            _state.update { it.copy(source = SourceInfo(id = source.id, name = source.name, lang = source.lang)) }

            try {
                if (account.api.isSignedIn()) loadCards() else showSignedOut()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(phase = Phase.Failed(problemOf(e))) }
            }
        }
    }

    /**
     * Signs in. The password is used for this one request and is never kept: it is not written to the
     * screen state, a file or a log. The client id and secret are only needed the first time.
     */
    fun signIn(username: String, password: String, clientId: String, clientSecret: String) {
        if (_state.value.isSigningIn) return
        _state.update { it.copy(isSigningIn = true, signInProblem = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val problem = try {
                val api = account.api
                if (api.hasSavedClient()) {
                    api.signInWithSavedClient(username, password)
                } else {
                    api.signIn(username, password, clientId, clientSecret)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problemOf(e)
            }
            _state.update { it.copy(isSigningIn = false, signInProblem = problem) }
            if (problem == null) reload()
        }
    }

    fun reload() {
        if (_state.value.isImporting) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                loadCards()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(phase = Phase.Failed(problemOf(e))) }
            }
        }
    }

    /** Forgets the saved sign-in on this device. Nothing is changed on the MangaDex account. */
    fun signOut() {
        if (_state.value.isImporting) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                account.api.signOut()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Nothing usable is left to sign in with either way; the form is shown next.
            }
            accountCards = emptyList()
            _state.update {
                it.copy(
                    phase = Phase.SignedOut(clientSaved = false),
                    cards = emptyList(),
                    missingDetails = 0,
                    selected = emptySet(),
                    signInProblem = null,
                    dialog = null,
                )
            }
        }
    }

    fun showAll() = changeFilter { it.copy(status = null, followedOnly = false) }

    fun showFollowed() = changeFilter { it.copy(status = null, followedOnly = true) }

    fun showStatus(status: ReadingStatus) = changeFilter { it.copy(status = status, followedOnly = false) }

    fun setQuery(query: String) = changeFilter { it.copy(query = query) }

    fun setHideInLibrary(hide: Boolean) = changeFilter { it.copy(hideInLibrary = hide) }

    fun toggleSelection(id: String) {
        _state.update { current ->
            val card = current.visibleCards.firstOrNull { it.id == id }
            if (current.isImporting || card == null || !MeowmiMangaDexFollows.isSelectable(card)) {
                current
            } else {
                current.copy(selected = if (id in current.selected) current.selected - id else current.selected + id)
            }
        }
    }

    /** Ticks every title on screen after filtering, and only those. */
    fun selectAllShown() {
        _state.update {
            if (it.isImporting) it else it.copy(selected = MeowmiMangaDexFollows.selectAllFiltered(it.visibleCards))
        }
    }

    fun clearSelection() {
        _state.update { if (it.isImporting) it else it.copy(selected = emptySet()) }
    }

    fun openShelfPicker() {
        if (_state.value.selected.isEmpty() || _state.value.isImporting) return
        viewModelScope.launch(Dispatchers.IO) {
            val shelves = shelves()
            _state.update { it.copy(dialog = Dialog.ChooseShelf(shelves)) }
        }
    }

    fun dismissDialog() {
        _state.update { it.copy(dialog = null) }
    }

    fun consumeImportResult() {
        _state.update { it.copy(importResult = null) }
    }

    /**
     * Copies the ticked titles into the shelf [categoryId]. Only titles that are on screen and ticked
     * are taken. The shelf is set before a title is marked as saved, so a title meant for a Vault
     * shelf never shows up outside it, and a title already in the library is left exactly as it is.
     */
    fun importSelected(categoryId: Long) {
        val current = _state.value
        val source = current.source ?: return
        val targets = current.visibleCards.filter {
            it.id in current.selected && MeowmiMangaDexFollows.isSelectable(it)
        }
        if (targets.isEmpty() || current.isImporting) return
        _state.update { it.copy(dialog = null, isImporting = true) }

        viewModelScope.launch(Dispatchers.IO) {
            var added = 0
            var alreadySaved = 0
            var failed = 0
            val shelf = try {
                shelves().firstOrNull { it.categoryId == categoryId }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            if (shelf == null) {
                failed = targets.size
            } else {
                val categoryIds = if (shelf.isDefault) emptyList() else listOf(shelf.categoryId)
                for (card in targets) {
                    try {
                        val url = MeowmiMangaDexFollows.mangaUrl(card.id)
                        if (url == null) {
                            failed++
                            continue
                        }
                        val local = networkToLocalManga(
                            Manga.create().copy(
                                url = url,
                                title = card.title,
                                source = source.id,
                                thumbnailUrl = MeowmiMangaDexFollows.coverUrl(card.id, card.coverFileName),
                            ),
                        )
                        if (local.favorite) {
                            alreadySaved++
                        } else {
                            setMangaCategories.await(local.id, categoryIds)
                            setMangaDefaultChapterFlags.await(local)
                            if (updateManga.await(MangaUpdate(local.id) { favoriteAt = Clock.System.now() })) {
                                added++
                            } else {
                                failed++
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed++
                    }
                }
            }

            val result = ImportResult(
                added = added,
                alreadySaved = alreadySaved,
                failed = failed,
                shelf = shelf,
            )
            try {
                showCards(isImporting = false, importResult = result)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(isImporting = false, selected = emptySet(), importResult = result) }
            }
        }
    }

    private suspend fun loadCards() {
        _state.update { it.copy(phase = Phase.Loading, selected = emptySet(), dialog = null) }
        try {
            val api = account.api
            val follows = api.fetchFollows()
            val statuses = api.fetchStatuses()
            var cards = MeowmiMangaDexFollows.merge(follows, statuses)
            val missing = MeowmiMangaDexFollows.idsNeedingDetails(cards)
            if (missing.isNotEmpty()) {
                cards = MeowmiMangaDexFollows.applyDetails(cards, api.fetchDetails(missing))
            }
            accountCards = cards
            showCards()
        } catch (_: MangaDexException.SignInRequired) {
            showSignedOut()
        }
    }

    /**
     * Puts the loaded cards on screen: titles in a locked Vault shelf are left out, titles already in
     * the library are marked, and ticks on anything no longer shown are dropped.
     */
    private suspend fun showCards(isImporting: Boolean? = null, importResult: ImportResult? = null) {
        val hiddenCategoryIds = vaultController.effectiveHiddenCategoryIds()
        val saved = getLibraryManga.await().filter { it.manga.source in mangaDexSourceIds }
        val libraryUrls = saved.map { it.manga.url }.toSet()
        val vaultUrls = saved
            .filter { entry -> entry.categories.any { it in hiddenCategoryIds } }
            .map { it.manga.url }
            .toSet()

        val complete = accountCards.filterNot { it.needsDetails }
        val cards = MeowmiMangaDexFollows.markInLibrary(
            MeowmiMangaDexFollows.withoutVaultTitles(complete, vaultUrls),
            libraryUrls,
        )
        _state.update {
            val next = it.copy(
                phase = Phase.Ready,
                cards = cards,
                missingDetails = accountCards.size - complete.size,
                isImporting = isImporting ?: it.isImporting,
                importResult = importResult ?: it.importResult,
            )
            next.copy(selected = MeowmiMangaDexFollows.pruneSelection(next.selected, next.visibleCards))
        }
    }

    private fun showSignedOut() {
        accountCards = emptyList()
        val clientSaved = try {
            account.api.hasSavedClient()
        } catch (_: Exception) {
            false
        }
        _state.update {
            it.copy(
                phase = Phase.SignedOut(clientSaved = clientSaved),
                cards = emptyList(),
                missingDetails = 0,
                selected = emptySet(),
                dialog = null,
            )
        }
    }

    private fun changeFilter(change: (Filter) -> Filter) {
        _state.update {
            if (it.isImporting) {
                it
            } else {
                val next = it.copy(filter = change(it.filter))
                next.copy(selected = MeowmiMangaDexFollows.pruneSelection(next.selected, next.visibleCards))
            }
        }
    }

    /** The shelves a title may go to. Vault shelves are offered only while the Vault is unlocked. */
    private suspend fun shelves(): List<Shelf> {
        val vaultIds = shelfRepository.hiddenCategoryIds()
        val unlocked = vaultController.isUnlocked.value
        val named = getCategories.await()
            .filter { !it.isSystemCategory }
            .filter { unlocked || it.id !in vaultIds }
            .map { Shelf(categoryId = it.id, name = it.name, isVault = it.id in vaultIds) }
        return listOf(Shelf(categoryId = DEFAULT_CATEGORY_ID, name = "", isDefault = true)) + named
    }

    /** What went wrong; only the sanitized detail from [MangaDexException.ServerError] reaches the screen. */
    private fun problemOf(error: Exception): Problem {
        return when (error) {
            is MangaDexException.InvalidCredentials -> Problem.InvalidCredentials
            is MangaDexException.RateLimited -> Problem.RateLimited(error.retryAtEpochSeconds)
            is MangaDexException.ServerError -> Problem.Server(
                code = error.code,
                detail = error.detail?.takeIf { it.isNotBlank() },
            )
            is MangaDexException.BadResponse -> Problem.BadResponse
            is MangaDexException.SignInRequired -> Problem.InvalidCredentials
            is CredentialStoreException -> Problem.SecureStorage
            is IOException -> Problem.Network
            else -> Problem.Unexpected
        }
    }

    sealed interface Phase {
        data object Loading : Phase
        data object ExtensionMissing : Phase
        data class SignedOut(val clientSaved: Boolean) : Phase
        data object Ready : Phase
        data class Failed(val problem: Problem) : Phase
    }

    sealed interface Problem {
        data object InvalidCredentials : Problem
        data class RateLimited(val retryAtEpochSeconds: Long?) : Problem
        data class Server(val code: Int, val detail: String? = null) : Problem
        data object BadResponse : Problem
        data object Network : Problem
        data object SecureStorage : Problem
        data object Unexpected : Problem
    }

    @Immutable
    data class SourceInfo(val id: Long, val name: String, val lang: String)

    @Immutable
    data class Shelf(
        val categoryId: Long,
        val name: String,
        val isDefault: Boolean = false,
        val isVault: Boolean = false,
    )

    sealed interface Dialog {
        data class ChooseShelf(val shelves: List<Shelf>) : Dialog
    }

    @Immutable
    data class ImportResult(
        val added: Int,
        val alreadySaved: Int,
        val failed: Int,
        val shelf: Shelf?,
    )

    @Immutable
    data class State(
        val phase: Phase = Phase.Loading,
        val source: SourceInfo? = null,
        val cards: List<Card> = emptyList(),
        val missingDetails: Int = 0,
        val filter: Filter = Filter(),
        val selected: Set<String> = emptySet(),
        val isSigningIn: Boolean = false,
        val signInProblem: Problem? = null,
        val dialog: Dialog? = null,
        val isImporting: Boolean = false,
        val importResult: ImportResult? = null,
    ) {
        /** The cards on screen after the filter, the search and the hide-saved switch. */
        val visibleCards: List<Card> by lazy { MeowmiMangaDexFollows.filter(cards, filter) }
    }

    private companion object {
        /** The built-in shelf for titles with no shelf of their own. */
        const val DEFAULT_CATEGORY_ID = 0L
    }
}
