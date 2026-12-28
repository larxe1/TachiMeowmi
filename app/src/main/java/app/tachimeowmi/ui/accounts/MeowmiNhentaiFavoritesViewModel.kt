package app.tachimeowmi.ui.accounts

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import app.tachimeowmi.accounts.MeowmiNhentaiFavorites
import app.tachimeowmi.data.MeowmiShelfRepository
import app.tachimeowmi.data.MeowmiVaultController
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.service.SourceManager
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Shows the favorites of the user's nhentai account inside the unlocked Vault and copies the titles
 * the user picks into a Vault shelf. It only reads: nothing is changed on the website, and no local
 * title, download, bookmark or history entry is ever removed.
 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class MeowmiNhentaiFavoritesViewModel(
    private val sourceManager: SourceManager,
    private val getRemoteManga: GetRemoteManga,
    private val getManga: GetManga,
    private val getCategories: GetCategories,
    private val setMangaCategories: SetMangaCategories,
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags,
    private val updateManga: UpdateManga,
    private val shelfRepository: MeowmiShelfRepository,
    private val vaultController: MeowmiVaultController,
) : ViewModel() {

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    val isVaultUnlocked: StateFlow<Boolean> = vaultController.isUnlocked

    private var awaitingSignIn = false

    /**
     * The favorites pages. A new pager is built whenever the source or the reload counter changes, so
     * a reload always asks the website again instead of replaying a cached error.
     */
    val favoritesPagerFlow: StateFlow<Flow<PagingData<StateFlow<Manga>>>> = _state
        .map { (it.setup as? Setup.Ready) to it.reloadCount }
        .distinctUntilChanged()
        .map { (ready, _) ->
            if (ready == null) {
                emptyFlow()
            } else {
                Pager(PagingConfig(pageSize = PAGE_SIZE)) {
                    getRemoteManga(ready.sourceId, "", ready.filters)
                }.flow.map { pagingData ->
                    pagingData.map { manga ->
                        getManga.subscribe(manga.url, manga.source)
                            .map { it ?: manga }
                            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), manga)
                    }
                }
                    .cachedIn(viewModelScope)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyFlow())

    init {
        resolveSource()
    }

    fun resolveSource() {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(setup = Setup.Loading) }
            val sources = sourceManager.getOnlineSources()
            val pickedId = MeowmiNhentaiFavorites.pickSourceId(
                sources.map {
                    MeowmiNhentaiFavorites.SourceCandidate(
                        id = it.id,
                        lang = it.lang,
                        className = it::class.java.name,
                    )
                },
            )
            val source = sources.firstOrNull { it.id == pickedId }
            val setup = if (source == null) {
                Setup.ExtensionMissing
            } else {
                val filters = try {
                    MeowmiNhentaiFavorites.favoritesFilters(source.getFilterList())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (filters == null) {
                    Setup.FilterMissing
                } else {
                    Setup.Ready(sourceId = source.id, filters = filters)
                }
            }
            _state.update { it.copy(setup = setup, selected = emptyMap()) }
        }
    }

    fun reload() {
        _state.update { it.copy(reloadCount = it.reloadCount + 1, selected = emptyMap()) }
    }

    fun markAwaitingSignIn() {
        awaitingSignIn = true
    }

    /** Reloads once after the user comes back from the sign-in page. */
    fun reloadAfterSignIn() {
        if (!awaitingSignIn) return
        awaitingSignIn = false
        reload()
    }

    fun setViewingVaultSurface(active: Boolean) {
        vaultController.setViewingVaultSurface(active)
    }

    fun toggleSelection(manga: Manga) {
        if (manga.favorite || _state.value.isImporting) return
        _state.update {
            val selected = if (manga.id in it.selected) it.selected - manga.id else it.selected + (manga.id to manga)
            it.copy(selected = selected)
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selected = emptyMap()) }
    }

    fun openShelfPicker() {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(dialog = Dialog.ChooseShelf(vaultShelves())) }
        }
    }

    fun dismissDialog() {
        _state.update { it.copy(dialog = null) }
    }

    fun consumeImportResult() {
        _state.update { it.copy(importResult = null) }
    }

    /**
     * Copies the selected favorites into [categoryId], which must be a Vault shelf. The shelf is set
     * before the title is marked as saved, so a title never shows up outside the Vault, and a title
     * that is already in the library is left exactly as it is.
     */
    fun importSelected(categoryId: Long) {
        val targets = _state.value.selected.values.toList()
        if (targets.isEmpty() || _state.value.isImporting) return
        _state.update { it.copy(dialog = null, isImporting = true) }

        viewModelScope.launch(Dispatchers.IO) {
            val shelf = vaultShelves().firstOrNull { it.categoryId == categoryId }
            var added = 0
            var alreadySaved = 0
            var failed = 0

            if (shelf == null) {
                failed = targets.size
            } else {
                for (target in targets) {
                    try {
                        val current = getManga.await(target.id)
                        when {
                            current == null -> failed++
                            current.favorite -> alreadySaved++
                            else -> {
                                setMangaCategories.await(current.id, listOf(shelf.categoryId))
                                setMangaDefaultChapterFlags.await(current)
                                updateManga.await(MangaUpdate(current.id) { favoriteAt = Clock.System.now() })
                                added++
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed++
                    }
                }
            }

            _state.update {
                it.copy(
                    isImporting = false,
                    selected = emptyMap(),
                    importResult = ImportResult(
                        added = added,
                        alreadySaved = alreadySaved,
                        failed = failed,
                        shelfName = shelf?.name.orEmpty(),
                    ),
                )
            }
        }
    }

    private suspend fun vaultShelves(): List<VaultShelf> {
        val hiddenIds = shelfRepository.hiddenCategoryIds()
        return getCategories.await()
            .filter { !it.isSystemCategory && it.id in hiddenIds }
            .map { VaultShelf(categoryId = it.id, name = it.name) }
    }

    sealed interface Setup {
        data object Loading : Setup
        data object ExtensionMissing : Setup
        data object FilterMissing : Setup
        data class Ready(val sourceId: Long, val filters: FilterList) : Setup
    }

    @Immutable
    data class VaultShelf(val categoryId: Long, val name: String)

    sealed interface Dialog {
        data class ChooseShelf(val shelves: List<VaultShelf>) : Dialog
    }

    @Immutable
    data class ImportResult(
        val added: Int,
        val alreadySaved: Int,
        val failed: Int,
        val shelfName: String,
    )

    @Immutable
    data class State(
        val setup: Setup = Setup.Loading,
        val reloadCount: Int = 0,
        val selected: Map<Long, Manga> = emptyMap(),
        val dialog: Dialog? = null,
        val isImporting: Boolean = false,
        val importResult: ImportResult? = null,
    )

    private companion object {
        const val PAGE_SIZE = 25
    }
}
