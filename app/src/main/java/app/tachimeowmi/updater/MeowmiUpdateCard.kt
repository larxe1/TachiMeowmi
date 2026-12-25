package app.tachimeowmi.updater

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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

@Composable
fun MeowmiUpdateCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val manager = remember(context) { AppUpdateManager.getInstance(context) }
    val state by manager.state.collectAsState()
    var notesExpanded by remember { mutableStateOf(false) }

    val versionLabel = stringResource(
        R.string.meowmi_updater_version_format,
        BuildConfig.VERSION_NAME,
        BuildConfig.VERSION_CODE,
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
    val statusColor: Color
    when (val current = state) {
        AppUpdateState.Idle -> {
            statusText = null
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        AppUpdateState.Checking -> {
            statusText = stringResource(R.string.meowmi_updater_state_checking)
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        is AppUpdateState.UpToDate -> {
            statusText = stringResource(R.string.meowmi_updater_state_up_to_date)
            statusColor = MeowmiHealthColors.healthy()
        }
        is AppUpdateState.Available -> {
            statusText = stringResource(R.string.meowmi_updater_state_available)
            statusColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.Downloading -> {
            statusText = if (current.totalBytes > 0L) {
                val percent = ((current.bytesDownloaded * 100L) / current.totalBytes).toInt().coerceIn(0, 100)
                stringResource(R.string.meowmi_updater_state_downloading, percent)
            } else {
                stringResource(R.string.meowmi_updater_state_downloading_indeterminate)
            }
            statusColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.Verifying -> {
            statusText = stringResource(R.string.meowmi_updater_state_verifying)
            statusColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.PermissionRequired -> {
            statusText = stringResource(R.string.meowmi_updater_state_permission)
            statusColor = MeowmiHealthColors.warning()
        }
        is AppUpdateState.Installing -> {
            statusText = stringResource(R.string.meowmi_updater_state_installing)
            statusColor = MaterialTheme.colorScheme.primary
        }
        is AppUpdateState.UserConfirmationRequired -> {
            statusText = stringResource(R.string.meowmi_updater_state_confirm)
            statusColor = MeowmiHealthColors.warning()
        }
        is AppUpdateState.Error -> {
            statusText = null
            statusColor = MeowmiHealthColors.dead()
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.meowmi_updater_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = versionLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (statusText != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelMedium,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            when (val current = state) {
                AppUpdateState.Checking,
                is AppUpdateState.Verifying,
                is AppUpdateState.Installing,
                -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp)),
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
                                .clip(RoundedCornerShape(4.dp)),
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(4.dp)),
                        )
                    }
                }
                is AppUpdateState.Error -> {
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MeowmiHealthColors.dead(),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                else -> Unit
            }

            val releaseNotes = releaseForNotes?.releaseNotes.orEmpty()
            if (releaseNotes.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { notesExpanded = !notesExpanded },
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

            when (val current = state) {
                AppUpdateState.Idle,
                is AppUpdateState.UpToDate,
                -> {
                    Button(
                        onClick = { manager.checkForUpdate() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_updater_action_check),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                AppUpdateState.Checking,
                is AppUpdateState.Verifying,
                is AppUpdateState.Installing,
                -> {
                    Button(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }
                is AppUpdateState.Available -> {
                    Button(
                        onClick = { manager.startUpdate(current.release) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_updater_action_update, current.release.version),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                is AppUpdateState.Downloading -> {
                    Button(
                        onClick = { manager.cancelDownload() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_updater_action_cancel),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                is AppUpdateState.PermissionRequired -> {
                    Button(
                        onClick = { manager.retryCachedInstall() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_updater_action_allow_installs),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                is AppUpdateState.UserConfirmationRequired -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { manager.confirmPendingInstall() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = stringResource(R.string.meowmi_updater_action_tap_to_install),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { manager.openFileProviderFallback() }) {
                            Text(
                                text = stringResource(R.string.meowmi_updater_action_open_installer),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                is AppUpdateState.Error -> {
                    if (current.retryable || current.apkPath != null) {
                        Button(
                            onClick = {
                                if (!current.uninstallRequired && current.apkPath != null) {
                                    manager.retryCachedInstall()
                                } else {
                                    manager.checkForUpdate()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.meowmi_updater_action_retry),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
