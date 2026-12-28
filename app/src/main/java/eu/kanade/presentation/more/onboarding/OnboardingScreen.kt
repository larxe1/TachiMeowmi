package eu.kanade.presentation.more.onboarding

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import eu.kanade.domain.ui.model.ThemeMode
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.presentation.components.MeowmiRowDivider
import eu.kanade.presentation.components.MeowmiSectionGroup
import eu.kanade.presentation.components.MeowmiThemeModeSelector
import eu.kanade.presentation.more.settings.screen.SettingsDataScreen
import eu.kanade.tachiyomi.util.system.launchRequestPackageInstallsPermission
import eu.kanade.tachiyomi.util.system.telemetryIncluded
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.delay
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.MeowmiSeal
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import kotlin.time.Duration.Companion.milliseconds

private val ContentMaxWidth = 560.dp
private val ContentPadding = 16.dp
private const val PERMISSION_RECHECK_COUNT = 5
private val PermissionRecheckInterval = 400.milliseconds

/**
 * First-run setup: one page, one required choice (the storage folder), everything else optional.
 */
@Composable
fun OnboardingScreen(
    onComplete: () -> Unit,
    onRestoreBackup: () -> Unit,
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    val storagePref = remember { context.appGraph.storagePreferences.baseStorageDirectory }
    val storageDir by storagePref.collectAsState()
    val hasStorage = remember(storageDir) { storagePref.isSet() }

    val pickStorageLocation = SettingsDataScreen.storageLocationPicker(storagePref)
    val chooseFolder: () -> Unit = {
        try {
            pickStorageLocation.launch(null)
        } catch (e: ActivityNotFoundException) {
            context.toast(MR.strings.file_picker_error)
        }
    }

    Scaffold(
        bottomBar = {
            val dividerColor = MaterialTheme.colorScheme.outlineVariant
            val showDivider = scrollState.canScrollForward
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background)
                    .drawBehind {
                        if (showDivider) {
                            drawLine(
                                color = dividerColor,
                                start = Offset.Zero,
                                end = Offset(size.width, 0f),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }
                    }
                    .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                    .padding(horizontal = ContentPadding, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Button(
                    onClick = if (hasStorage) onComplete else chooseFolder,
                    modifier = Modifier
                        .widthIn(max = ContentMaxWidth - ContentPadding * 2)
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (hasStorage) {
                                MR.strings.meowmi_setup_action_start
                            } else {
                                MR.strings.meowmi_setup_action_choose_folder
                            },
                        ),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(scrollState),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = ContentMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = ContentPadding, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SetupHeader()

                MeowmiSectionGroup(title = stringResource(MR.strings.meowmi_setup_storage)) {
                    SetupRow(
                        title = stringResource(MR.strings.meowmi_setup_storage_folder),
                        subtitle = SettingsDataScreen.storageLocationText(storagePref),
                        onClick = chooseFolder,
                    ) {
                        RowActionLabel(
                            text = stringResource(
                                if (hasStorage) {
                                    MR.strings.meowmi_setup_action_change
                                } else {
                                    MR.strings.meowmi_setup_action_choose
                                },
                            ),
                        )
                    }
                    MeowmiRowDivider()
                    SetupRow(
                        title = stringResource(MR.strings.pref_restore_backup),
                        onClick = {
                            if (hasStorage) {
                                onRestoreBackup()
                            } else {
                                context.toast(MR.strings.onboarding_storage_selection_required)
                            }
                        },
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                AppearanceSection()
                PermissionsSection()
                if (telemetryIncluded) {
                    PrivacySection()
                }
            }
        }
    }
}

@Composable
private fun SetupHeader() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        MeowmiSeal(modifier = Modifier.size(72.dp))
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(MR.strings.meowmi_setup_title, stringResource(MR.strings.app_name)),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(MR.strings.meowmi_setup_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun AppearanceSection() {
    val context = LocalContext.current
    val uiPreferences = remember { context.appGraph.uiPreferences }
    val themeModePref = uiPreferences.themeMode
    val themeMode by themeModePref.collectAsState()
    val amoledPref = uiPreferences.themeDarkAmoled
    val amoled by amoledPref.collectAsState()

    MeowmiSectionGroup(title = stringResource(MR.strings.pref_category_appearance)) {
        MeowmiThemeModeSelector(
            value = themeMode,
            onSelect = {
                themeModePref.set(it)
                setAppCompatDelegateThemeMode(it)
            },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
        AnimatedVisibility(visible = themeMode != ThemeMode.LIGHT) {
            Column {
                MeowmiRowDivider()
                SetupSwitchRow(
                    title = stringResource(MR.strings.pref_dark_theme_pure_black),
                    checked = amoled,
                    onCheckedChange = {
                        amoledPref.set(it)
                        (context as? Activity)?.let(ActivityCompat::recreate)
                    },
                )
            }
        }
    }
}

@Composable
private fun PermissionsSection() {
    val context = LocalContext.current
    // Follow the activity, not the screen: a screen's own lifecycle does not resume again
    // when the user comes back from a system settings page or dialog.
    val activityLifecycle = ((LocalActivity.current as? LifecycleOwner) ?: LocalLifecycleOwner.current).lifecycle

    var installGranted by remember { mutableStateOf(false) }
    var notificationGranted by remember { mutableStateOf(false) }
    var batteryGranted by remember { mutableStateOf(false) }

    LaunchedEffect(activityLifecycle) {
        activityLifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // The system can apply a grant a moment after handing control back, so look again a few times.
            repeat(PERMISSION_RECHECK_COUNT) {
                installGranted = context.packageManager.canRequestPackageInstalls()
                notificationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
                batteryGranted = context.getSystemService<PowerManager>()
                    ?.isIgnoringBatteryOptimizations(context.packageName) == true
                delay(PermissionRecheckInterval)
            }
        }
    }

    MeowmiSectionGroup(title = stringResource(MR.strings.meowmi_setup_permissions)) {
        PermissionRow(
            title = stringResource(MR.strings.meowmi_setup_permission_install),
            subtitle = stringResource(MR.strings.meowmi_setup_permission_install_summary),
            granted = installGranted,
            onRequest = { context.launchRequestPackageInstallsPermission() },
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permissionRequester = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
                onResult = { notificationGranted = it },
            )
            MeowmiRowDivider()
            PermissionRow(
                title = stringResource(MR.strings.meowmi_setup_permission_notifications),
                subtitle = stringResource(MR.strings.meowmi_setup_permission_notifications_summary),
                granted = notificationGranted,
                onRequest = { permissionRequester.launch(Manifest.permission.POST_NOTIFICATIONS) },
            )
        }

        MeowmiRowDivider()
        PermissionRow(
            title = stringResource(MR.strings.meowmi_setup_permission_background),
            subtitle = stringResource(MR.strings.meowmi_setup_permission_background_summary),
            granted = batteryGranted,
            onRequest = {
                @SuppressLint("BatteryLife")
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = "package:${context.packageName}".toUri()
                }
                try {
                    context.startActivity(intent)
                } catch (e: ActivityNotFoundException) {
                    context.toast(MR.strings.battery_optimization_setting_activity_not_found)
                }
            },
        )
    }
}

@Composable
private fun PrivacySection() {
    val context = LocalContext.current
    val privacyPreferences = remember { context.appGraph.privacyPreferences }
    val crashlyticsPref = privacyPreferences.crashlytics
    val crashlytics by crashlyticsPref.collectAsState()
    val analyticsPref = privacyPreferences.analytics
    val analytics by analyticsPref.collectAsState()

    MeowmiSectionGroup(title = stringResource(MR.strings.pref_category_security)) {
        SetupSwitchRow(
            title = stringResource(MR.strings.onboarding_permission_crashlytics),
            subtitle = stringResource(MR.strings.onboarding_permission_crashlytics_description),
            checked = crashlytics,
            onCheckedChange = crashlyticsPref::set,
        )
        MeowmiRowDivider()
        SetupSwitchRow(
            title = stringResource(MR.strings.onboarding_permission_analytics),
            subtitle = stringResource(MR.strings.onboarding_permission_analytics_description),
            checked = analytics,
            onCheckedChange = analyticsPref::set,
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onRequest: () -> Unit,
) {
    SetupRow(
        title = title,
        subtitle = subtitle,
        onClick = onRequest.takeUnless { granted },
    ) {
        if (granted) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Check,
                contentDescription = stringResource(MR.strings.meowmi_setup_permission_allowed),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
        } else {
            RowActionLabel(text = stringResource(MR.strings.meowmi_setup_action_allow))
        }
    }
}

@Composable
private fun SetupRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(
                if (onClick != null) {
                    Modifier.clickable(role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RowText(title = title, subtitle = subtitle, modifier = Modifier.weight(1f))
        trailing()
    }
}

@Composable
private fun SetupSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RowText(title = title, subtitle = subtitle, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun RowText(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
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
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RowActionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
    )
}
