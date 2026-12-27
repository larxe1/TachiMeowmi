package eu.kanade.presentation.more.settings.screen.browse

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.extension.MeowmiKnownStores
import app.tachimeowmi.extension.MeowmiStoreOverlap
import app.tachimeowmi.extension.StoreOverlapInfo
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.domain.extension.interactor.FetchExtensionStore
import mihon.domain.extension.interactor.GetExtensionStores
import mihon.domain.extension.interactor.RemoveExtensionStore
import mihon.domain.extension.interactor.SaveExtensionStore
import mihon.domain.extension.interactor.UpdateExtensionStores
import mihon.domain.extension.model.ExtensionStore
import kotlin.time.Duration.Companion.seconds

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class ExtensionStoresViewModel(
    private val getExtensionStores: GetExtensionStores,
    private val fetchExtensionStore: FetchExtensionStore,
    private val saveExtensionStore: SaveExtensionStore,
    private val removeExtensionStore: RemoveExtensionStore,
    private val updateExtensionStores: UpdateExtensionStores,
    private val sourcePreferences: SourcePreferences,
    private val extensionManager: ExtensionManager,
) : ViewModel() {

    private val dialog = MutableStateFlow<ExtensionStoreDialog?>(null)

    private val catalogInputs = combine(
        getExtensionStores.subscribe(),
        sourcePreferences.extensionStorePriority.changes(),
        extensionManager.availableExtensionsFlow,
    ) { stores, savedPriority, available ->
        CatalogInputs(
            stores = stores,
            savedPriority = savedPriority,
            available = available,
        )
    }

    private val installedAndDialog = combine(
        extensionManager.loadedExtensionsFlow,
        extensionManager.notLoadedExtensionsFlow,
        dialog,
    ) { loaded, notLoaded, dialog ->
        InstalledAndDialog(
            installed = loaded + notLoaded,
            dialog = dialog,
        )
    }

    val state: StateFlow<ExtensionStoreScreenState> = combine(
        catalogInputs,
        installedAndDialog,
    ) { catalog, installedAndDialog ->
        val orderedStores = MeowmiStoreOverlap.sortStoresByPriority(
            catalog.stores,
            catalog.savedPriority,
        )
        val overlapsBySigningKey = MeowmiStoreOverlap.computeStoreOverlaps(
            orderedStores,
            catalog.available,
        )
        val installedCountByIndexUrl = orderedStores.associate { store ->
            store.indexUrl to MeowmiStoreOverlap.countInstalledOrphanedOnRemoval(
                storeToRemove = store,
                allStores = orderedStores,
                installed = installedAndDialog.installed,
            )
        }
        ExtensionStoreScreenState.Success(
            stores = orderedStores,
            dialog = installedAndDialog.dialog,
            overlapsBySigningKey = overlapsBySigningKey,
            installedCountByIndexUrl = installedCountByIndexUrl,
        )
    }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), ExtensionStoreScreenState.Loading)

    /**
     * Fetches and adds a new store to the database if its publisher key is not already present.
     *
     * @param baseUrl The index URL of the store to add.
     */
    fun createRepo(baseUrl: String) {
        val trimmedUrl = baseUrl.trim()
        viewModelScope.launch(Dispatchers.IO) {
            dialog.update {
                when (it) {
                    is ExtensionStoreDialog.Create -> it.copy(
                        processing = true,
                        errorMessage = null,
                        samePublisherName = null,
                    )
                    is ExtensionStoreDialog.Confirm -> it.copy(
                        processing = true,
                        errorMessage = null,
                        samePublisherName = null,
                    )
                    else -> it
                }
            }
            fetchExtensionStore(trimmedUrl)
                .onSuccess { fetched ->
                    val existing = getExtensionStores.get()
                    val match = MeowmiStoreOverlap.findSamePublisherStore(existing, fetched.signingKey)
                    if (match != null) {
                        dialog.update {
                            when (it) {
                                is ExtensionStoreDialog.Create -> it.copy(
                                    processing = false,
                                    errorMessage = null,
                                    samePublisherName = match.name,
                                )
                                is ExtensionStoreDialog.Confirm -> it.copy(
                                    processing = false,
                                    errorMessage = null,
                                    samePublisherName = match.name,
                                )
                                else -> it
                            }
                        }
                    } else {
                        saveExtensionStore(fetched)
                        val updatedPriority = MeowmiStoreOverlap.appendStoreToPriority(
                            stores = existing + fetched,
                            savedPriority = sourcePreferences.extensionStorePriority.get(),
                            newSigningKey = fetched.signingKey,
                        )
                        sourcePreferences.extensionStorePriority.set(updatedPriority)
                        extensionManager.findAvailableExtensions()
                        dismissDialog()
                    }
                }
                .onFailure { throwable ->
                    dialog.update {
                        when (it) {
                            is ExtensionStoreDialog.Create -> it.copy(
                                processing = false,
                                errorMessage = throwable.message ?: "unknown error",
                                samePublisherName = null,
                            )
                            is ExtensionStoreDialog.Confirm -> it.copy(
                                processing = false,
                                errorMessage = throwable.message ?: "unknown error",
                                samePublisherName = null,
                            )
                            else -> it
                        }
                    }
                }
        }
    }

    /**
     * Clears transient fetch or same-publisher errors when the user edits the URL input.
     */
    fun clearDialogError() {
        dialog.update {
            when (it) {
                is ExtensionStoreDialog.Create -> if (it.errorMessage != null || it.samePublisherName != null) {
                    it.copy(errorMessage = null, samePublisherName = null)
                } else {
                    it
                }
                else -> it
            }
        }
    }

    /**
     * Refreshes information for each repository.
     */
    fun refreshRepos() {
        viewModelScope.launch(Dispatchers.IO) {
            updateExtensionStores()
        }
    }

    /**
     * Deletes the given repo from the database and prunes saved store priority.
     */
    fun deleteRepo(baseUrl: String) {
        viewModelScope.launch(Dispatchers.IO) {
            removeExtensionStore(baseUrl)
            val remaining = getExtensionStores.get()
            val prunedPriority = MeowmiStoreOverlap.prunePriority(
                remainingStores = remaining,
                savedPriority = sourcePreferences.extensionStorePriority.get(),
            )
            sourcePreferences.extensionStorePriority.set(prunedPriority)
            extensionManager.findAvailableExtensions()
        }
    }

    fun moveStoreUp(store: ExtensionStore) = moveStore(store, -1)

    fun moveStoreDown(store: ExtensionStore) = moveStore(store, +1)

    private fun moveStore(store: ExtensionStore, direction: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val orderedStores = MeowmiStoreOverlap.sortStoresByPriority(
                stores = getExtensionStores.get(),
                savedPriority = sourcePreferences.extensionStorePriority.get(),
            )
            val orderedKeys = orderedStores
                .map { MeowmiKnownStores.normalizeSigningKey(it.signingKey) }
                .filter { it.isNotEmpty() }
                .distinct()
            val updatedKeys = MeowmiStoreOverlap.moveStoreKey(orderedKeys, store.signingKey, direction)
                ?: return@launch
            sourcePreferences.extensionStorePriority.set(updatedKeys)
            sourcePreferences.extensionStorePriorityCustomized.set(true)
        }
    }

    fun addFromDeeplink(storeIndexUrl: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val alreadyExists = getExtensionStores.get().any { it.indexUrl == storeIndexUrl }
            dialog.update { ExtensionStoreDialog.Confirm(url = storeIndexUrl, alreadyExists = alreadyExists) }
        }
    }

    fun showDialog(dialog: ExtensionStoreDialog) {
        this.dialog.update { dialog }
    }

    fun dismissDialog() {
        dialog.update { null }
    }

    private data class CatalogInputs(
        val stores: List<ExtensionStore>,
        val savedPriority: List<String>,
        val available: List<Extension.Available>,
    )

    private data class InstalledAndDialog(
        val installed: List<Extension.Installed>,
        val dialog: ExtensionStoreDialog?,
    )
}

sealed class ExtensionStoreDialog {
    data class Create(
        val processing: Boolean = false,
        val errorMessage: String? = null,
        val samePublisherName: String? = null,
    ) : ExtensionStoreDialog()

    data class Delete(val store: ExtensionStore) : ExtensionStoreDialog()

    data class Confirm(
        val url: String,
        val alreadyExists: Boolean = false,
        val processing: Boolean = false,
        val errorMessage: String? = null,
        val samePublisherName: String? = null,
    ) : ExtensionStoreDialog()
}

sealed class ExtensionStoreScreenState {

    @Immutable
    data object Loading : ExtensionStoreScreenState()

    @Immutable
    data class Success(
        val stores: List<ExtensionStore>,
        val dialog: ExtensionStoreDialog? = null,
        val overlapsBySigningKey: Map<String, List<StoreOverlapInfo>> = emptyMap(),
        val installedCountByIndexUrl: Map<String, Int> = emptyMap(),
    ) : ExtensionStoreScreenState() {

        val isEmpty: Boolean
            get() = stores.isEmpty()
    }
}
