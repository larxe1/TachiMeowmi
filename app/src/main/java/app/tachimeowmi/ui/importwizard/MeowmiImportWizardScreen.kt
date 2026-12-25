package app.tachimeowmi.ui.importwizard

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.domain.base.BasePreferences
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.data.RestoreBackupScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.Folder
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.Sync
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.theme.MeowmiHealthColors

object MeowmiImportWizardScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val viewModel = metroViewModel<MeowmiImportWizardViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()

        val chooseBackup = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri == null) {
                context.toast(MR.strings.file_null_uri_error)
                return@rememberLauncherForActivityResult
            }
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (e: SecurityException) {
                logcat(LogPriority.ERROR, e)
            }
            navigator.push(RestoreBackupScreen(uri.toString()))
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(R.string.meowmi_browse_import_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = contentPadding.calculateTopPadding() + 12.dp,
                    bottom = contentPadding.calculateBottomPadding() + 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Step 1: Restore .tachibk Backup
                item(key = "wizard-step-1") {
                    WizardStepCard(
                        stepNumber = 1,
                        title = stringResource(R.string.meowmi_browse_import_step_1_title),
                        completed = false,
                    ) {
                        Button(
                            onClick = { chooseBackup.launch(arrayOf("*/*")) },
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Folder,
                                contentDescription = null,
                                modifier = Modifier
                                    .padding(end = 8.dp)
                                    .size(18.dp),
                            )
                            Text(text = stringResource(R.string.meowmi_browse_import_step_1_action))
                        }
                    }
                }

                // Step 2: Missing Extensions
                item(key = "wizard-step-2") {
                    WizardStepCard(
                        stepNumber = 2,
                        title = stringResource(
                            R.string.meowmi_browse_import_step_2_title,
                            state.missingExtensions.size,
                        ),
                        completed = !state.isLoading &&
                            state.missingExtensions.isEmpty() &&
                            state.unmatchedStubCount == 0,
                    ) {
                        if (state.isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            if (state.missingExtensions.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.meowmi_browse_import_step_2_none),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MeowmiHealthColors.healthy(),
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    state.missingExtensions.take(MAX_VISIBLE_MISSING).forEach { ext ->
                                        Text(
                                            text = "${ext.name} (${ext.lang.uppercase()})",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (state.missingExtensions.size > MAX_VISIBLE_MISSING) {
                                        Text(
                                            text = "+${state.missingExtensions.size - MAX_VISIBLE_MISSING}",
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFeatureSettings = "tnum",
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }

                            if (state.unmatchedStubCount > 0) {
                                Text(
                                    text = stringResource(
                                        R.string.meowmi_browse_import_step_2_unmatched,
                                        state.unmatchedStubCount,
                                    ),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    color = MeowmiHealthColors.warning(),
                                )
                            }

                            if (state.isInstalling) {
                                val (done, total) = state.installProgress ?: (0 to 1)
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = stringResource(
                                            R.string.meowmi_browse_import_step_2_installing,
                                            done,
                                            total,
                                            state.currentInstallName,
                                        ),
                                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    LinearProgressIndicator(
                                        progress = { if (total > 0) done.toFloat() / total.toFloat() else 0f },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }

                            state.lastInstallSummary?.let { (installed, failed) ->
                                Text(
                                    text = stringResource(
                                        R.string.meowmi_browse_import_step_2_result,
                                        installed,
                                        failed,
                                    ),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    color = if (failed > 0) {
                                        MeowmiHealthColors.warning()
                                    } else {
                                        MeowmiHealthColors.healthy()
                                    },
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    onClick = viewModel::installAllMissing,
                                    enabled = state.missingExtensions.isNotEmpty() &&
                                        !state.isInstalling &&
                                        !state.isRefreshingIndex,
                                ) {
                                    Text(
                                        text = stringResource(R.string.meowmi_browse_import_step_2_install_all),
                                        maxLines = 1,
                                    )
                                }
                                TextButton(
                                    onClick = viewModel::refreshStoreIndex,
                                    enabled = !state.isRefreshingIndex && !state.isInstalling,
                                ) {
                                    if (state.isRefreshingIndex) {
                                        CircularProgressIndicator(
                                            modifier = Modifier
                                                .padding(end = 6.dp)
                                                .size(14.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = MaterialSymbols.Rounded.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier
                                                .padding(end = 4.dp)
                                                .size(16.dp),
                                        )
                                    }
                                    Text(
                                        text = stringResource(R.string.meowmi_browse_import_step_2_refresh),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }

                // Step 3: Reindex Copied Downloads
                item(key = "wizard-step-3") {
                    WizardStepCard(
                        stepNumber = 3,
                        title = stringResource(R.string.meowmi_browse_import_step_3_title),
                        completed = state.hasReindexed && !state.isReindexing,
                    ) {
                        Text(
                            text = if (state.isReindexing) {
                                stringResource(R.string.meowmi_browse_import_step_3_indexing)
                            } else {
                                stringResource(
                                    R.string.meowmi_browse_import_step_3_count,
                                    state.downloadCount,
                                )
                            },
                            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FilledTonalButton(
                            onClick = viewModel::reindexDownloads,
                            enabled = !state.isReindexing,
                        ) {
                            if (state.isReindexing) {
                                CircularProgressIndicator(
                                    modifier = Modifier
                                        .padding(end = 8.dp)
                                        .size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    imageVector = MaterialSymbols.Rounded.Sync,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(end = 8.dp)
                                        .size(18.dp),
                                )
                            }
                            Text(text = stringResource(R.string.meowmi_browse_import_step_3_action))
                        }
                    }
                }

                // Step 4: Sign In to Trackers
                item(key = "wizard-step-4") {
                    WizardStepCard(
                        stepNumber = 4,
                        title = stringResource(R.string.meowmi_browse_import_step_4_title),
                        completed = false,
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_browse_import_step_4_services),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FilledTonalButton(
                            onClick = { navigator.push(SettingsScreen(SettingsScreen.Destination.Tracking)) },
                        ) {
                            Text(text = stringResource(R.string.meowmi_browse_import_step_4_action))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WizardStepCard(
    stepNumber: Int,
    title: String,
    completed: Boolean,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .background(
                            color = if (completed) {
                                MeowmiHealthColors.healthy().copy(alpha = 0.16f)
                            } else {
                                MaterialTheme.colorScheme.primaryContainer
                            },
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (completed) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Check,
                            contentDescription = null,
                            tint = MeowmiHealthColors.healthy(),
                            modifier = Modifier.size(16.dp),
                        )
                    } else {
                        Text(
                            text = stepNumber.toString(),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.meowmi_browse_import_step_label, stepNumber),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            content()
        }
    }
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class MeowmiImportWizardViewModel(
    private val sourceManager: SourceManager,
    private val extensionManager: ExtensionManager,
    private val downloadCache: DownloadCache,
    private val downloadManager: DownloadManager,
    private val basePreferences: BasePreferences,
) : ViewModel() {

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            refreshMissingExtensions()
        }
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                extensionManager.availableExtensionsFlow,
                extensionManager.loadedExtensionsFlow,
            ) { _, _ -> Unit }
                .collect {
                    refreshMissingExtensions()
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                downloadCache.changes,
                downloadCache.isInitializing,
            ) { _, isInitializing ->
                downloadManager.getDownloadCount() to isInitializing
            }.collect { (count, isInitializing) ->
                _state.update {
                    it.copy(
                        downloadCount = count,
                        isReindexing = isInitializing,
                    )
                }
            }
        }
    }

    private suspend fun refreshMissingExtensions() {
        val stubs = sourceManager.getStubSources()
        val stubIds = stubs.map { it.id }.toSet()
        val available = extensionManager.availableExtensionsFlow.value
        val matched = available
            .filter { ext -> ext.sources.any { it.id in stubIds } }
            .groupBy { it.pkgName }
            .values
            .map { listings ->
                listings.maxWith(compareBy<Extension.Available> { it.versionCode }.thenBy { it.libVersion })
            }
            .sortedBy { it.name.lowercase() }

        val matchedSourceIds = matched.flatMap { ext -> ext.sources.map { it.id } }.toSet()
        val unmatchedCount = stubIds.count { it !in matchedSourceIds }

        _state.update {
            it.copy(
                isLoading = false,
                missingExtensions = matched,
                unmatchedStubCount = unmatchedCount,
            )
        }
    }

    fun refreshStoreIndex() {
        if (_state.value.isRefreshingIndex || _state.value.isInstalling) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isRefreshingIndex = true) }
            try {
                extensionManager.findAvailableExtensions()
                refreshMissingExtensions()
            } finally {
                _state.update { it.copy(isRefreshingIndex = false) }
            }
        }
    }

    fun installAllMissing() {
        val targets = _state.value.missingExtensions
        if (targets.isEmpty() || _state.value.isInstalling) return

        viewModelScope.launch(Dispatchers.IO) {
            val previousInstaller = basePreferences.extensionInstaller.get()
            var installed = 0
            var failed = 0
            _state.update {
                it.copy(
                    isInstalling = true,
                    installProgress = 0 to targets.size,
                    currentInstallName = "",
                    lastInstallSummary = null,
                )
            }
            try {
                if (previousInstaller != BasePreferences.ExtensionInstaller.PRIVATE) {
                    basePreferences.extensionInstaller.set(BasePreferences.ExtensionInstaller.PRIVATE)
                }
                targets.forEachIndexed { index, ext ->
                    _state.update {
                        it.copy(
                            installProgress = (index + 1) to targets.size,
                            currentInstallName = ext.name,
                        )
                    }
                    val outcome = try {
                        withTimeoutOrNull(INSTALL_TIMEOUT_MS) {
                            extensionManager.installExtension(ext)
                                .onEach { /* step updates */ }
                                .first { it == InstallStep.Installed || it == InstallStep.Error }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        InstallStep.Error
                    }
                    if (outcome == InstallStep.Installed) {
                        installed++
                    } else {
                        failed++
                    }
                }
            } finally {
                if (previousInstaller != BasePreferences.ExtensionInstaller.PRIVATE) {
                    basePreferences.extensionInstaller.set(previousInstaller)
                }
                _state.update {
                    it.copy(
                        isInstalling = false,
                        installProgress = null,
                        currentInstallName = "",
                        lastInstallSummary = installed to failed,
                    )
                }
                refreshMissingExtensions()
            }
        }
    }

    fun reindexDownloads() {
        if (_state.value.isReindexing) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(hasReindexed = true, isReindexing = true) }
            downloadCache.invalidateCache()
            val updatedCount = downloadManager.getDownloadCount()
            _state.update { it.copy(downloadCount = updatedCount) }
        }
    }

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val missingExtensions: List<Extension.Available> = emptyList(),
        val unmatchedStubCount: Int = 0,
        val isRefreshingIndex: Boolean = false,
        val isInstalling: Boolean = false,
        val installProgress: Pair<Int, Int>? = null,
        val currentInstallName: String = "",
        val lastInstallSummary: Pair<Int, Int>? = null,
        val downloadCount: Int = 0,
        val isReindexing: Boolean = false,
        val hasReindexed: Boolean = false,
    )
}

private const val MAX_VISIBLE_MISSING = 6
private const val INSTALL_TIMEOUT_MS = 90_000L
