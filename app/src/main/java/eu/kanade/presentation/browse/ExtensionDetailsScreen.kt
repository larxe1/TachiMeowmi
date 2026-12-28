package eu.kanade.presentation.browse

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.DisplayMetrics
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.tachimeowmi.extension.MeowmiKnownStores
import app.tachimeowmi.extension.MeowmiStoreOverlap
import app.tachimeowmi.extension.SwitchStoreTarget
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.extension.interactor.ExtensionSourceItem
import eu.kanade.presentation.browse.components.ExtensionIcon
import eu.kanade.presentation.browse.components.ExtensionPill
import eu.kanade.presentation.browse.components.label
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.MeowmiGroupLabel
import eu.kanade.presentation.components.MeowmiGroupSegment
import eu.kanade.presentation.components.MeowmiRowDivider
import eu.kanade.presentation.components.MeowmiSectionGroup
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TrailingWidgetBuffer
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.ui.browse.extension.details.ExtensionDetailsViewModel
import eu.kanade.tachiyomi.util.system.LocaleHelper
import eu.kanade.tachiyomi.util.system.copyToClipboard
import mihon.domain.extension.model.ContentWarning
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Eyeglasses2
import mihon.icons.materialsymbols.rounded.Public
import mihon.icons.materialsymbols.rounded.Settings
import mihon.icons.materialsymbols.rounded.SwapCalls
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import tachiyomi.presentation.core.util.plus

@Composable
fun ExtensionDetailsScreen(
    navigateUp: () -> Unit,
    state: ExtensionDetailsViewModel.State.Success,
    onClickSourcePreferences: (sourceId: Long) -> Unit,
    onClickEnableAll: () -> Unit,
    onClickDisableAll: () -> Unit,
    onClickClearCookies: () -> Unit,
    onClickUninstall: () -> Unit,
    onClickSource: (sourceId: Long) -> Unit,
    onClickIncognito: (Boolean) -> Unit,
    onClickSwitchStore: () -> Unit = {},
    onSelectSwitchStoreTarget: (SwitchStoreTarget) -> Unit = {},
    onConfirmSwitchStore: () -> Unit = {},
    onCancelSwitchStore: () -> Unit = {},
    onRetrySwitchStore: () -> Unit = {},
    onDismissSwitchStore: () -> Unit = {},
    onClickCreateBackup: () -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current

    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = stringResource(MR.strings.label_extension_info),
                navigateUp = navigateUp,
                actions = {
                    AppBarActions(
                        actions = listOf(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_enable_all),
                                onClick = onClickEnableAll,
                            ),
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_disable_all),
                                onClick = onClickDisableAll,
                            ),
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.pref_clear_cookies),
                                onClick = onClickClearCookies,
                            ),
                        ),
                    )
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        ExtensionDetails(
            contentPadding = paddingValues,
            extension = state.extension,
            onClickStore = state.extension.store
                ?.contact
                ?.website
                ?.takeIf { it.isNotBlank() }
                ?.let { website -> { uriHandler.openUri(website) } },
            sources = state.sources,
            incognitoMode = state.isIncognito,
            canSwitchStore = state.switchTargets.isNotEmpty(),
            onClickSourcePreferences = onClickSourcePreferences,
            onClickUninstall = onClickUninstall,
            onClickSwitchStore = onClickSwitchStore,
            onClickSource = onClickSource,
            onClickIncognito = onClickIncognito,
        )
    }

    if (state.switchStoreState != ExtensionDetailsViewModel.SwitchStoreState.Idle) {
        SwitchStoreDialog(
            switchStoreState = state.switchStoreState,
            onSelectTarget = onSelectSwitchStoreTarget,
            onConfirm = onConfirmSwitchStore,
            onCancel = onCancelSwitchStore,
            onRetry = onRetrySwitchStore,
            onDismiss = onDismissSwitchStore,
            onClickCreateBackup = onClickCreateBackup,
        )
    }
}

@Composable
fun ExtensionDetailsSwitchingScreen(
    navigateUp: () -> Unit,
    switchStoreState: ExtensionDetailsViewModel.SwitchStoreState,
    onCancelSwitchStore: () -> Unit,
    onRetrySwitchStore: () -> Unit,
    onDismissSwitchStore: () -> Unit,
) {
    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = stringResource(MR.strings.label_extension_info),
                navigateUp = navigateUp,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentAlignment = Alignment.Center,
        ) {
            if (switchStoreState != ExtensionDetailsViewModel.SwitchStoreState.Idle) {
                SwitchStoreDialog(
                    switchStoreState = switchStoreState,
                    onSelectTarget = {},
                    onConfirm = {},
                    onCancel = onCancelSwitchStore,
                    onRetry = onRetrySwitchStore,
                    onDismiss = onDismissSwitchStore,
                    onClickCreateBackup = {},
                )
            }
        }
    }
}

@Composable
private fun ExtensionDetails(
    contentPadding: PaddingValues,
    extension: Extension.Loaded,
    onClickStore: (() -> Unit)?,
    sources: List<ExtensionSourceItem>,
    incognitoMode: Boolean,
    canSwitchStore: Boolean,
    onClickSourcePreferences: (sourceId: Long) -> Unit,
    onClickUninstall: () -> Unit,
    onClickSwitchStore: () -> Unit,
    onClickSource: (sourceId: Long) -> Unit,
    onClickIncognito: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var showContentWarning by remember { mutableStateOf(false) }
    val contentWarning = extension.contentWarning.label

    ScrollbarLazyColumn(
        contentPadding = contentPadding + PaddingValues(bottom = 24.dp),
    ) {
        if (extension.isObsolete) {
            item {
                WarningBanner(MR.strings.obsolete_extension_message)
            }
        }

        item {
            DetailsHeader(
                extension = extension,
                onClickUninstall = onClickUninstall,
                onClickAppInfo = {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", extension.pkgName, null)
                        context.startActivity(this)
                    }
                    Unit
                }.takeIf { extension.isShared },
                onClickContentWarning = {
                    showContentWarning = true
                },
            )
        }

        item {
            DetailsOptions(
                storeName = extension.store?.name,
                extIncognitoMode = incognitoMode,
                canSwitchStore = canSwitchStore,
                onClickStore = onClickStore,
                onClickSwitchStore = onClickSwitchStore,
                onExtIncognitoChange = onClickIncognito,
            )
        }

        if (sources.isNotEmpty()) {
            item {
                MeowmiGroupLabel(
                    text = stringResource(MR.strings.label_sources),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        itemsIndexed(
            items = sources,
            key = { _, source -> source.source.id },
        ) { index, source ->
            MeowmiGroupSegment(
                isFirst = index == 0,
                isLast = index == sources.lastIndex,
                modifier = Modifier
                    .animateItem()
                    .padding(horizontal = 16.dp),
            ) {
                SourceSwitchPreference(
                    source = source,
                    onClickSourcePreferences = onClickSourcePreferences,
                    onClickSource = onClickSource,
                )
            }
        }
    }
    if (showContentWarning && contentWarning != null) {
        ContentWarningDialog(
            label = contentWarning.title,
            description = contentWarning.description,
            onClickConfirm = {
                showContentWarning = false
            },
        )
    }
}

@Composable
private fun DetailsHeader(
    extension: Extension.Installed,
    onClickContentWarning: () -> Unit,
    onClickUninstall: () -> Unit,
    onClickAppInfo: (() -> Unit)?,
) {
    val context = LocalContext.current
    val contentWarning = extension.contentWarning.label
    val isPrivate = (extension as? Extension.Loaded)?.isShared == false

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.padding.medium)
            .padding(top = MaterialTheme.padding.small),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .clickable {
                    val extDebugInfo = buildString {
                        append(
                            """
                            Extension name: ${extension.name} (lang: ${extension.lang}; package: ${extension.pkgName})
                            Extension version: ${extension.versionName} (lib: ${extension.libVersion}; version code: ${extension.versionCode})
                            Content warning: ${extension.contentWarning}
                            """.trimIndent(),
                        )

                        if (extension is Extension.Loaded) {
                            append("\n\n")
                            appendLine(
                                """
                                Update available: ${extension.hasUpdate}
                                Orphaned: ${extension.isObsolete}
                                Shared: ${extension.isShared}
                                """.trimIndent(),
                            )
                            val store = extension.store
                            if (store != null) {
                                append("Repository: ${store.indexUrl}")
                            }
                        }
                    }
                    context.copyToClipboard("Extension Debug information", extDebugInfo)
                }
                .padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExtensionIcon(
                modifier = Modifier.size(72.dp),
                extension = extension,
                density = DisplayMetrics.DENSITY_XXXHIGH,
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = extension.name,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOf(
                        extension.versionName,
                        LocaleHelper.getSourceDisplayName(extension.lang, context),
                    ).filter { it.isNotBlank() }.joinToString(" \u2022 "),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = extension.pkgName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                if (isPrivate || contentWarning != null) {
                    FlowRow(
                        modifier = Modifier.padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                    ) {
                        if (isPrivate) {
                            ExtensionPill(text = stringResource(MR.strings.ext_installer_private))
                        }
                        if (contentWarning != null) {
                            ExtensionPill(
                                text = stringResource(contentWarning.title),
                                color = contentWarning.color,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable(onClick = onClickContentWarning),
                            )
                        }
                    }
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        ) {
            OutlinedButton(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp),
                onClick = onClickUninstall,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(
                    text = stringResource(MR.strings.ext_uninstall),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (onClickAppInfo != null) {
                OutlinedButton(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    onClick = onClickAppInfo,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                ) {
                    Text(
                        text = stringResource(MR.strings.ext_app_info),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailsOptions(
    storeName: String?,
    extIncognitoMode: Boolean,
    canSwitchStore: Boolean,
    onClickStore: (() -> Unit)?,
    onClickSwitchStore: () -> Unit,
    onExtIncognitoChange: (Boolean) -> Unit,
) {
    MeowmiSectionGroup(
        title = stringResource(MR.strings.pref_category_general),
        modifier = Modifier
            .padding(horizontal = MaterialTheme.padding.medium)
            .padding(top = MaterialTheme.padding.small),
    ) {
        TextPreferenceWidget(
            title = stringResource(MR.strings.pref_incognito_mode),
            subtitle = stringResource(MR.strings.pref_incognito_mode_extension_summary),
            icon = MaterialSymbols.Rounded.Eyeglasses2,
            widget = {
                Switch(
                    checked = extIncognitoMode,
                    onCheckedChange = null,
                    modifier = Modifier.padding(start = TrailingWidgetBuffer),
                )
            },
            onPreferenceClick = { onExtIncognitoChange(!extIncognitoMode) },
        )
        if (canSwitchStore) {
            MeowmiRowDivider()
            TextPreferenceWidget(
                title = stringResource(MR.strings.ext_switch_store),
                subtitle = storeName,
                icon = MaterialSymbols.Rounded.SwapCalls,
                onPreferenceClick = onClickSwitchStore,
            )
        }
        if (storeName != null && onClickStore != null) {
            MeowmiRowDivider()
            TextPreferenceWidget(
                title = stringResource(MR.strings.website),
                subtitle = storeName,
                icon = MaterialSymbols.Rounded.Public,
                onPreferenceClick = onClickStore,
            )
        }
    }
}

@Composable
private fun SourceSwitchPreference(
    source: ExtensionSourceItem,
    onClickSourcePreferences: (sourceId: Long) -> Unit,
    onClickSource: (sourceId: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current

    TextPreferenceWidget(
        modifier = modifier,
        title = if (source.labelAsName) {
            source.source.toString()
        } else {
            LocaleHelper.getSourceDisplayName(source.source.lang, context)
        },
        widget = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (source.source is ConfigurableSource) {
                    IconButton(onClick = { onClickSourcePreferences(source.source.id) }) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Settings,
                            contentDescription = stringResource(MR.strings.label_settings),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Switch(
                    checked = source.enabled,
                    onCheckedChange = null,
                    modifier = Modifier.padding(start = TrailingWidgetBuffer),
                )
            }
        },
        onPreferenceClick = { onClickSource(source.source.id) },
    )
}

@Composable
private fun ContentWarningDialog(
    label: StringResource,
    description: StringResource,
    onClickConfirm: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(
                text = stringResource(label),
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Text(text = stringResource(description))
        },
        confirmButton = {
            TextButton(onClick = onClickConfirm) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        onDismissRequest = onClickConfirm,
    )
}

@Composable
private fun SwitchStoreDialog(
    switchStoreState: ExtensionDetailsViewModel.SwitchStoreState,
    onSelectTarget: (SwitchStoreTarget) -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onClickCreateBackup: () -> Unit,
) {
    when (switchStoreState) {
        ExtensionDetailsViewModel.SwitchStoreState.Idle -> Unit
        is ExtensionDetailsViewModel.SwitchStoreState.Confirming -> {
            SwitchStoreConfirmDialog(
                state = switchStoreState,
                onSelectTarget = onSelectTarget,
                onConfirm = onConfirm,
                onCancel = onCancel,
                onClickCreateBackup = onClickCreateBackup,
            )
        }
        is ExtensionDetailsViewModel.SwitchStoreState.Uninstalling,
        is ExtensionDetailsViewModel.SwitchStoreState.Installing,
        is ExtensionDetailsViewModel.SwitchStoreState.Verifying,
        -> {
            SwitchStoreProgressDialog(
                state = switchStoreState,
                onCancel = onCancel,
            )
        }
        is ExtensionDetailsViewModel.SwitchStoreState.Completed -> {
            SwitchStoreCompletedDialog(
                state = switchStoreState,
                onDismiss = onDismiss,
            )
        }
        is ExtensionDetailsViewModel.SwitchStoreState.Failed -> {
            SwitchStoreFailedDialog(
                state = switchStoreState,
                onRetry = onRetry,
                onCancel = onCancel,
            )
        }
    }
}

@Composable
private fun SwitchStoreConfirmDialog(
    state: ExtensionDetailsViewModel.SwitchStoreState.Confirming,
    onSelectTarget: (SwitchStoreTarget) -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onClickCreateBackup: () -> Unit,
) {
    val selectedKey = MeowmiKnownStores.normalizeSigningKey(state.selectedTarget.offer.store.signingKey)

    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.ext_switch_store_title))
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                state.targets.forEach { target ->
                    val isSelected = MeowmiKnownStores.normalizeSigningKey(target.offer.store.signingKey) == selectedKey
                    SwitchStoreTargetCard(
                        target = target,
                        isSelected = isSelected,
                        onSelect = { onSelectTarget(target) },
                    )
                }

                SwitchStoreCompatibilityCard(target = state.selectedTarget)

                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onClickCreateBackup,
                ) {
                    Text(
                        text = stringResource(MR.strings.ext_switch_store_backup_first),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(MR.strings.ext_switch_store))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        onDismissRequest = onCancel,
    )
}

@Composable
private fun SwitchStoreTargetCard(
    target: SwitchStoreTarget,
    isSelected: Boolean,
    onSelect: () -> Unit,
) {
    val offer = target.offer
    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    }
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onSelect),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(
                selected = isSelected,
                onClick = onSelect,
                modifier = Modifier.size(24.dp),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = offer.store.name,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall / 2),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            MR.strings.ext_store_picker_meta,
                            offer.versionName,
                            MeowmiStoreOverlap.formatLibVersion(offer.libVersion),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val (ratingRes, ratingColor) = when (offer.contentWarning) {
                        ContentWarning.SAFE ->
                            MR.strings.ext_content_warning_safe to MeowmiHealthColors.healthy()
                        ContentWarning.MIXED ->
                            MR.strings.ext_content_warning_mixed to MaterialTheme.colorScheme.primary
                        ContentWarning.NSFW ->
                            MR.strings.ext_content_warning_nsfw to MaterialTheme.colorScheme.error
                    }
                    ExtensionPill(
                        text = stringResource(ratingRes),
                        color = ratingColor,
                    )
                }

                val storeDescription = MeowmiKnownStores.descriptionFor(offer.store.signingKey)
                Text(
                    text = stringResource(storeDescription.detailDescription),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SwitchStoreCompatibilityCard(
    target: SwitchStoreTarget,
) {
    val hasMissingInUse = target.missingInUseSourceIds.isNotEmpty()
    val containerColor = if (hasMissingInUse) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MeowmiHealthColors.healthy().copy(alpha = 0.12f)
    }
    val borderColor = if (hasMissingInUse) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
    } else {
        MeowmiHealthColors.healthy().copy(alpha = 0.35f)
    }
    val textColor = if (hasMissingInUse) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val message = if (hasMissingInUse) {
        stringResource(
            MR.strings.ext_switch_store_missing_sources_warning,
            target.affectedLibraryMangaCount,
            target.missingInUseSourceIds.size,
        )
    } else {
        stringResource(MR.strings.ext_switch_store_compatible)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = textColor,
        )
    }
}

@Composable
private fun SwitchStoreProgressDialog(
    state: ExtensionDetailsViewModel.SwitchStoreState,
    onCancel: () -> Unit,
) {
    val stepMessage = when (state) {
        is ExtensionDetailsViewModel.SwitchStoreState.Uninstalling -> {
            if (state.isSharedInstall) {
                stringResource(MR.strings.ext_switch_store_uninstalling_shared)
            } else {
                stringResource(MR.strings.ext_switch_store_uninstalling)
            }
        }
        is ExtensionDetailsViewModel.SwitchStoreState.Installing -> {
            stringResource(MR.strings.ext_switch_store_installing, state.target.offer.store.name)
        }
        is ExtensionDetailsViewModel.SwitchStoreState.Verifying -> {
            stringResource(MR.strings.ext_switch_store_verifying, state.target.offer.store.name)
        }
        else -> ""
    }

    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.ext_switch_store_title))
        },
        text = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 3.dp,
                )
                Text(
                    text = stepMessage,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    )
}

@Composable
private fun SwitchStoreCompletedDialog(
    state: ExtensionDetailsViewModel.SwitchStoreState.Completed,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.ext_switch_store_title))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(
                        MR.strings.ext_switch_store_done,
                        state.storeName,
                        state.loadedSourceCount,
                    ),
                )
                if (state.hadMissingInUseSources) {
                    Text(
                        text = stringResource(MR.strings.ext_switch_store_done_migrate_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(MR.strings.ext_switch_store_done_button))
            }
        },
        onDismissRequest = onDismiss,
    )
}

@Composable
private fun SwitchStoreFailedDialog(
    state: ExtensionDetailsViewModel.SwitchStoreState.Failed,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
) {
    val errorMessage = when (state.reason) {
        ExtensionDetailsViewModel.SwitchFailureReason.UNINSTALL_TIMED_OUT -> {
            stringResource(MR.strings.ext_switch_store_error_uninstall)
        }
        ExtensionDetailsViewModel.SwitchFailureReason.INSTALL_FAILED -> {
            stringResource(MR.strings.ext_switch_store_error_install, state.target.offer.store.name)
        }
        ExtensionDetailsViewModel.SwitchFailureReason.VERIFY_TIMED_OUT -> {
            stringResource(MR.strings.ext_switch_store_error_verify, state.target.offer.store.name)
        }
        ExtensionDetailsViewModel.SwitchFailureReason.NOT_LOADED_AFTER_INSTALL -> {
            stringResource(MR.strings.ext_switch_store_error_not_loaded, state.target.offer.store.name)
        }
    }

    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.ext_switch_store_title))
        },
        text = {
            Text(text = errorMessage)
        },
        confirmButton = {
            TextButton(onClick = onRetry) {
                Text(text = stringResource(MR.strings.action_retry))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        onDismissRequest = onCancel,
    )
}
