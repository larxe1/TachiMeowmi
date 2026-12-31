package app.tachimeowmi.ui.sync

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tachimeowmi.sync.ChapterBackupUiState
import app.tachimeowmi.sync.CloudSyncUiState
import app.tachimeowmi.sync.PendingMissingExtension
import app.tachimeowmi.sync.SyncPhase
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.ContentCopy
import mihon.icons.materialsymbols.rounded.Download
import mihon.icons.materialsymbols.rounded.Error
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihon.icons.materialsymbols.rounded.KeyboardArrowUp
import mihon.icons.materialsymbols.rounded.Person
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.Security
import mihon.icons.materialsymbols.rounded.Sync
import mihon.icons.materialsymbols.roundedfilled.Warning
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import java.security.MessageDigest
import tachiyomi.presentation.core.i18n.stringResource as mokoStringResource

data object MeowmiCloudSyncScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val syncManager = remember(context) { context.appGraph.meowmiCloudSyncManager }
        val chapterBackupManager = remember(context) { context.appGraph.meowmiChapterBackupManager }
        val state by syncManager.state.collectAsStateWithLifecycle()
        val backupState by chapterBackupManager.chapterBackupState.collectAsStateWithLifecycle()

        LaunchedEffect(state.isSignedIn, state.hasDriveFileAccess, state.backupDownloadedChapters) {
            chapterBackupManager.refreshState()
        }

        var showSignOutDialog by remember { mutableStateOf(false) }
        var setupExpanded by remember { mutableStateOf(false) }

        val activity = remember(context) { context.findActivity() }
        val authLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartIntentSenderForResult(),
        ) { result ->
            scope.launch {
                syncManager.onAuthorizationActivityResult(result.resultCode, result.data, activity)
            }
        }

        val pendingResolution = state.pendingResolution
        LaunchedEffect(pendingResolution) {
            if (pendingResolution != null) {
                try {
                    val request = IntentSenderRequest.Builder(pendingResolution.intentSender).build()
                    authLauncher.launch(request)
                    syncManager.clearPendingResolution()
                } catch (e: Exception) {
                    syncManager.onAuthorizationLaunchFailed(e)
                }
            }
        }

        val packageName = context.packageName
        val signingSha1 = remember(context) { computeSigningCertSha1(context) }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(R.string.meowmi_sync_title),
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
                    bottom = contentPadding.calculateBottomPadding() + 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "sync-hero") {
                    HeroAccountCard(
                        state = state,
                        onSignInClick = { scope.launch { syncManager.beginSignIn(activity) } },
                        onSyncNowClick = { scope.launch { syncManager.syncNow("manual") } },
                        onSignOutClick = { showSignOutDialog = true },
                    )
                }

                if (state.phase == SyncPhase.NEEDS_REAUTH || !state.lastError.isNullOrBlank()) {
                    item(key = "sync-banner") {
                        StatusBannerCard(
                            state = state,
                            onReconnectClick = { scope.launch { syncManager.beginSignIn(activity) } },
                            onRetryClick = { scope.launch { syncManager.syncNow("manual_retry") } },
                        )
                    }
                }

                val oldWriterWarning = state.oldWriterWarning
                if (!oldWriterWarning.isNullOrBlank()) {
                    item(key = "sync-old-writer-warning") {
                        OldWriterWarningCard(message = oldWriterWarning)
                    }
                }

                if (state.pendingMissingExtensions.isNotEmpty()) {
                    item(key = "sync-pending-extensions") {
                        PendingExtensionsCard(
                            pendingExtensions = state.pendingMissingExtensions,
                            isInstalling = state.isInstallingPendingExtensions,
                            isSyncBusy = state.phase == SyncPhase.SYNCING || state.phase == SyncPhase.AUTHORIZING,
                            onInstallClick = {
                                scope.launch { syncManager.installPendingExtensions() }
                            },
                        )
                    }
                }

                item(key = "sync-schedule") {
                    ScheduleCard(
                        state = state,
                        onAutoSyncChanged = syncManager::setAutoSyncEnabled,
                        onIntervalSelected = syncManager::setAutoSyncIntervalMinutes,
                        onSyncOnOpenChanged = syncManager::setAutoSyncOnOpen,
                    )
                }

                item(key = "sync-scope") {
                    ScopeCard(
                        state = state,
                        onLibraryChanged = syncManager::setSyncLibraryAndProgress,
                        onShelvesChanged = syncManager::setSyncShelvesAndVault,
                        onLinksChanged = syncManager::setSyncMultiSourceLinks,
                        onBookmarksChanged = syncManager::setSyncPanelBookmarks,
                    )
                }

                item(key = "sync-chapter-backup") {
                    ChapterBackupCard(
                        state = state,
                        backupState = backupState,
                        onBackupToggleChanged = { enabled ->
                            scope.launch {
                                syncManager.setBackupDownloadedChapters(enabled, activity)
                                chapterBackupManager.refreshState()
                            }
                        },
                        onWifiOnlyChanged = syncManager::setBackupWifiOnly,
                        onGrantAccessClick = {
                            scope.launch {
                                syncManager.requestDriveFileAccess(activity)
                                chapterBackupManager.refreshState()
                            }
                        },
                        onBackupExistingClick = {
                            scope.launch {
                                if (!state.hasDriveFileAccess) {
                                    val grant = syncManager.requestDriveFileAccess(activity)
                                    chapterBackupManager.refreshState()
                                    if (grant.isSuccess && syncManager.state.value.hasDriveFileAccess) {
                                        chapterBackupManager.backupAllExistingDownloads()
                                    }
                                } else {
                                    chapterBackupManager.backupAllExistingDownloads()
                                }
                            }
                        },
                        onRestoreFromDriveClick = {
                            scope.launch {
                                if (!state.hasDriveFileAccess) {
                                    val grant = syncManager.requestDriveFileAccess(activity)
                                    chapterBackupManager.refreshState()
                                    if (grant.isSuccess && syncManager.state.value.hasDriveFileAccess) {
                                        chapterBackupManager.restoreMissingDownloadsFromDrive()
                                    }
                                } else {
                                    chapterBackupManager.restoreMissingDownloadsFromDrive()
                                }
                            }
                        },
                    )
                }

                item(key = "sync-setup") {
                    SetupInfoCard(
                        expanded = setupExpanded,
                        onToggleExpanded = { setupExpanded = !setupExpanded },
                        packageName = packageName,
                        signingSha1 = signingSha1,
                        onCopySha1 = {
                            if (signingSha1.isNotBlank()) {
                                copyToClipboard(context, "TachiMeowmi SHA-1", signingSha1)
                                context.toast(context.getString(R.string.meowmi_sync_sha1_copied))
                            }
                        },
                    )
                }
            }
        }

        if (showSignOutDialog) {
            AlertDialog(
                onDismissRequest = { showSignOutDialog = false },
                title = {
                    Text(text = stringResource(R.string.meowmi_sync_sign_out_title))
                },
                text = {
                    Text(text = stringResource(R.string.meowmi_sync_sign_out_message))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showSignOutDialog = false
                            scope.launch { syncManager.signOut() }
                        },
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_sync_action_sign_out),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showSignOutDialog = false }) {
                        Text(text = stringResource(R.string.meowmi_sync_action_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun HeroAccountCard(
    state: CloudSyncUiState,
    onSignInClick: () -> Unit,
    onSyncNowClick: () -> Unit,
    onSignOutClick: () -> Unit,
) {
    val isBusy = state.phase == SyncPhase.SYNCING ||
        state.phase == SyncPhase.AUTHORIZING ||
        state.isInstallingPendingExtensions

    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.meowmi_sync_subtitle_drive),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            SyncStatusPill(state = state)
        }

        if (state.isSignedIn) {
            val displayName = state.accountDisplayName?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.meowmi_sync_default_account)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!state.accountEmail.isNullOrBlank()) {
                        Text(
                            text = state.accountEmail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(
                        R.string.meowmi_sync_last_synced,
                        relativeTimeSpanString(state.lastSyncedAt),
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(
                        R.string.meowmi_sync_counts_summary,
                        state.lastCounts.mangaCount,
                        state.lastCounts.chapterCount,
                        state.lastCounts.categoryCount,
                        state.lastCounts.panelBookmarkCount,
                    ),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = mokoStringResource(
                        MR.strings.meowmi_sync_counts_extensions_summary,
                        state.lastCounts.extensionRepoCount,
                        state.lastCounts.extensionCount,
                    ),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!state.statusDetail.isNullOrBlank()) {
                    Text(
                        text = state.statusDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onSyncNowClick,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (state.phase == SyncPhase.SYNCING) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Sync,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(18.dp),
                        )
                    }
                    Text(
                        text = stringResource(R.string.meowmi_sync_action_sync_now),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = onSignOutClick,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_sync_action_sign_out),
                        maxLines = 1,
                    )
                }
            }
        } else {
            Text(
                text = stringResource(R.string.meowmi_sync_signed_out_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onSignInClick,
                enabled = !isBusy,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.phase == SyncPhase.AUTHORIZING) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
                Text(
                    text = stringResource(R.string.meowmi_sync_action_sign_in),
                    maxLines = 1,
                )
            }
        }

        if (state.phase == SyncPhase.SYNCING) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
    }
}

@Composable
private fun SyncStatusPill(state: CloudSyncUiState) {
    val label: String
    val dotColor: Color
    val containerColor: Color
    val contentColor: Color
    when (state.phase) {
        SyncPhase.SIGNED_OUT -> {
            label = stringResource(R.string.meowmi_sync_status_signed_out)
            dotColor = MaterialTheme.colorScheme.onSurfaceVariant
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        SyncPhase.IDLE -> {
            label = stringResource(
                if (state.lastSyncedAt > 0L) {
                    R.string.meowmi_sync_status_synced
                } else {
                    R.string.meowmi_sync_status_ready
                },
            )
            dotColor = MeowmiHealthColors.healthy()
            containerColor = MaterialTheme.colorScheme.tertiaryContainer
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
        }
        SyncPhase.AUTHORIZING -> {
            label = stringResource(R.string.meowmi_sync_status_authorizing)
            dotColor = MaterialTheme.colorScheme.primary
            containerColor = MaterialTheme.colorScheme.primaryContainer
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        SyncPhase.SYNCING -> {
            label = stringResource(R.string.meowmi_sync_status_syncing)
            dotColor = MaterialTheme.colorScheme.primary
            containerColor = MaterialTheme.colorScheme.primaryContainer
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        SyncPhase.NEEDS_REAUTH -> {
            label = stringResource(R.string.meowmi_sync_status_needs_reauth)
            dotColor = MeowmiHealthColors.warning()
            containerColor = MaterialTheme.colorScheme.primaryContainer
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        SyncPhase.ERROR -> {
            label = stringResource(R.string.meowmi_sync_status_error)
            dotColor = MeowmiHealthColors.dead()
            containerColor = MaterialTheme.colorScheme.errorContainer
            contentColor = MaterialTheme.colorScheme.onErrorContainer
        }
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.phase == SyncPhase.SYNCING || state.phase == SyncPhase.AUTHORIZING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = contentColor,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PendingExtensionsCard(
    pendingExtensions: List<PendingMissingExtension>,
    isInstalling: Boolean,
    isSyncBusy: Boolean,
    onInstallClick: () -> Unit,
) {
    SectionCard {
        Text(
            text = mokoStringResource(
                MR.strings.meowmi_sync_pending_extensions_title,
                pendingExtensions.size,
            ),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = mokoStringResource(MR.strings.meowmi_sync_pending_extensions_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            pendingExtensions.forEachIndexed { index, ext ->
                if (index > 0) {
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = ext.name.ifBlank { ext.pkgName },
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = buildString {
                        if (ext.lang.isNotBlank()) {
                            append(ext.lang.uppercase())
                            append(" \u00B7 ")
                        }
                        append(ext.pkgName)
                        if (!ext.reason.isNullOrBlank()) {
                            append(" \u00B7 ")
                            append(ext.reason)
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Button(
            onClick = onInstallClick,
            enabled = !isInstalling && !isSyncBusy,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isInstalling) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Text(
                    text = mokoStringResource(MR.strings.meowmi_sync_installing_extensions),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Download,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(end = 6.dp)
                        .size(18.dp),
                )
                Text(
                    text = mokoStringResource(MR.strings.meowmi_sync_action_install_missing_extensions),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StatusBannerCard(
    state: CloudSyncUiState,
    onReconnectClick: () -> Unit,
    onRetryClick: () -> Unit,
) {
    val needsReauth = state.phase == SyncPhase.NEEDS_REAUTH
    val containerColor = if (needsReauth) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = if (needsReauth) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onErrorContainer
    }
    val icon = if (needsReauth) {
        MaterialSymbols.RoundedFilled.Warning
    } else {
        MaterialSymbols.Rounded.Error
    }
    val message = state.lastError?.takeIf { it.isNotBlank() } ?: stringResource(
        if (needsReauth) {
            R.string.meowmi_sync_error_needs_reauth
        } else {
            R.string.meowmi_sync_error_generic
        },
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, contentColor.copy(alpha = 0.2f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(20.dp),
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                if (needsReauth) {
                    Button(
                        onClick = onReconnectClick,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_sync_action_reconnect),
                            maxLines = 1,
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onRetryClick,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, contentColor.copy(alpha = 0.45f)),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Refresh,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.meowmi_sync_action_retry),
                            color = contentColor,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OldWriterWarningCard(message: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.2f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = MaterialSymbols.RoundedFilled.Warning,
                contentDescription = null,
                tint = MeowmiHealthColors.warning(),
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Older app version detected",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleCard(
    state: CloudSyncUiState,
    onAutoSyncChanged: (Boolean) -> Unit,
    onIntervalSelected: (Int) -> Unit,
    onSyncOnOpenChanged: (Boolean) -> Unit,
) {
    val intervals = remember { listOf(15, 30, 60, 360, 720, 1440) }

    SectionCard {
        Text(
            text = stringResource(R.string.meowmi_sync_section_schedule),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        SyncToggleRow(
            title = stringResource(R.string.meowmi_sync_pref_auto_background),
            checked = state.autoSyncEnabled,
            onCheckedChange = onAutoSyncChanged,
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.meowmi_sync_pref_interval_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                intervals.forEach { minutes ->
                    val selected = state.autoSyncIntervalMinutes == minutes
                    val labelText = if (minutes < 60) {
                        stringResource(R.string.meowmi_sync_interval_minutes, minutes)
                    } else {
                        stringResource(R.string.meowmi_sync_interval_hours, minutes / 60)
                    }
                    FilterChip(
                        selected = selected,
                        enabled = state.autoSyncEnabled,
                        onClick = { onIntervalSelected(minutes) },
                        label = {
                            Text(
                                text = labelText,
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                }
            }
            Text(
                text = stringResource(R.string.meowmi_sync_pref_interval_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        )

        SyncToggleRow(
            title = stringResource(R.string.meowmi_sync_pref_on_open),
            checked = state.autoSyncOnOpen,
            onCheckedChange = onSyncOnOpenChanged,
        )

        if (state.isSignedIn) {
            val dotColor = if (state.liveSyncConnected) {
                MeowmiHealthColors.healthy()
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            }
            val labelRes = if (state.liveSyncConnected) {
                R.string.meowmi_sync_live_connected
            } else {
                R.string.meowmi_sync_live_standby
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScopeCard(
    state: CloudSyncUiState,
    onLibraryChanged: (Boolean) -> Unit,
    onShelvesChanged: (Boolean) -> Unit,
    onLinksChanged: (Boolean) -> Unit,
    onBookmarksChanged: (Boolean) -> Unit,
) {
    SectionCard {
        Text(
            text = stringResource(R.string.meowmi_sync_section_scope),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        SyncToggleRow(
            title = stringResource(R.string.meowmi_sync_scope_library),
            checked = state.syncLibraryAndProgress,
            onCheckedChange = onLibraryChanged,
        )
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        )
        SyncToggleRow(
            title = stringResource(R.string.meowmi_sync_scope_shelves),
            checked = state.syncShelvesAndVault,
            onCheckedChange = onShelvesChanged,
        )
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        )
        SyncToggleRow(
            title = stringResource(R.string.meowmi_sync_scope_links),
            checked = state.syncMultiSourceLinks,
            onCheckedChange = onLinksChanged,
        )
        HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        )
        SyncToggleRow(
            title = stringResource(R.string.meowmi_sync_scope_bookmarks),
            checked = state.syncPanelBookmarks,
            onCheckedChange = onBookmarksChanged,
        )
    }
}

@Composable
private fun ChapterBackupCard(
    state: CloudSyncUiState,
    backupState: ChapterBackupUiState,
    onBackupToggleChanged: (Boolean) -> Unit,
    onWifiOnlyChanged: (Boolean) -> Unit,
    onGrantAccessClick: () -> Unit,
    onBackupExistingClick: () -> Unit,
    onRestoreFromDriveClick: () -> Unit,
) {
    val needsPermission = state.isSignedIn &&
        (backupState.needsDriveFilePermission || (state.backupDownloadedChapters && !state.hasDriveFileAccess))

    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = mokoStringResource(MR.strings.meowmi_sync_section_chapter_backup),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                Text(
                    text = mokoStringResource(
                        MR.strings.meowmi_sync_chapter_backup_count,
                        backupState.backedUpCount,
                    ),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        SyncToggleRow(
            title = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_toggle_title),
            subtitle = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_toggle_subtitle),
            checked = state.backupDownloadedChapters,
            onCheckedChange = onBackupToggleChanged,
        )

        AnimatedVisibility(visible = state.backupDownloadedChapters) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Drive copies are kept when you delete locally",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Removing a chapter or series from this device never deletes its Google Drive " +
                                "backup. Only an explicit Trash action moves a backup to Drive Trash.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                SyncToggleRow(
                    title = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_wifi_title),
                    subtitle = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_wifi_subtitle),
                    checked = state.backupWifiOnly,
                    onCheckedChange = onWifiOnlyChanged,
                )
            }
        }

        if (backupState.isRunning) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }

        if (!backupState.statusText.isNullOrBlank()) {
            Text(
                text = backupState.statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (!backupState.lastError.isNullOrBlank()) {
            Text(
                text = backupState.lastError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (needsPermission) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_permission_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Button(
                        onClick = onGrantAccessClick,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_grant_access),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (state.isSignedIn) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onBackupExistingClick,
                    enabled = state.backupDownloadedChapters && !backupState.isRunning,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(18.dp),
                    )
                    Text(
                        text = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_action_backup_all),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = onRestoreFromDriveClick,
                    enabled = !backupState.isRunning,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Download,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(18.dp),
                    )
                    Text(
                        text = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_action_restore),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            Text(
                text = mokoStringResource(MR.strings.meowmi_sync_chapter_backup_sign_in_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SyncToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 48.dp)
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = null,
        )
    }
}

@Composable
private fun SetupInfoCard(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    packageName: String,
    signingSha1: String,
    onCopySha1: () -> Unit,
) {
    SectionCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .sizeIn(minHeight = 44.dp)
                .clickable(onClick = onToggleExpanded),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.meowmi_sync_setup_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = if (expanded) {
                    MaterialSymbols.Rounded.KeyboardArrowUp
                } else {
                    MaterialSymbols.Rounded.KeyboardArrowDown
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.meowmi_sync_setup_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.meowmi_sync_setup_package_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = packageName,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.meowmi_sync_setup_sha1_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = signingSha1.ifBlank {
                                    stringResource(R.string.meowmi_sync_setup_sha1_unavailable)
                                },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                OutlinedButton(
                    onClick = onCopySha1,
                    enabled = signingSha1.isNotBlank(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.meowmi_sync_action_copy_sha1),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}

@Suppress("DEPRECATION")
private fun computeSigningCertSha1(context: Context): String {
    return try {
        val packageManager = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
            val signingInfo = info.signingInfo ?: return ""
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNATURES,
            ).signatures
        }
        val certBytes = signatures?.firstOrNull()?.toByteArray() ?: return ""
        val digest = MessageDigest.getInstance("SHA-1").digest(certBytes)
        digest.joinToString(":") { byte -> "%02X".format(byte) }
    } catch (_: Exception) {
        ""
    }
}
