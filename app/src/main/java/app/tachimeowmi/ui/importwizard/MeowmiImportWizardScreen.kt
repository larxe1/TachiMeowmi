package app.tachimeowmi.ui.importwizard

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.data.MeowmiSampleDataManager
import app.tachimeowmi.extension.ImportWizardStoreChoice
import app.tachimeowmi.extension.MeowmiKnownStores
import app.tachimeowmi.extension.MeowmiStoreOverlap
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.data.RestoreBackupScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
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
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource as mokoStringResource
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import java.util.concurrent.atomic.AtomicBoolean

object MeowmiImportWizardScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val viewModel = metroViewModel<MeowmiImportWizardViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()

        DisposableEffect(lifecycleOwner, viewModel) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    viewModel.refreshProgress()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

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
                        completed = state.backupRestored,
                    ) {
                        Text(
                            text = if (state.backupRestored) {
                                stringResource(R.string.meowmi_import_step_1_completed, state.restoredLibraryCount)
                            } else {
                                stringResource(R.string.meowmi_import_step_1_pending)
                            },
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = if (state.backupRestored) {
                                MeowmiHealthColors.healthy()
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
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
                            state.missingExtensions.size + state.storeChoices.size,
                        ),
                        completed = !state.isLoading &&
                            state.missingExtensions.isEmpty() &&
                            state.storeChoices.isEmpty() &&
                            state.unmatchedStubCount == 0,
                    ) {
                        if (state.isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            if (state.missingExtensions.isEmpty() && state.storeChoices.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.meowmi_browse_import_step_2_none),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MeowmiHealthColors.healthy(),
                                )
                            } else if (state.missingExtensions.isNotEmpty()) {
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

                            if (state.storeChoices.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = mokoStringResource(MR.strings.meowmi_import_choose_store_title),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        TextButton(
                                            onClick = viewModel::useStoreOrderForChoices,
                                            enabled = !state.isInstalling,
                                        ) {
                                            Text(
                                                text = mokoStringResource(MR.strings.meowmi_import_use_store_order),
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Text(
                                        text = mokoStringResource(MR.strings.meowmi_import_choose_store_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val offerActionsEnabled = !state.isInstalling && !state.isRefreshingIndex
                                    state.storeChoices.forEach { choice ->
                                        ImportStoreChoiceCard(
                                            choice = choice,
                                            actionsEnabled = offerActionsEnabled,
                                            onInstallOffer = viewModel::installSingleOffer,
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
                            text = when {
                                state.isReindexing -> stringResource(R.string.meowmi_browse_import_step_3_indexing)
                                state.hasReindexed -> stringResource(
                                    R.string.meowmi_import_step_3_completed,
                                    state.downloadCount,
                                )
                                else -> stringResource(
                                    R.string.meowmi_browse_import_step_3_count,
                                    state.downloadCount,
                                )
                            },
                            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            color = if (state.hasReindexed && !state.isReindexing) {
                                MeowmiHealthColors.healthy()
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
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
                    val connectedCount = state.trackerStatuses.count { it.isConnected }
                    WizardStepCard(
                        stepNumber = 4,
                        title = stringResource(R.string.meowmi_browse_import_step_4_title),
                        completed = connectedCount > 0,
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_import_step_4_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        if (state.trackerStatuses.isNotEmpty()) {
                            Text(
                                text = stringResource(
                                    R.string.meowmi_import_step_4_summary,
                                    connectedCount,
                                    state.trackerStatuses.size,
                                ),
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = if (connectedCount > 0) {
                                    MeowmiHealthColors.healthy()
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                state.trackerStatuses.forEach { trackerStatus ->
                                    TrackerConnectionChip(status = trackerStatus)
                                }
                            }
                        }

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
private fun ImportStoreChoiceCard(
    choice: ImportWizardStoreChoice,
    actionsEnabled: Boolean,
    onInstallOffer: (Extension.Available) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "${choice.displayName} (${choice.lang.uppercase()})",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            choice.offers.forEachIndexed { index, offer ->
                if (index > 0) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    )
                }
                ImportStoreOfferRow(
                    offer = offer,
                    enabled = actionsEnabled,
                    onInstall = { onInstallOffer(offer) },
                )
            }
        }
    }
}

@Composable
private fun ImportStoreOfferRow(
    offer: Extension.Available,
    enabled: Boolean,
    onInstall: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = offer.store.name,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = mokoStringResource(
                    MR.strings.ext_store_picker_meta,
                    offer.versionName,
                    MeowmiStoreOverlap.formatLibVersion(offer.libVersion),
                ),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = mokoStringResource(
                    MeowmiKnownStores.descriptionFor(offer.store.signingKey).shortDescription,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FilledTonalButton(
            onClick = onInstall,
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Text(
                text = mokoStringResource(MR.strings.ext_install),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TrackerConnectionChip(status: TrackerStatusItem) {
    val dotColor = if (status.isConnected) {
        MeowmiHealthColors.healthy()
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val containerColor = if (status.isConnected) {
        MeowmiHealthColors.healthy().copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val borderColor = if (status.isConnected) {
        MeowmiHealthColors.healthy().copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(dotColor, CircleShape),
            )
            Text(
                text = status.name,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Text(
                text = if (status.isConnected) {
                    status.displayUsername.ifBlank {
                        stringResource(R.string.meowmi_import_step_4_connected)
                    }
                } else {
                    stringResource(R.string.meowmi_import_step_4_not_connected)
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (status.isConnected) {
                    MeowmiHealthColors.healthy()
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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

@Immutable
data class TrackerStatusItem(
    val id: Long,
    val name: String,
    val isConnected: Boolean,
    val displayUsername: String,
)

private sealed interface ReindexSignal {
    data class Initializing(val active: Boolean) : ReindexSignal
    data object Changed : ReindexSignal
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class MeowmiImportWizardViewModel(
    context: Context,
    private val sourceManager: SourceManager,
    private val extensionManager: ExtensionManager,
    private val downloadCache: DownloadCache,
    private val downloadManager: DownloadManager,
    private val basePreferences: BasePreferences,
    private val sourcePreferences: SourcePreferences,
    private val getFavorites: GetFavorites,
    private val trackerManager: TrackerManager,
) : ViewModel() {

    private val prefs: SharedPreferences = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val reindexInFlight = AtomicBoolean(false)

    private val _state = MutableStateFlow(
        State(
            backupRestored = prefs.getLong(KEY_BACKUP_RESTORED_AT, 0L) > 0L,
            backupRestoredAt = prefs.getLong(KEY_BACKUP_RESTORED_AT, 0L),
            hasReindexed = prefs.getLong(KEY_LAST_REINDEX_AT, 0L) > 0L,
            lastReindexedAt = prefs.getLong(KEY_LAST_REINDEX_AT, 0L),
            downloadCount = prefs.getInt(KEY_LAST_REINDEX_COUNT, 0),
            trackerStatuses = buildTrackerStatuses(trackerManager.loggedInTrackers().map { it.id }.toSet()),
        ),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            refreshMissingExtensions()
            refreshLibraryRestoreStatus()
        }
        viewModelScope.launch(Dispatchers.IO) {
            val extensionsFlow = combine(
                extensionManager.availableExtensionsFlow,
                extensionManager.loadedExtensionsFlow,
                extensionManager.notLoadedExtensionsFlow,
            ) { _, _, _ -> Unit }
            val priorityFlow = combine(
                sourcePreferences.extensionStorePriority.changes(),
                sourcePreferences.extensionStorePriorityCustomized.changes(),
            ) { _, _ -> Unit }
            combine(extensionsFlow, priorityFlow) { _, _ -> Unit }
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
                _state.update { current ->
                    current.copy(
                        downloadCount = count,
                        isReindexing = reindexInFlight.get() || isInitializing,
                    )
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            trackerManager.loggedInTrackersFlow().collect { loggedIn ->
                val loggedInIds = loggedIn.map { it.id }.toSet()
                _state.update { current ->
                    current.copy(trackerStatuses = buildTrackerStatuses(loggedInIds))
                }
            }
        }
    }

    fun refreshProgress() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshLibraryRestoreStatus()
            refreshMissingExtensions()
            val loggedInIds = trackerManager.loggedInTrackers().map { it.id }.toSet()
            _state.update { current ->
                current.copy(trackerStatuses = buildTrackerStatuses(loggedInIds))
            }
        }
    }

    private suspend fun refreshLibraryRestoreStatus() {
        val nonSampleCount = getFavorites.await().count { !MeowmiSampleDataManager.isSampleManga(it) }
        val existingTimestamp = prefs.getLong(KEY_BACKUP_RESTORED_AT, 0L)
        val restoredAt = when {
            nonSampleCount > 0 && existingTimestamp == 0L -> {
                val now = System.currentTimeMillis()
                prefs.edit { putLong(KEY_BACKUP_RESTORED_AT, now) }
                now
            }
            else -> existingTimestamp
        }
        _state.update { current ->
            current.copy(
                backupRestored = restoredAt > 0L || nonSampleCount > 0,
                backupRestoredAt = restoredAt,
                restoredLibraryCount = nonSampleCount,
            )
        }
    }

    private fun buildTrackerStatuses(loggedInIds: Set<Long>): List<TrackerStatusItem> {
        return trackerManager.visibleTrackers.map { tracker ->
            val connected = tracker.id in loggedInIds
            TrackerStatusItem(
                id = tracker.id,
                name = tracker.name,
                isConnected = connected,
                displayUsername = if (connected) tracker.getDisplayUsername() else "",
            )
        }
    }

    private suspend fun refreshMissingExtensions() {
        val stubs = sourceManager.getStubSources()
        val stubIds = stubs.map { it.id }.toSet()
        val available = extensionManager.availableExtensionsFlow.value
        val loaded = extensionManager.getLoadedExtensions()
        val notLoaded = extensionManager.getNotLoadedExtensions()
        val installedPkgNames = (loaded + notLoaded).mapTo(HashSet()) { it.pkgName }
        val partition = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = stubIds,
            available = available,
            installedPkgNames = installedPkgNames,
            priorityOrder = sourcePreferences.extensionStorePriority.get(),
            priorityCustomized = sourcePreferences.extensionStorePriorityCustomized.get(),
        )

        _state.update {
            it.copy(
                isLoading = false,
                missingExtensions = partition.readyToInstall,
                storeChoices = partition.needsStoreChoice,
                unmatchedStubCount = partition.unmatchedStubCount,
            )
        }
    }

    fun useStoreOrderForChoices() {
        if (_state.value.isInstalling) return
        viewModelScope.launch(Dispatchers.IO) {
            sourcePreferences.extensionStorePriorityCustomized.set(true)
            refreshMissingExtensions()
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
        installOffers(_state.value.missingExtensions)
    }

    fun installSingleOffer(offer: Extension.Available) {
        installOffers(listOf(offer))
    }

    private fun installOffers(targets: List<Extension.Available>) {
        if (targets.isEmpty()) return
        var started = false
        _state.update { current ->
            if (current.isInstalling) {
                started = false
                current
            } else {
                started = true
                current.copy(
                    isInstalling = true,
                    installProgress = 0 to targets.size,
                    currentInstallName = "",
                    lastInstallSummary = null,
                )
            }
        }
        if (!started) return

        viewModelScope.launch(Dispatchers.IO) {
            val previousInstaller = basePreferences.extensionInstaller.get()
            var installed = 0
            var failed = 0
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
        if (!reindexInFlight.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isReindexing = true) }
            try {
                val sawInitializingTrue = AtomicBoolean(downloadCache.isInitializing.value)
                val waitForCompletion = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(REINDEX_TIMEOUT_MS) {
                        var changesAfterStart = 0
                        merge(
                            downloadCache.isInitializing.map { ReindexSignal.Initializing(it) },
                            downloadCache.changes.drop(1).map { ReindexSignal.Changed },
                        ).first { signal ->
                            when (signal) {
                                is ReindexSignal.Initializing -> {
                                    if (signal.active) {
                                        sawInitializingTrue.set(true)
                                        false
                                    } else {
                                        sawInitializingTrue.get()
                                    }
                                }
                                ReindexSignal.Changed -> {
                                    changesAfterStart++
                                    // 1st emission signals renew start; 2nd signals job completion for fast scans
                                    changesAfterStart >= 2 && !sawInitializingTrue.get()
                                }
                            }
                        }
                    }
                }

                downloadCache.invalidateCache()
                waitForCompletion.await()

                if (downloadCache.isInitializing.value) {
                    withTimeoutOrNull(REINDEX_TIMEOUT_MS) {
                        downloadCache.isInitializing.first { !it }
                    }
                }

                val updatedCount = downloadManager.getDownloadCount()
                val completedAt = System.currentTimeMillis()
                prefs.edit {
                    putLong(KEY_LAST_REINDEX_AT, completedAt)
                    putInt(KEY_LAST_REINDEX_COUNT, updatedCount)
                }
                _state.update {
                    it.copy(
                        downloadCount = updatedCount,
                        hasReindexed = true,
                        lastReindexedAt = completedAt,
                        isReindexing = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                reindexInFlight.set(false)
                _state.update { current ->
                    current.copy(isReindexing = downloadCache.isInitializing.value)
                }
            }
        }
    }

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val backupRestored: Boolean = false,
        val backupRestoredAt: Long = 0L,
        val restoredLibraryCount: Int = 0,
        val missingExtensions: List<Extension.Available> = emptyList(),
        val storeChoices: List<ImportWizardStoreChoice> = emptyList(),
        val unmatchedStubCount: Int = 0,
        val isRefreshingIndex: Boolean = false,
        val isInstalling: Boolean = false,
        val installProgress: Pair<Int, Int>? = null,
        val currentInstallName: String = "",
        val lastInstallSummary: Pair<Int, Int>? = null,
        val downloadCount: Int = 0,
        val isReindexing: Boolean = false,
        val hasReindexed: Boolean = false,
        val lastReindexedAt: Long = 0L,
        val trackerStatuses: List<TrackerStatusItem> = emptyList(),
    )

    companion object {
        private const val PREFS_NAME = "meowmi_import_wizard"
        private const val KEY_BACKUP_RESTORED_AT = "backup_restored_at"
        private const val KEY_LAST_REINDEX_AT = "last_reindex_at"
        private const val KEY_LAST_REINDEX_COUNT = "last_reindex_count"
    }
}

private const val MAX_VISIBLE_MISSING = 6
private const val INSTALL_TIMEOUT_MS = 90_000L
private const val REINDEX_TIMEOUT_MS = 60_000L
