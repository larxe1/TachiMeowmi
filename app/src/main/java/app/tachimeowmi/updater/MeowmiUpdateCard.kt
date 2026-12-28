package app.tachimeowmi.updater

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.R
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihon.icons.materialsymbols.rounded.KeyboardArrowUp
import tachiyomi.presentation.core.theme.MeowmiHealthColors

private val CardShape = RoundedCornerShape(14.dp)
private val ActionShape = RoundedCornerShape(10.dp)
private val ActionPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)

/**
 * App version and updater in one card. On the More screen it doubles as the app's identity: pass the seal as
 * [leading] and the app name as [title].
 */
@Composable
fun MeowmiUpdateCard(
    modifier: Modifier = Modifier,
    title: String = stringResource(R.string.meowmi_updater_title),
    leading: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val manager = remember(context) { AppUpdateManager.getInstance(context) }
    val state by manager.state.collectAsState()
    var notesExpanded by remember { mutableStateOf(false) }

    val versionChip = stringResource(
        R.string.meowmi_updater_version_chip,
        BuildConfig.VERSION_NAME.removePrefix("v"),
    )

    val releaseForNotes = when (val current = state) {
        is AppUpdateState.Available -> current.release
        is AppUpdateState.Downloading -> current.release
        is AppUpdateState.Verifying -> current.release
        is AppUpdateState.PermissionRequired -> current.release
        is AppUpdateState.Installing -> current.release
        is AppUpdateState.UserConfirmationRequired -> current.release
        else -> null
    }

    val statusText: String?
    val statusDotColor: Color
    val statusTextColor: Color
    when (val current = state) {
        AppUpdateState.Idle -> {
            statusText = null
            statusDotColor = Color.Transparent
            statusTextColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        AppUpdateState.Checking -> {
            statusText = stringResource(R.string.meowmi_updater_state_checking)
            statusDotColor = MaterialTheme.colorScheme.primary
            statusTextColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        is AppUpdateState.UpToDate -> {
            if (current.noPublishedRelease) {
                statusText = stringResource(R.string.meowmi_updater_state_up_to_date_no_release)
                statusDotColor = MeowmiHealthColors.healthy()
                statusTextColor = MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                statusText = stringResource(R.string.meowmi_updater_state_up_to_date)
                statusDotColor = MeowmiHealthColors.healthy()
                statusTextColor = MeowmiHealthColors.healthy()
            }
        }
        is AppUpdateState.Available -> {
            statusText = stringResource(R.string.meowmi_updater_state_available, current.release.version)
            statusDotColor = MaterialTheme.colorScheme.primary
            statusTextColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.Downloading -> {
            statusText = if (current.totalBytes > 0L) {
                val percent = ((current.bytesDownloaded * 100L) / current.totalBytes).toInt().coerceIn(0, 100)
                stringResource(R.string.meowmi_updater_state_downloading, percent)
            } else {
                stringResource(R.string.meowmi_updater_state_downloading_indeterminate)
            }
            statusDotColor = MaterialTheme.colorScheme.primary
            statusTextColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.Verifying -> {
            statusText = stringResource(R.string.meowmi_updater_state_verifying)
            statusDotColor = MaterialTheme.colorScheme.primary
            statusTextColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.PermissionRequired -> {
            statusText = stringResource(R.string.meowmi_updater_state_permission)
            statusDotColor = MeowmiHealthColors.warning()
            statusTextColor = MeowmiHealthColors.warning()
        }
        is AppUpdateState.Installing -> {
            statusText = stringResource(R.string.meowmi_updater_state_installing)
            statusDotColor = MaterialTheme.colorScheme.primary
            statusTextColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.UserConfirmationRequired -> {
            statusText = stringResource(R.string.meowmi_updater_state_confirm)
            statusDotColor = MeowmiHealthColors.warning()
            statusTextColor = MeowmiHealthColors.warning()
        }
        is AppUpdateState.Error -> {
            statusText = current.message
            statusDotColor = MeowmiHealthColors.dead()
            statusTextColor = MeowmiHealthColors.dead()
        }
    }

    val isErrorState = state is AppUpdateState.Error

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = CardShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                leading?.invoke()
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FlowRow(
                        itemVerticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = title,
                            style = if (leading != null) {
                                MaterialTheme.typography.titleMedium
                            } else {
                                MaterialTheme.typography.titleSmall
                            },
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                text = versionChip,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    if (statusText != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(statusDotColor),
                            )
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.bodySmall,
                                color = statusTextColor,
                                maxLines = if (isErrorState) 3 else 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                UpdateActionButton(
                    state = state,
                    manager = manager,
                )
            }

            when (val current = state) {
                AppUpdateState.Checking,
                is AppUpdateState.Verifying,
                is AppUpdateState.Installing,
                -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                }
                is AppUpdateState.Downloading -> {
                    if (current.totalBytes > 0L) {
                        val progress = (current.bytesDownloaded.toFloat() / current.totalBytes.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        )
                    } else {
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
                is AppUpdateState.UserConfirmationRequired -> {
                    TextButton(
                        onClick = { manager.openFileProviderFallback() },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_updater_action_open_installer),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                else -> Unit
            }

            val releaseNotes = releaseForNotes?.releaseNotes.orEmpty()
            if (releaseNotes.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { notesExpanded = !notesExpanded },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        modifier = Modifier.align(Alignment.Start),
                    ) {
                        Text(
                            text = stringResource(
                                if (notesExpanded) {
                                    R.string.meowmi_updater_action_notes_hide
                                } else {
                                    R.string.meowmi_updater_action_notes_show
                                },
                            ),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Icon(
                            imageVector = if (notesExpanded) {
                                MaterialSymbols.Rounded.KeyboardArrowUp
                            } else {
                                MaterialSymbols.Rounded.KeyboardArrowDown
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    AnimatedVisibility(visible = notesExpanded) {
                        Text(
                            text = releaseNotes,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateActionButton(
    state: AppUpdateState,
    manager: AppUpdateManager,
) {
    val brandTonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.primary,
    )

    when (val current = state) {
        AppUpdateState.Idle,
        is AppUpdateState.UpToDate,
        -> {
            FilledTonalButton(
                onClick = { manager.checkForUpdate() },
                shape = ActionShape,
                colors = brandTonalColors,
                contentPadding = ActionPadding,
                modifier = Modifier.heightIn(min = 34.dp),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_updater_action_check),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        AppUpdateState.Checking,
        is AppUpdateState.Verifying,
        is AppUpdateState.Installing,
        -> {
            FilledTonalButton(
                onClick = {},
                enabled = false,
                shape = ActionShape,
                colors = ButtonDefaults.filledTonalButtonColors(
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                contentPadding = ActionPadding,
                modifier = Modifier.heightIn(min = 34.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        is AppUpdateState.Available -> {
            Button(
                onClick = { manager.startUpdate(current.release) },
                shape = ActionShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                contentPadding = ActionPadding,
                modifier = Modifier.heightIn(min = 34.dp),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_updater_action_update),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        is AppUpdateState.Downloading -> {
            FilledTonalButton(
                onClick = { manager.cancelDownload() },
                shape = ActionShape,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ),
                contentPadding = ActionPadding,
                modifier = Modifier.heightIn(min = 34.dp),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_updater_action_cancel),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        is AppUpdateState.PermissionRequired -> {
            FilledTonalButton(
                onClick = { manager.retryCachedInstall() },
                shape = ActionShape,
                colors = brandTonalColors,
                contentPadding = ActionPadding,
                modifier = Modifier.heightIn(min = 34.dp),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_updater_action_allow_installs),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        is AppUpdateState.UserConfirmationRequired -> {
            FilledTonalButton(
                onClick = { manager.confirmPendingInstall() },
                shape = ActionShape,
                colors = brandTonalColors,
                contentPadding = ActionPadding,
                modifier = Modifier.heightIn(min = 34.dp),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_updater_action_tap_to_install),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        is AppUpdateState.Error -> {
            if (current.retryable || current.apkPath != null) {
                FilledTonalButton(
                    onClick = {
                        if (!current.uninstallRequired && current.apkPath != null) {
                            manager.retryCachedInstall()
                        } else {
                            manager.checkForUpdate()
                        }
                    },
                    shape = ActionShape,
                    colors = brandTonalColors,
                    contentPadding = ActionPadding,
                    modifier = Modifier.heightIn(min = 34.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_updater_action_retry),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
