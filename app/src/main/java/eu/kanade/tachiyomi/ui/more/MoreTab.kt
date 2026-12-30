package eu.kanade.tachiyomi.ui.more

import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.sync.CloudSyncUiState
import app.tachimeowmi.sync.MeowmiCloudSyncManager
import app.tachimeowmi.sync.SyncPhase
import app.tachimeowmi.ui.accounts.MeowmiMangaDexFollowsScreen
import app.tachimeowmi.ui.bookmarks.MeowmiPanelBookmarksScreen
import app.tachimeowmi.ui.importwizard.MeowmiImportWizardScreen
import app.tachimeowmi.ui.sync.MeowmiCloudSyncScreen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.core.preference.asState
import eu.kanade.domain.base.BasePreferences
import eu.kanade.presentation.more.MoreScreen
import eu.kanade.presentation.util.Tab
import eu.kanade.presentation.util.rememberAnimatedVectorPainter
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.ui.category.CategoryScreen
import eu.kanade.tachiyomi.ui.download.DownloadQueueScreen
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import eu.kanade.tachiyomi.ui.stats.StatsScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import androidx.compose.ui.res.stringResource as androidStringResource

data object MoreTab : Tab {

    override val options: TabOptions
        @Composable
        get() {
            val isSelected = LocalTabNavigator.current.current.key == key
            val enter = AnimatedImageVector.animatedVectorResource(R.drawable.animated_more_enter)
            val exit = AnimatedImageVector.animatedVectorResource(R.drawable.animated_more_exit)
            return TabOptions(
                index = 4u,
                title = stringResource(MR.strings.label_more),
                icon = rememberAnimatedVectorPainter(enter, exit, isSelected),
            )
        }

    override suspend fun onReselect(navigator: Navigator) {
        navigator.push(SettingsScreen())
    }

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = metroViewModel<MoreViewModel>()
        val downloadQueueState by viewModel.downloadQueueState.collectAsState()
        val cloudSyncState by viewModel.cloudSyncState.collectAsState()
        val cloudSyncStatusText = when {
            cloudSyncState.phase == SyncPhase.SYNCING -> androidStringResource(R.string.meowmi_sync_status_syncing)
            cloudSyncState.phase == SyncPhase.AUTHORIZING -> androidStringResource(R.string.meowmi_sync_status_syncing)
            cloudSyncState.phase == SyncPhase.NEEDS_REAUTH -> androidStringResource(R.string.meowmi_sync_more_reconnect)
            cloudSyncState.phase == SyncPhase.ERROR -> androidStringResource(R.string.meowmi_sync_status_error)
            cloudSyncState.isSignedIn -> androidStringResource(R.string.meowmi_sync_status_synced)
            else -> androidStringResource(R.string.meowmi_sync_more_off)
        }
        val cloudSyncStatusColor = when {
            cloudSyncState.phase == SyncPhase.SYNCING ||
                cloudSyncState.phase == SyncPhase.AUTHORIZING -> MaterialTheme.colorScheme.primary
            cloudSyncState.phase == SyncPhase.NEEDS_REAUTH -> MeowmiHealthColors.warning()
            cloudSyncState.phase == SyncPhase.ERROR -> MeowmiHealthColors.dead()
            cloudSyncState.isSignedIn -> MeowmiHealthColors.healthy()
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        MoreScreen(
            downloadQueueStateProvider = { downloadQueueState },
            downloadedOnly = viewModel.downloadedOnly,
            onDownloadedOnlyChange = { viewModel.downloadedOnly = it },
            incognitoMode = viewModel.incognitoMode,
            onIncognitoModeChange = { viewModel.incognitoMode = it },
            onClickDownloadQueue = { navigator.push(DownloadQueueScreen) },
            onClickCategories = { navigator.push(CategoryScreen()) },
            onClickPanelBookmarks = { navigator.push(MeowmiPanelBookmarksScreen) },
            onClickMangaDexFollows = { navigator.push(MeowmiMangaDexFollowsScreen) },
            onClickCloudSync = { navigator.push(MeowmiCloudSyncScreen) },
            onClickImportWizard = { navigator.push(MeowmiImportWizardScreen) },
            onClickStats = { navigator.push(StatsScreen()) },
            onClickDataAndStorage = { navigator.push(SettingsScreen(SettingsScreen.Destination.DataAndStorage)) },
            onClickSettings = { navigator.push(SettingsScreen()) },
            onClickAbout = { navigator.push(SettingsScreen(SettingsScreen.Destination.About)) },
            cloudSyncStatusText = cloudSyncStatusText,
            cloudSyncStatusColor = cloudSyncStatusColor,
        )
    }
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class MoreViewModel(
    private val downloadManager: DownloadManager,
    preferences: BasePreferences,
    meowmiCloudSyncManager: MeowmiCloudSyncManager,
) : ViewModel() {

    var downloadedOnly by preferences.downloadedOnly.asState(viewModelScope)
    var incognitoMode by preferences.incognitoMode.asState(viewModelScope)

    val cloudSyncState: StateFlow<CloudSyncUiState> = meowmiCloudSyncManager.state

    private var _downloadQueueState: MutableStateFlow<DownloadQueueState> = MutableStateFlow(DownloadQueueState.Stopped)
    val downloadQueueState: StateFlow<DownloadQueueState> = _downloadQueueState.asStateFlow()

    init {
        // Handle running/paused status change and queue progress updating
        viewModelScope.launch {
            combine(
                downloadManager.isDownloaderRunning,
                downloadManager.queueState,
            ) { isRunning, downloadQueue -> Pair(isRunning, downloadQueue.size) }
                .collectLatest { (isDownloading, downloadQueueSize) ->
                    val pendingDownloadExists = downloadQueueSize != 0
                    _downloadQueueState.value = when {
                        !pendingDownloadExists -> DownloadQueueState.Stopped
                        !isDownloading -> DownloadQueueState.Paused(downloadQueueSize)
                        else -> DownloadQueueState.Downloading(downloadQueueSize)
                    }
                }
        }
    }
}

sealed interface DownloadQueueState {
    data object Stopped : DownloadQueueState
    data class Paused(val pending: Int) : DownloadQueueState
    data class Downloading(val pending: Int) : DownloadQueueState
}
