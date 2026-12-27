package eu.kanade.tachiyomi.ui.browse.extension

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.data.MeowmiSourceHealthTracker
import app.tachimeowmi.data.SourceHealthRecord
import app.tachimeowmi.data.SourceHealthStatus
import app.tachimeowmi.extension.AvailableRowMeta
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.extension.interactor.GetExtensionsByType
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.domain.extension.model.ContentWarning
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class ExtensionsViewModel(
    private val preferences: SourcePreferences,
    basePreferences: BasePreferences,
    private val extensionManager: ExtensionManager,
    private val getExtensions: GetExtensionsByType,
    private val context: Context,
    private val meowmiSourceHealthTracker: MeowmiSourceHealthTracker,
    private val sourceManager: SourceManager,
    private val getLibraryManga: GetLibraryManga,
) : ViewModel() {

    private val currentDownloads = MutableStateFlow<Map<String, InstallStep>>(hashMapOf())
    private val latestOfferMeta = MutableStateFlow<Map<String, AvailableRowMeta>>(emptyMap())

    // Public so BrowseTab's search bar can observe it without subscribing to the whole state.
    val searchQuery: StateFlow<String?>
        field = MutableStateFlow(null)

    // Public so the tab badge can observe it without subscribing to the whole state.
    val updatesCount = preferences.extensionUpdatesCount.changes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), 0)

    private val isRefreshing = MutableStateFlow(false)
    private val isProbingHealth = MutableStateFlow(false)
    private val probeProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    private val contentFilter = MutableStateFlow(ExtensionContentFilter.ALL)
    private val installedSort = MutableStateFlow(InstalledExtensionSort.ALPHABETICAL)

    private val libraryCountBySourceId = getLibraryManga.subscribe()
        .map { list -> list.groupingBy { it.manga.source }.eachCount() }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), emptyMap())

    private val filterSortState = combine(
        contentFilter,
        installedSort,
        meowmiSourceHealthTracker.healthFlow,
        libraryCountBySourceId,
    ) { filter, sort, healthMap, libraryCounts ->
        FilterSortState(
            contentFilter = filter,
            installedSort = sort,
            healthMap = healthMap,
            libraryCountBySourceId = libraryCounts,
        )
    }

    private fun extensionMapper(
        downloads: Map<String, InstallStep>,
        offerMetaMap: Map<String, AvailableRowMeta>,
    ): (Extension) -> ExtensionUiModel.Item = { ext ->
        if (ext is Extension.Available) {
            val meta = offerMetaMap[ext.pkgName]
            val downloadKey = meta?.basePkgName ?: ext.pkgName
            ExtensionUiModel.Item(
                extension = ext,
                installStep = downloads[downloadKey] ?: InstallStep.Idle,
                offerMeta = meta,
            )
        } else {
            ExtensionUiModel.Item(
                extension = ext,
                installStep = downloads[ext.pkgName] ?: InstallStep.Idle,
                offerMeta = null,
            )
        }
    }

    @Suppress("LocalVariableName")
    private val items = combine(
        searchQuery
            // No query is the common case on every open, so don't delay it
            .debounce { if (it.isNullOrEmpty()) Duration.ZERO else 0.25.seconds }
            .map { rawQuery ->
                val query = rawQuery ?: ""
                query to searchQueryPredicate(query)
            },
        currentDownloads,
        getExtensions.subscribeWithOfferMeta().onEach { latestOfferMeta.value = it.offerMetaByRowKey },
        filterSortState,
    ) { (rawQuery, predicate), downloads, extensionsWithMeta, filterSort ->
        val (_updates, _loaded, _available, _notLoaded) = extensionsWithMeta.extensions
        val offerMetaMap = extensionsWithMeta.offerMetaByRowKey
        val subqueries = parseSearchSubqueries(rawQuery)
        val mapper = extensionMapper(downloads, offerMetaMap)
        val contentPredicate: (Extension) -> Boolean = { ext ->
            val offerMeta = if (ext is Extension.Available) offerMetaMap[ext.pkgName] else null
            val matchesSearch = predicate(ext) || (
                ext is Extension.Available &&
                    offerMeta != null &&
                    matchesOfferSubqueries(ext, offerMeta, subqueries)
                )
            val warning = if (ext is Extension.Available && offerMeta != null) {
                offerMeta.strictestWarning
            } else {
                ext.contentWarning
            }
            matchesSearch && matchesContentWarningFilter(warning, filterSort.contentFilter)
        }
        buildMap {
            val updates = _updates.filter(contentPredicate).map(mapper)
            if (updates.isNotEmpty()) {
                put(ExtensionUiModel.Header.Resource(MR.strings.ext_updates_pending), updates)
            }

            val notLoaded = _notLoaded.filter(contentPredicate).map(mapper)
            if (notLoaded.isNotEmpty()) {
                put(ExtensionUiModel.Header.Resource(MR.strings.ext_not_loaded), notLoaded)
            }

            val loaded = sortInstalledExtensions(
                extensions = _loaded.filter(contentPredicate),
                sort = filterSort.installedSort,
                healthMap = filterSort.healthMap,
                libraryCountBySourceId = filterSort.libraryCountBySourceId,
            ).map(mapper)
            if (loaded.isNotEmpty()) {
                put(ExtensionUiModel.Header.Resource(MR.strings.ext_installed), loaded)
            }

            val languagesWithExtensions = _available
                .filter(contentPredicate)
                .groupBy { it.lang }
                .toSortedMap(LocaleHelper.comparator)
                .map { (lang, exts) ->
                    ExtensionUiModel.Header.Text(LocaleHelper.getSourceDisplayName(lang, context)) to
                        exts.map(mapper)
                }
            if (languagesWithExtensions.isNotEmpty()) {
                putAll(languagesWithExtensions)
            }
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), null)

    private val healthState = combine(
        meowmiSourceHealthTracker.healthFlow,
        isProbingHealth,
        probeProgress,
    ) { healthMap, isProbing, progress ->
        HealthState(
            healthMap = healthMap,
            isProbingHealth = isProbing,
            probeProgress = progress,
        )
    }

    private val preferenceState = combine(
        preferences.extensionUpdatesCount.changes(),
        basePreferences.extensionInstaller.changes(),
        preferences.enabledContentWarnings.changes(),
        contentFilter,
        installedSort,
    ) { updates, installer, enabledWarnings, filter, sort ->
        PreferenceState(
            updates = updates,
            installer = installer,
            enabledContentWarnings = enabledWarnings,
            contentFilter = filter,
            installedSort = sort,
        )
    }

    val state: StateFlow<State> = combine(
        items,
        searchQuery,
        isRefreshing,
        preferenceState,
        combine(healthState, libraryCountBySourceId) { health, libraryCounts -> health to libraryCounts },
    ) { items, searchQuery, isRefreshing, prefs, (health, libraryCounts) ->
        State(
            isLoading = items == null,
            isRefreshing = isRefreshing,
            items = items.orEmpty(),
            updates = prefs.updates,
            installer = prefs.installer,
            searchQuery = searchQuery,
            healthMap = health.healthMap,
            isProbingHealth = health.isProbingHealth,
            probeProgress = health.probeProgress,
            contentFilter = prefs.contentFilter,
            installedSort = prefs.installedSort,
            enabledContentWarnings = prefs.enabledContentWarnings,
            libraryCountBySourceId = libraryCounts,
        )
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), State())

    init {

        viewModelScope.launch(Dispatchers.IO) { findAvailableExtensions() }
    }

    fun checkInstalledSources() {
        if (isProbingHealth.value) return
        viewModelScope.launch(Dispatchers.IO) {
            isProbingHealth.update { true }
            probeProgress.update { 0 to 0 }
            try {
                meowmiSourceHealthTracker.probeInstalledSources(sourceManager) { done, total ->
                    probeProgress.update { done to total }
                }
            } finally {
                isProbingHealth.update { false }
                probeProgress.update { null }
            }
        }
    }

    fun searchQueryPredicate(query: String): (Extension) -> Boolean {
        val subqueries = parseSearchSubqueries(query)

        if (subqueries.isEmpty()) return { true }

        return { extension ->
            subqueries.any { subquery ->
                if (extension.name.contains(subquery, ignoreCase = true)) return@any true

                when (extension) {
                    is Extension.Loaded -> extension.sources.any { source ->
                        source.name.contains(subquery, ignoreCase = true) ||
                            (source as? HttpSource)?.getHomeUrl()?.contains(subquery, ignoreCase = true) == true ||
                            source.id == subquery.toLongOrNull()
                    }

                    is Extension.Available -> extension.sources.any {
                        it.name.contains(subquery, ignoreCase = true) ||
                            it.baseUrl.contains(subquery, ignoreCase = true) ||
                            it.id == subquery.toLongOrNull()
                    }

                    else -> false
                }
            }
        }
    }

    fun search(query: String?) {
        searchQuery.update { query }
    }

    fun setContentFilter(filter: ExtensionContentFilter) {
        contentFilter.update { filter }
    }

    fun setInstalledSort(sort: InstalledExtensionSort) {
        installedSort.update { sort }
    }

    fun updateAllExtensions() {
        viewModelScope.launch(Dispatchers.IO) {
            state.value.items.values.flatten()
                .map { it.extension }
                .filterIsInstance<Extension.Installed>()
                .filter { it.hasUpdate }
                .forEach(::updateExtension)
        }
    }

    fun installExtension(extension: Extension.Available) {
        val target = latestOfferMeta.value[extension.pkgName]?.preferredOffer ?: extension
        viewModelScope.launch(Dispatchers.IO) {
            extensionManager.installExtension(target).collectToInstallUpdate(target)
        }
    }

    fun installExtensionOffer(offer: Extension.Available) {
        viewModelScope.launch(Dispatchers.IO) {
            extensionManager.installExtension(offer).collectToInstallUpdate(offer)
        }
    }

    fun updateExtension(extension: Extension.Installed) {
        viewModelScope.launch(Dispatchers.IO) {
            extensionManager.updateExtension(extension).collectToInstallUpdate(extension)
        }
    }

    fun cancelInstallUpdateExtension(extension: Extension) {
        val target = if (extension is Extension.Available) {
            latestOfferMeta.value[extension.pkgName]?.preferredOffer ?: extension
        } else {
            extension
        }
        extensionManager.cancelInstallUpdateExtension(target)
        removeDownloadState(target)
    }

    private fun addDownloadState(extension: Extension, installStep: InstallStep) {
        currentDownloads.update { it + Pair(extension.pkgName, installStep) }
    }

    private fun removeDownloadState(extension: Extension) {
        currentDownloads.update { it - extension.pkgName }
    }

    private suspend fun Flow<InstallStep>.collectToInstallUpdate(extension: Extension) =
        this
            .onEach { installStep -> addDownloadState(extension, installStep) }
            .takeWhile { installStep -> installStep != InstallStep.Installed }
            .onCompletion { removeDownloadState(extension) }
            .collect()

    fun uninstallExtension(extension: Extension.Installed) {
        extensionManager.uninstallExtension(extension)
    }

    fun findAvailableExtensions() {
        viewModelScope.launch(Dispatchers.IO) {
            isRefreshing.update { true }

            extensionManager.findAvailableExtensions()

            // Fake slower refresh so it doesn't seem like it's not doing anything
            delay(1.seconds)

            isRefreshing.update { false }
        }
    }

    fun trustExtension(extension: Extension.NotLoaded) {
        extensionManager.trust(extension)
    }

    private data class FilterSortState(
        val contentFilter: ExtensionContentFilter,
        val installedSort: InstalledExtensionSort,
        val healthMap: Map<Long, SourceHealthRecord>,
        val libraryCountBySourceId: Map<Long, Int>,
    )

    private data class PreferenceState(
        val updates: Int,
        val installer: BasePreferences.ExtensionInstaller,
        val enabledContentWarnings: Set<ContentWarning>,
        val contentFilter: ExtensionContentFilter,
        val installedSort: InstalledExtensionSort,
    )

    private data class HealthState(
        val healthMap: Map<Long, SourceHealthRecord>,
        val isProbingHealth: Boolean,
        val probeProgress: Pair<Int, Int>?,
    )

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val isRefreshing: Boolean = false,
        val items: ItemGroups = mutableMapOf(),
        val updates: Int = 0,
        val installer: BasePreferences.ExtensionInstaller? = null,
        val searchQuery: String? = null,
        val healthMap: Map<Long, SourceHealthRecord> = emptyMap(),
        val isProbingHealth: Boolean = false,
        val probeProgress: Pair<Int, Int>? = null,
        val contentFilter: ExtensionContentFilter = ExtensionContentFilter.ALL,
        val installedSort: InstalledExtensionSort = InstalledExtensionSort.ALPHABETICAL,
        val enabledContentWarnings: Set<ContentWarning> = setOf(ContentWarning.SAFE),
        val libraryCountBySourceId: Map<Long, Int> = emptyMap(),
    ) {
        val isEmpty = items.isEmpty()
    }
}

enum class ExtensionContentFilter {
    ALL,
    SFW,
    MIXED,
    NSFW,
}

enum class InstalledExtensionSort {
    ALPHABETICAL,
    FASTEST,
    HEALTHIEST,
    MOST_IN_LIBRARY,
}

internal fun matchesContentFilter(
    extension: Extension,
    filter: ExtensionContentFilter,
): Boolean = matchesContentWarningFilter(extension.contentWarning, filter)

private fun matchesContentWarningFilter(
    warning: ContentWarning,
    filter: ExtensionContentFilter,
): Boolean = when (filter) {
    ExtensionContentFilter.ALL -> true
    ExtensionContentFilter.SFW -> warning == ContentWarning.SAFE
    ExtensionContentFilter.MIXED -> warning == ContentWarning.MIXED
    ExtensionContentFilter.NSFW -> warning == ContentWarning.NSFW
}

private fun parseSearchSubqueries(query: String): List<String> = query.split(",")
    .map { it.trim() }
    .filterNot { it.isBlank() }

private fun matchesOfferSubqueries(
    ext: Extension.Available,
    offerMeta: AvailableRowMeta,
    subqueries: List<String>,
): Boolean {
    if (subqueries.isEmpty()) return false
    val rowSourceIds = ext.sources.mapTo(HashSet()) { it.id }
    return subqueries.any { subquery ->
        val idQuery = subquery.toLongOrNull()
        offerMeta.allOffers.any { offer ->
            val isSingleSourceOffer = offer.sources.size == 1
            val singleSourceMatchesRow = isSingleSourceOffer &&
                offer.sources.single().let { it.id in rowSourceIds || it.lang == ext.lang }
            (singleSourceMatchesRow && offer.name.contains(subquery, ignoreCase = true)) ||
                offer.sources.any { source ->
                    val matchesRow = source.id in rowSourceIds ||
                        (isSingleSourceOffer && source.lang == ext.lang)
                    matchesRow && (
                        source.name.contains(subquery, ignoreCase = true) ||
                            source.baseUrl.contains(subquery, ignoreCase = true) ||
                            (idQuery != null && source.id == idQuery)
                        )
                }
        }
    }
}

internal fun sortInstalledExtensions(
    extensions: List<Extension.Loaded>,
    sort: InstalledExtensionSort,
    healthMap: Map<Long, SourceHealthRecord>,
    libraryCountBySourceId: Map<Long, Int>,
): List<Extension.Loaded> {
    val byName = compareBy<Extension.Loaded, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
    val comparator = when (sort) {
        InstalledExtensionSort.ALPHABETICAL -> compareBy<Extension.Loaded> { !it.isObsolete }.then(byName)
        InstalledExtensionSort.FASTEST -> compareByDescending<Extension.Loaded> { ext ->
            ext.maxSpeedKbps(healthMap)
        }
            .thenBy { ext -> ext.bestHealthRank(healthMap) }
            .then(byName)
        InstalledExtensionSort.HEALTHIEST -> compareBy<Extension.Loaded> { ext ->
            ext.bestHealthRank(healthMap)
        }
            .thenByDescending { ext -> ext.maxSpeedKbps(healthMap) }
            .then(byName)
        InstalledExtensionSort.MOST_IN_LIBRARY -> compareByDescending<Extension.Loaded> { ext ->
            ext.sources.sumOf { libraryCountBySourceId[it.id] ?: 0 }
        }
            .then(byName)
    }
    return extensions.sortedWith(comparator)
}

private fun Extension.Loaded.maxSpeedKbps(healthMap: Map<Long, SourceHealthRecord>): Int =
    sources.maxOfOrNull { healthMap[it.id]?.avgSpeedKbps ?: 0 } ?: 0

private fun Extension.Loaded.bestHealthRank(healthMap: Map<Long, SourceHealthRecord>): Int =
    sources.minOfOrNull { source ->
        when (healthMap[source.id]?.status) {
            SourceHealthStatus.HEALTHY -> 0
            null -> 1
            SourceHealthStatus.CLOUDFLARE -> 2
            SourceHealthStatus.THROTTLED -> 3
            SourceHealthStatus.DEAD -> 4
        }
    } ?: 1

typealias ItemGroups = Map<ExtensionUiModel.Header, List<ExtensionUiModel.Item>>

object ExtensionUiModel {
    sealed interface Header {
        data class Resource(val textRes: StringResource) : Header
        data class Text(val text: String) : Header
    }

    data class Item(
        val extension: Extension,
        val installStep: InstallStep,
        val offerMeta: AvailableRowMeta? = null,
    )
}
