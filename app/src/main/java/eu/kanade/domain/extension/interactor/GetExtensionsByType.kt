package eu.kanade.domain.extension.interactor

import app.tachimeowmi.extension.AvailableRowMeta
import app.tachimeowmi.extension.MeowmiStoreOverlap
import dev.zacsweers.metro.Inject
import eu.kanade.domain.extension.model.Extensions
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import mihon.domain.extension.model.ContentWarning

data class ExtensionsWithOfferMeta(
    val extensions: Extensions,
    val offerMetaByRowKey: Map<String, AvailableRowMeta>,
)

@Inject
class GetExtensionsByType(
    private val preferences: SourcePreferences,
    private val extensionManager: ExtensionManager,
) {

    fun subscribe(): Flow<Extensions> = subscribeWithOfferMeta().map { it.extensions }

    fun subscribeWithOfferMeta(): Flow<ExtensionsWithOfferMeta> {
        val filterPrefsFlow = combine(
            preferences.enabledLanguages.changes(),
            preferences.enabledContentWarnings.changes(),
            preferences.extensionStorePriority.changes(),
        ) { langs, warnings, priority ->
            FilterPrefs(
                enabledLanguages = langs,
                enabledContentWarnings = warnings,
                storePriority = priority,
            )
        }

        return combine(
            filterPrefsFlow,
            extensionManager.loadedExtensionsFlow,
            extensionManager.notLoadedExtensionsFlow,
            extensionManager.availableExtensionsFlow,
        ) { prefs, _loaded, _notLoaded, _available ->
            val byName = compareBy<Extension, String>(String.CASE_INSENSITIVE_ORDER) { it.name }

            val (loadedUpdates, loaded) = _loaded.partition { it.hasUpdate }
            val (notLoadedUpdates, notLoaded) = _notLoaded.partition { it.hasUpdate }

            val updates = (loadedUpdates + notLoadedUpdates).sortedWith(byName)

            val installedPkgNames = (_loaded + _notLoaded).mapTo(HashSet()) { it.pkgName }
            val entries = MeowmiStoreOverlap.buildAvailableEntries(
                available = _available,
                installedPkgNames = installedPkgNames,
                enabledLanguages = prefs.enabledLanguages,
                enabledContentWarnings = prefs.enabledContentWarnings,
                priorityOrder = prefs.storePriority,
            )

            ExtensionsWithOfferMeta(
                extensions = Extensions(
                    updates = updates,
                    loaded = loaded.sortedWith(compareBy<Extension.Loaded> { !it.isObsolete }.then(byName)),
                    available = entries.map { it.displayExtension },
                    notLoaded = notLoaded.sortedWith(byName),
                ),
                offerMetaByRowKey = entries.associate { it.displayExtension.pkgName to it.meta },
            )
        }
    }

    private data class FilterPrefs(
        val enabledLanguages: Set<String>,
        val enabledContentWarnings: Set<ContentWarning>,
        val storePriority: List<String>,
    )
}
