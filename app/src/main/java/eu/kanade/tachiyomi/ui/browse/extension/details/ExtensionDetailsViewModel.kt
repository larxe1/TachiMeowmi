package eu.kanade.tachiyomi.ui.browse.extension.details

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.extension.MeowmiKnownStores
import app.tachimeowmi.extension.MeowmiStoreOverlap
import app.tachimeowmi.extension.SwitchStoreTarget
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.extension.interactor.ExtensionSourceItem
import eu.kanade.domain.extension.interactor.GetExtensionSources
import eu.kanade.domain.source.interactor.ToggleIncognito
import eu.kanade.domain.source.interactor.ToggleSource
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.interactor.GetLibraryManga
import kotlin.time.Duration.Companion.seconds

@AssistedInject
class ExtensionDetailsViewModel(
    @Assisted private val pkgName: String,
    private val context: Context,
    private val network: NetworkHelper,
    private val extensionManager: ExtensionManager,
    private val getExtensionSources: GetExtensionSources,
    private val getLibraryManga: GetLibraryManga,
    private val toggleSource: ToggleSource,
    private val toggleIncognito: ToggleIncognito,
    private val preferences: SourcePreferences,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(pkgName: String): ExtensionDetailsViewModel
    }

    private val switchStoreState = MutableStateFlow<SwitchStoreState>(SwitchStoreState.Idle)
    private var switchJob: Job? = null

    private val libraryCountBySourceId: Flow<Map<Long, Int>> = getLibraryManga.subscribe()
        .map { list -> list.groupingBy { it.manga.source }.eachCount() }
        .distinctUntilChanged()

    private val loadedExtensionFlow: Flow<Extension.Loaded?> = extensionManager.loadedExtensionsFlow
        .map { it.firstOrNull { extension -> extension.pkgName == pkgName } }
        .distinctUntilChanged()

    private val baseState: Flow<BaseSuccess?> = loadedExtensionFlow
        .flatMapLatest { extension ->
            if (extension == null) return@flatMapLatest flowOf(null)
            combine(
                subscribeToSources(extension),
                preferences.incognitoExtensions.changes().map { pkgName in it }.distinctUntilChanged(),
                extensionManager.availableExtensionsFlow,
                libraryCountBySourceId,
                preferences.extensionStorePriority.changes(),
            ) { sources, isIncognito, available, libraryCounts, priorityOrder ->
                val switchTargets = MeowmiStoreOverlap.findSwitchStoreTargets(
                    installed = extension,
                    available = available,
                    libraryCountBySourceId = libraryCounts,
                    priorityOrder = priorityOrder,
                )
                BaseSuccess(
                    extension = extension,
                    isIncognito = isIncognito,
                    sources = sources,
                    switchTargets = switchTargets,
                )
            }
        }

    val state: StateFlow<State> = combine(baseState, switchStoreState) { base, switchState ->
        when {
            base != null -> State.Success(
                extension = base.extension,
                isIncognito = base.isIncognito,
                sources = base.sources,
                switchTargets = base.switchTargets,
                switchStoreState = switchState,
            )
            switchState.isActive -> State.Switching(
                pkgName = pkgName,
                switchStoreState = switchState,
            )
            else -> State.Uninstalled
        }
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5.seconds), State.Loading)

    private val successState: State.Success?
        get() = state.value as? State.Success

    private fun subscribeToSources(extension: Extension.Loaded): Flow<List<ExtensionSourceItem>> {
        return getExtensionSources.subscribe(extension)
            .map {
                it.sortedWith(
                    compareBy(
                        { !it.enabled },
                        { item ->
                            item.source.name.takeIf { item.labelAsName }
                                ?: LocaleHelper.getSourceDisplayName(item.source.lang, context).lowercase()
                        },
                    ),
                )
            }
            .catch { throwable ->
                logcat(LogPriority.ERROR, throwable)
                emit(listOf())
            }
    }

    fun clearCookies() {
        val extension = successState?.extension ?: return

        val urls = extension.sources
            .filterIsInstance<HttpSource>()
            .flatMap { listOf(it.baseUrl, it.getHomeUrl()) }
            .filter { it.isNotEmpty() }
            .distinct()

        val cleared = urls.sumOf {
            try {
                network.cookieJar.remove(it.toHttpUrl())
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to clear cookies for $it" }
                0
            }
        }

        logcat { "Cleared $cleared cookies for: ${urls.joinToString()}" }
    }

    fun uninstallExtension() {
        val extension = successState?.extension ?: return
        extensionManager.uninstallExtension(extension)
    }

    fun toggleSource(sourceId: Long) {
        toggleSource.await(sourceId)
    }

    fun toggleSources(enable: Boolean) {
        successState?.extension?.sources
            ?.map { it.id }
            ?.let { toggleSource.await(it, enable) }
    }

    fun toggleIncognito(enable: Boolean) {
        successState?.extension?.pkgName?.let { packageName ->
            toggleIncognito.await(packageName, enable)
        }
    }

    fun openSwitchStoreDialog() {
        val current = successState ?: return
        if (current.switchTargets.isEmpty()) return
        switchStoreState.value = SwitchStoreState.Confirming(
            targets = current.switchTargets,
            selectedTarget = current.switchTargets.first(),
            isSharedInstall = current.extension.isShared,
        )
    }

    fun selectSwitchStoreTarget(target: SwitchStoreTarget) {
        val current = switchStoreState.value as? SwitchStoreState.Confirming ?: return
        switchStoreState.value = current.copy(selectedTarget = target)
    }

    fun confirmSwitchStore() {
        val current = switchStoreState.value as? SwitchStoreState.Confirming ?: return
        switchJob?.cancel()
        switchJob = viewModelScope.launch(Dispatchers.IO) {
            performSwitch(
                target = current.selectedTarget,
                isSharedInstall = current.isSharedInstall,
                skipUninstall = false,
            )
        }
    }

    fun retrySwitchStore() {
        val current = switchStoreState.value as? SwitchStoreState.Failed ?: return
        switchJob?.cancel()
        switchJob = viewModelScope.launch(Dispatchers.IO) {
            val installed = findInstalledExtension()
            performSwitch(
                target = current.target,
                isSharedInstall = installed?.isShared ?: false,
                skipUninstall = installed == null,
            )
        }
    }

    fun cancelSwitchStore() {
        val current = switchStoreState.value
        switchJob?.cancel()
        switchJob = null
        if (current is SwitchStoreState.Installing) {
            extensionManager.cancelInstallUpdateExtension(current.target.offer)
        }
        switchStoreState.value = SwitchStoreState.Idle
    }

    fun dismissSwitchStore() {
        switchStoreState.value = SwitchStoreState.Idle
    }

    private suspend fun findInstalledExtension(): Extension.Installed? {
        return extensionManager.loadedExtensionsFlow.first().firstOrNull { it.pkgName == pkgName }
            ?: extensionManager.notLoadedExtensionsFlow.first().firstOrNull { it.pkgName == pkgName }
    }

    private suspend fun performSwitch(
        target: SwitchStoreTarget,
        isSharedInstall: Boolean,
        skipUninstall: Boolean,
    ) {
        var failureReason = SwitchFailureReason.UNINSTALL_TIMED_OUT
        try {
            if (!skipUninstall) {
                switchStoreState.value = SwitchStoreState.Uninstalling(
                    target = target,
                    isSharedInstall = isSharedInstall,
                )
                val currentInstalled = findInstalledExtension()
                if (currentInstalled != null) {
                    val sharedInstall = currentInstalled.isShared
                    if (sharedInstall != isSharedInstall) {
                        switchStoreState.value = SwitchStoreState.Uninstalling(
                            target = target,
                            isSharedInstall = sharedInstall,
                        )
                    }
                    extensionManager.uninstallExtension(currentInstalled)
                    val timeoutMs = if (sharedInstall) {
                        SHARED_UNINSTALL_TIMEOUT_MS
                    } else {
                        PRIVATE_UNINSTALL_TIMEOUT_MS
                    }
                    val uninstalled = withTimeoutOrNull(timeoutMs) {
                        combine(
                            extensionManager.loadedExtensionsFlow,
                            extensionManager.notLoadedExtensionsFlow,
                        ) { loaded, notLoaded ->
                            loaded.none { it.pkgName == pkgName } && notLoaded.none { it.pkgName == pkgName }
                        }.first { it }
                    }
                    if (uninstalled == null) {
                        switchStoreState.value = SwitchStoreState.Failed(
                            target = target,
                            reason = SwitchFailureReason.UNINSTALL_TIMED_OUT,
                        )
                        return
                    }
                }
            }

            failureReason = SwitchFailureReason.INSTALL_FAILED
            switchStoreState.value = SwitchStoreState.Installing(
                target = target,
                step = InstallStep.Pending,
            )
            var lastStep: InstallStep = InstallStep.Pending
            val installCompleted = withTimeoutOrNull(INSTALL_TIMEOUT_MS) {
                extensionManager.installExtension(target.offer)
                    .transformWhile { step ->
                        emit(step)
                        step != InstallStep.Installed && step != InstallStep.Error
                    }
                    .collect { step ->
                        lastStep = step
                        switchStoreState.value = SwitchStoreState.Installing(
                            target = target,
                            step = step,
                        )
                    }
                true
            }
            if (installCompleted == null) {
                extensionManager.cancelInstallUpdateExtension(target.offer)
            }
            if (installCompleted == null || lastStep != InstallStep.Installed) {
                switchStoreState.value = SwitchStoreState.Failed(
                    target = target,
                    reason = SwitchFailureReason.INSTALL_FAILED,
                )
                return
            }

            failureReason = SwitchFailureReason.VERIFY_TIMED_OUT
            switchStoreState.value = SwitchStoreState.Verifying(target = target)
            val expectedKey = MeowmiKnownStores.normalizeSigningKey(target.offer.store.signingKey)
            val outcome = withTimeoutOrNull(VERIFY_TIMEOUT_MS) {
                combine(
                    extensionManager.loadedExtensionsFlow,
                    extensionManager.notLoadedExtensionsFlow,
                ) { loaded, notLoaded ->
                    val loadedMatch = loaded.firstOrNull { ext ->
                        ext.pkgName == pkgName &&
                            ext.signatures.any { sig ->
                                MeowmiKnownStores.normalizeSigningKey(sig) == expectedKey
                            }
                    }
                    val notLoadedMatch = notLoaded.firstOrNull { ext ->
                        ext.pkgName == pkgName &&
                            ext.signatures.any { sig ->
                                MeowmiKnownStores.normalizeSigningKey(sig) == expectedKey
                            }
                    }
                    when {
                        loadedMatch != null -> VerifyOutcome.Loaded(loadedMatch)
                        notLoadedMatch != null -> VerifyOutcome.NotLoaded
                        else -> null
                    }
                }
                    .filterNotNull()
                    .first()
            }

            when (outcome) {
                null -> switchStoreState.value = SwitchStoreState.Failed(
                    target = target,
                    reason = SwitchFailureReason.VERIFY_TIMED_OUT,
                )
                VerifyOutcome.NotLoaded -> switchStoreState.value = SwitchStoreState.Failed(
                    target = target,
                    reason = SwitchFailureReason.NOT_LOADED_AFTER_INSTALL,
                )
                is VerifyOutcome.Loaded -> switchStoreState.value = SwitchStoreState.Completed(
                    storeName = target.offer.store.name,
                    loadedSourceCount = outcome.extension.sources.size,
                    hadMissingInUseSources = target.missingInUseSourceIds.isNotEmpty(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to switch store for $pkgName" }
            switchStoreState.value = SwitchStoreState.Failed(
                target = target,
                reason = failureReason,
            )
        }
    }

    private data class BaseSuccess(
        val extension: Extension.Loaded,
        val isIncognito: Boolean,
        val sources: List<ExtensionSourceItem>,
        val switchTargets: List<SwitchStoreTarget>,
    )

    private sealed interface VerifyOutcome {
        data class Loaded(val extension: Extension.Loaded) : VerifyOutcome
        data object NotLoaded : VerifyOutcome
    }

    enum class SwitchFailureReason {
        UNINSTALL_TIMED_OUT,
        INSTALL_FAILED,
        VERIFY_TIMED_OUT,
        NOT_LOADED_AFTER_INSTALL,
    }

    sealed interface SwitchStoreState {
        data object Idle : SwitchStoreState

        data class Confirming(
            val targets: List<SwitchStoreTarget>,
            val selectedTarget: SwitchStoreTarget,
            val isSharedInstall: Boolean,
        ) : SwitchStoreState

        data class Uninstalling(
            val target: SwitchStoreTarget,
            val isSharedInstall: Boolean,
        ) : SwitchStoreState

        data class Installing(
            val target: SwitchStoreTarget,
            val step: InstallStep,
        ) : SwitchStoreState

        data class Verifying(
            val target: SwitchStoreTarget,
        ) : SwitchStoreState

        data class Completed(
            val storeName: String,
            val loadedSourceCount: Int,
            val hadMissingInUseSources: Boolean,
        ) : SwitchStoreState

        data class Failed(
            val target: SwitchStoreTarget,
            val reason: SwitchFailureReason,
        ) : SwitchStoreState

        val isActive: Boolean
            get() = this is Uninstalling ||
                this is Installing ||
                this is Verifying ||
                this is Completed ||
                this is Failed
    }

    sealed interface State {

        data object Loading : State

        data object Uninstalled : State

        @Immutable
        data class Switching(
            val pkgName: String,
            val switchStoreState: SwitchStoreState,
        ) : State

        @Immutable
        data class Success(
            val extension: Extension.Loaded,
            val isIncognito: Boolean,
            val sources: List<ExtensionSourceItem>,
            val switchTargets: List<SwitchStoreTarget> = emptyList(),
            val switchStoreState: SwitchStoreState = SwitchStoreState.Idle,
        ) : State
    }

    companion object {
        private const val PRIVATE_UNINSTALL_TIMEOUT_MS = 30_000L
        private const val SHARED_UNINSTALL_TIMEOUT_MS = 60_000L
        private const val INSTALL_TIMEOUT_MS = 90_000L
        private const val VERIFY_TIMEOUT_MS = 20_000L
    }
}
