package app.tachimeowmi.ui.discover

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga

internal data class DiscoverState(
    val scope: CatalogScope? = null,
    val settings: DiscoverSettings = DiscoverSettings(),
    val selected: Set<Long> = emptySet(),
    val similar: List<Match> = emptyList(),
    val request: DiscoveryRequest? = null,
    val page: FeedPage? = null,
    val relations: List<Relation>? = null,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

@AssistedInject
class DiscoverViewModel(
    @Assisted private val seedId: Long?,
    private val catalog: DiscoverCatalog,
) : ViewModel() {
    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(seedId: Long?): DiscoverViewModel
    }

    private val current = MutableStateFlow(DiscoverState())
    internal val state = current.asStateFlow()
    private var requestJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                val settings = withContext(Dispatchers.IO) { catalog.settings() }
                combine(catalog.scope(seedId), settings) { scope, choices ->
                    val library = scope.library
                    val seed = scope.seed
                    val similar = if (seed == null) {
                        emptyList()
                    } else {
                        rankMatches(listOf(seed), library.visible) {
                            titleKey(it.title) == titleKey(seed.title)
                        }.take(8)
                    }
                    DiscoverState(
                        scope = scope,
                        settings = choices.copy(
                            searches = choices.searches.filter {
                                library.allowsTitle(it.query) && library.allowsTitle(it.name)
                            },
                        ),
                        selected = choices.selection(scope.sources.keys),
                        similar = similar,
                    )
                }.flowOn(Dispatchers.IO).collect {
                    // Access changes invalidate both pending requests and already displayed covers.
                    requestJob?.cancel()
                    current.value = it
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                requestJob?.cancel()
                current.value = DiscoverState(failed = true)
            }
        }
    }

    internal fun select(sources: Set<Long>) = save { it.copy(selected = sources) }

    internal fun edit(previous: SavedSearch?, replacement: SavedSearch?) = save {
        it.replace(previous, replacement)
    }

    private fun save(transform: (DiscoverSettings) -> DiscoverSettings) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { catalog.update(transform) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                current.value = current.value.copy(failed = true)
            }
        }
    }

    internal fun run(request: DiscoveryRequest) {
        val before = current.value
        val scope = before.scope ?: return
        if (scope.incognito || (seedId != null && scope.seed == null)) return
        fetch(before.copy(request = request, page = null)) {
            val page = withContext(Dispatchers.IO) { catalog.load(scope, request) }
            current.value.copy(page = page)
        }
    }

    internal fun findRelations() {
        val id = seedId ?: return
        fetch(current.value.copy(request = null, page = null, relations = null)) {
            val results = withContext(Dispatchers.IO) { catalog.relations(id) }
            current.value.copy(relations = results)
        }
    }

    private fun fetch(initial: DiscoverState, block: suspend () -> DiscoverState) {
        requestJob?.cancel()
        current.value = initial.copy(loading = true, failed = false)
        requestJob = viewModelScope.launch {
            try {
                current.value = block().copy(loading = false)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                current.value = current.value.copy(loading = false, failed = true)
            }
        }
    }

    internal suspend fun open(manga: Manga): Long? = try {
        withContext(Dispatchers.IO) { catalog.open(manga) }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        current.value = current.value.copy(failed = true)
        null
    }
}
