package eu.kanade.presentation.browse

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.data.SourceHealthRecord
import app.tachimeowmi.data.SourceHealthStatus
import app.tachimeowmi.extension.AvailableRowMeta
import app.tachimeowmi.extension.MeowmiKnownStores
import app.tachimeowmi.extension.MeowmiStoreOverlap
import app.tachimeowmi.ui.migration.MeowmiBatchMigrateScreen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.browse.components.BaseBrowseItem
import eu.kanade.presentation.browse.components.ExtensionIcon
import eu.kanade.presentation.browse.components.ExtensionPill
import eu.kanade.presentation.browse.components.label
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.presentation.more.settings.screen.SettingsBrowseScreen
import eu.kanade.presentation.more.settings.screen.browse.ExtensionStoresScreen
import eu.kanade.presentation.util.LocalBackPress
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.rememberRequestPackageInstallsPermissionState
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionContentFilter
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionUiModel
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionsViewModel
import eu.kanade.tachiyomi.ui.browse.extension.InstalledExtensionSort
import eu.kanade.tachiyomi.util.system.LocaleHelper
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.launchRequestPackageInstallsPermission
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Download
import mihon.icons.materialsymbols.rounded.Info
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihon.icons.materialsymbols.rounded.Public
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.Settings
import mihon.icons.materialsymbols.rounded.SwapCalls
import mihon.icons.materialsymbols.rounded.VerifiedUser
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.components.material.topSmallPaddingValues
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import tachiyomi.presentation.core.theme.header
import tachiyomi.presentation.core.util.plus
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
fun ExtensionScreen(
    state: ExtensionsViewModel.State,
    contentPadding: PaddingValues,
    searchQuery: String?,
    onLongClickItem: (Extension) -> Unit,
    onClickItemCancel: (Extension) -> Unit,
    onOpenWebView: (Extension.Available) -> Unit,
    onInstallExtension: (Extension.Available) -> Unit,
    onUninstallExtension: (Extension.Installed) -> Unit,
    onUpdateExtension: (Extension.Installed) -> Unit,
    onTrustExtension: (Extension.NotLoaded) -> Unit,
    onOpenExtension: (Extension.Loaded) -> Unit,
    onClickUpdateAll: () -> Unit,
    onRefresh: () -> Unit,
    onCheckSources: (() -> Unit)? = null,
    onMigrateSource: ((Long) -> Unit)? = null,
    onSelectContentFilter: ((ExtensionContentFilter) -> Unit)? = null,
    onSelectInstalledSort: ((InstalledExtensionSort) -> Unit)? = null,
    onInstallExtensionOffer: ((Extension.Available) -> Unit)? = null,
    onOpenExtensionStores: (() -> Unit)? = null,
) {
    val navigator = LocalNavigator.currentOrThrow
    val needsFallbackViewModel = onCheckSources == null ||
        onSelectContentFilter == null ||
        onSelectInstalledSort == null ||
        onInstallExtensionOffer == null
    val fallbackViewModel = if (needsFallbackViewModel) metroViewModel<ExtensionsViewModel>() else null
    val handleCheckSources: () -> Unit = onCheckSources ?: {
        fallbackViewModel?.checkInstalledSources()
        Unit
    }
    val handleMigrateSource = onMigrateSource ?: { sourceId -> navigator.push(MeowmiBatchMigrateScreen(sourceId)) }
    val handleSelectContentFilter: (ExtensionContentFilter) -> Unit = onSelectContentFilter ?: { filter ->
        fallbackViewModel?.setContentFilter(filter)
        Unit
    }
    val handleSelectInstalledSort: (InstalledExtensionSort) -> Unit = onSelectInstalledSort ?: { sort ->
        fallbackViewModel?.setInstalledSort(sort)
        Unit
    }
    val handleInstallExtensionOffer: (Extension.Available) -> Unit = onInstallExtensionOffer ?: { offer ->
        fallbackViewModel?.installExtensionOffer(offer)
        Unit
    }
    val handleOpenExtensionStores: () -> Unit = onOpenExtensionStores ?: {
        navigator.push(ExtensionStoresScreen())
    }
    val openBrowseSettings: () -> Unit = {
        navigator.push(BrowseSettingsShortcutScreen())
    }

    PullRefresh(
        refreshing = state.isRefreshing,
        onRefresh = onRefresh,
        enabled = !state.isLoading,
    ) {
        when {
            state.isLoading -> LoadingScreen(Modifier.padding(contentPadding))
            state.isEmpty -> {
                val msg = if (!searchQuery.isNullOrEmpty()) {
                    MR.strings.no_results_found
                } else {
                    MR.strings.empty_screen
                }
                val hasActiveFilter = state.contentFilter != ExtensionContentFilter.ALL
                Column(modifier = Modifier.padding(contentPadding)) {
                    if (hasActiveFilter) {
                        ExtensionFilterSortBar(
                            state = state,
                            showInstalledSort = false,
                            onSelectContentFilter = handleSelectContentFilter,
                            onSelectInstalledSort = handleSelectInstalledSort,
                            onOpenBrowseSettings = openBrowseSettings,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = MaterialTheme.padding.small),
                        )
                    }
                    EmptyScreen(
                        stringRes = msg,
                        modifier = Modifier.weight(1f),
                        actions = listOf(
                            EmptyScreenAction(
                                stringRes = MR.strings.extensionStores,
                                icon = MaterialSymbols.Rounded.Settings,
                                onClick = handleOpenExtensionStores,
                            ),
                        ),
                    )
                }
            }
            else -> {
                ExtensionContent(
                    state = state,
                    contentPadding = contentPadding,
                    onLongClickItem = onLongClickItem,
                    onClickItemCancel = onClickItemCancel,
                    onOpenWebView = onOpenWebView,
                    onInstallExtension = onInstallExtension,
                    onUninstallExtension = onUninstallExtension,
                    onUpdateExtension = onUpdateExtension,
                    onTrustExtension = onTrustExtension,
                    onOpenExtension = onOpenExtension,
                    onClickUpdateAll = onClickUpdateAll,
                    onCheckSources = handleCheckSources,
                    onMigrateSource = handleMigrateSource,
                    onSelectContentFilter = handleSelectContentFilter,
                    onSelectInstalledSort = handleSelectInstalledSort,
                    onInstallExtensionOffer = handleInstallExtensionOffer,
                    onOpenExtensionStores = handleOpenExtensionStores,
                    onOpenBrowseSettings = openBrowseSettings,
                )
            }
        }
    }
}

private class BrowseSettingsShortcutScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        CompositionLocalProvider(LocalBackPress provides navigator::pop) {
            SettingsBrowseScreen.Content()
        }
    }
}

@Composable
private fun ExtensionContent(
    state: ExtensionsViewModel.State,
    contentPadding: PaddingValues,
    onLongClickItem: (Extension) -> Unit,
    onClickItemCancel: (Extension) -> Unit,
    onOpenWebView: (Extension.Available) -> Unit,
    onInstallExtension: (Extension.Available) -> Unit,
    onUninstallExtension: (Extension.Installed) -> Unit,
    onUpdateExtension: (Extension.Installed) -> Unit,
    onTrustExtension: (Extension.NotLoaded) -> Unit,
    onOpenExtension: (Extension.Loaded) -> Unit,
    onClickUpdateAll: () -> Unit,
    onCheckSources: () -> Unit,
    onMigrateSource: (Long) -> Unit,
    onSelectContentFilter: (ExtensionContentFilter) -> Unit,
    onSelectInstalledSort: (InstalledExtensionSort) -> Unit,
    onInstallExtensionOffer: (Extension.Available) -> Unit,
    onOpenExtensionStores: () -> Unit,
    onOpenBrowseSettings: () -> Unit,
) {
    val context = LocalContext.current
    var notLoadedState by remember { mutableStateOf<Extension.NotLoaded?>(null) }
    var storePickerMeta by remember { mutableStateOf<AvailableRowMeta?>(null) }
    val installGranted = rememberRequestPackageInstallsPermissionState(initialValue = true)
    val hasInstalledExtensions = remember(state.items) {
        state.items.keys.any {
            it is ExtensionUiModel.Header.Resource && it.textRes == MR.strings.ext_installed
        }
    }

    FastScrollLazyColumn(
        contentPadding = contentPadding + topSmallPaddingValues + PaddingValues(bottom = 12.dp),
    ) {
        if (!installGranted && state.installer?.requiresSystemPermission == true) {
            item(key = "extension-permissions-warning") {
                WarningBanner(
                    textRes = MR.strings.ext_permission_install_apps_warning,
                    modifier = Modifier.clickable {
                        context.launchRequestPackageInstallsPermission()
                    },
                )
            }
        }

        item(key = "meowmi-check-sources-row", contentType = "probe-action") {
            CheckSourcesRow(
                isProbing = state.isProbingHealth,
                progress = state.probeProgress,
                onClickOpenStores = onOpenExtensionStores,
                onClickCheck = onCheckSources,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.extraSmall),
            )
        }

        item(key = "meowmi-filter-sort-bar", contentType = "filter-sort") {
            ExtensionFilterSortBar(
                state = state,
                showInstalledSort = hasInstalledExtensions ||
                    state.installedSort != InstalledExtensionSort.ALPHABETICAL,
                onSelectContentFilter = onSelectContentFilter,
                onSelectInstalledSort = onSelectInstalledSort,
                onOpenBrowseSettings = onOpenBrowseSettings,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        state.items.forEach { (header, items) ->
            item(
                contentType = "header",
                key = "extensionHeader-${header.hashCode()}",
            ) {
                when (header) {
                    is ExtensionUiModel.Header.Resource -> {
                        val action: @Composable RowScope.() -> Unit =
                            if (header.textRes == MR.strings.ext_updates_pending) {
                                {
                                    Button(onClick = { onClickUpdateAll() }) {
                                        Text(
                                            text = stringResource(MR.strings.ext_update_all),
                                            style = LocalTextStyle.current.copy(
                                                color = MaterialTheme.colorScheme.onPrimary,
                                            ),
                                        )
                                    }
                                }
                            } else {
                                {}
                            }
                        ExtensionHeader(
                            textRes = header.textRes,
                            modifier = Modifier.animateItem(),
                            action = action,
                        )
                    }
                    is ExtensionUiModel.Header.Text -> {
                        ExtensionHeader(
                            text = header.text,
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
            }

            items(
                items = items,
                contentType = { "item" },
                key = { item ->
                    when (item.extension) {
                        is Extension.NotLoaded -> "extension-not-loaded-${item.hashCode()}"
                        is Extension.Loaded -> "extension-loaded-${item.hashCode()}"
                        is Extension.Available -> "extension-available-${item.hashCode()}"
                    }
                },
            ) { item ->
                val extHealth = remember(item.extension, state.healthMap) {
                    resolveWorstHealth(item.extension, state.healthMap)
                }
                val migrateSourceId = remember(item.extension, state.healthMap) {
                    resolveMigrateSourceId(item.extension, state.healthMap)
                }
                val maxSpeedKbps = remember(item.extension, state.healthMap) {
                    (item.extension as? Extension.Loaded)
                        ?.sources
                        ?.maxOfOrNull { state.healthMap[it.id]?.avgSpeedKbps ?: 0 }
                        ?: 0
                }
                val libraryCount = remember(item.extension, state.libraryCountBySourceId) {
                    (item.extension as? Extension.Loaded)
                        ?.sources
                        ?.sumOf { state.libraryCountBySourceId[it.id] ?: 0 }
                        ?: 0
                }

                ExtensionItem(
                    modifier = Modifier.animateItem(),
                    item = item,
                    health = extHealth,
                    maxSpeedKbps = maxSpeedKbps,
                    libraryCount = libraryCount,
                    migrateSourceId = migrateSourceId,
                    onClickItem = {
                        when (it) {
                            is Extension.Available -> onInstallExtension(it)
                            is Extension.Loaded -> onOpenExtension(it)
                            is Extension.NotLoaded -> {
                                notLoadedState = it
                            }
                        }
                    },
                    onLongClickItem = onLongClickItem,
                    onClickItemSecondaryAction = {
                        when (it) {
                            is Extension.Available -> onOpenWebView(it)
                            is Extension.Loaded -> onOpenExtension(it)
                            is Extension.NotLoaded -> {
                                notLoadedState = it
                            }
                        }
                    },
                    onClickItemCancel = onClickItemCancel,
                    onClickItemAction = {
                        when (it) {
                            is Extension.Available -> onInstallExtension(it)
                            is Extension.Loaded -> {
                                if (it.hasUpdate) {
                                    onUpdateExtension(it)
                                } else {
                                    onOpenExtension(it)
                                }
                            }
                            is Extension.NotLoaded -> {
                                if (it.hasUpdate) {
                                    onUpdateExtension(it)
                                } else {
                                    notLoadedState = it
                                }
                            }
                        }
                    },
                    onClickMigrate = onMigrateSource,
                    onClickStorePicker = { meta -> storePickerMeta = meta },
                )
            }
        }
    }
    storePickerMeta?.let { meta ->
        ExtensionStorePickerDialog(
            meta = meta,
            onSelectOffer = { offer ->
                onInstallExtensionOffer(offer)
                storePickerMeta = null
            },
            onDismissRequest = { storePickerMeta = null },
        )
    }
    notLoadedState?.let { extension ->
        val dismiss = { notLoadedState = null }
        if (extension.reason is Extension.NotLoaded.Reason.Untrusted) {
            ExtensionTrustDialog(
                onClickConfirm = {
                    onTrustExtension(extension)
                    dismiss()
                },
                onClickDismiss = {
                    onUninstallExtension(extension)
                    dismiss()
                },
                onDismissRequest = dismiss,
            )
        } else {
            ExtensionNotLoadedDialog(
                reason = extension.reason,
                onClickUninstall = {
                    onUninstallExtension(extension)
                    dismiss()
                },
                onDismissRequest = dismiss,
            )
        }
    }
}

@Composable
private fun CheckSourcesRow(
    isProbing: Boolean,
    progress: Pair<Int, Int>?,
    onClickOpenStores: () -> Unit,
    onClickCheck: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
    ) {
        OutlinedButton(
            onClick = onClickOpenStores,
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        ) {
            Text(
                text = stringResource(MR.strings.extensionStores),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FilledTonalButton(
            onClick = onClickCheck,
            enabled = !isProbing,
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        ) {
            if (isProbing) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .size(14.dp),
                    strokeWidth = 2.dp,
                )
                val (done, total) = progress ?: (0 to 0)
                Text(
                    text = androidStringResource(R.string.meowmi_browse_checking_sources, done, total),
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = androidStringResource(R.string.meowmi_browse_check_sources),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ExtensionFilterSortBar(
    state: ExtensionsViewModel.State,
    showInstalledSort: Boolean,
    onSelectContentFilter: (ExtensionContentFilter) -> Unit,
    onSelectInstalledSort: (InstalledExtensionSort) -> Unit,
    onOpenBrowseSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }
    val disabledWarning = when (state.contentFilter) {
        ExtensionContentFilter.MIXED -> ContentWarning.MIXED.takeIf { it !in state.enabledContentWarnings }
        ExtensionContentFilter.NSFW -> ContentWarning.NSFW.takeIf { it !in state.enabledContentWarnings }
        else -> null
    }

    Column(
        modifier = modifier.padding(bottom = MaterialTheme.padding.extraSmall),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = MaterialTheme.padding.medium),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExtensionContentFilter.entries.forEach { filter ->
                FilterChip(
                    selected = state.contentFilter == filter,
                    onClick = { onSelectContentFilter(filter) },
                    label = {
                        Text(
                            text = androidStringResource(filter.labelRes()),
                            maxLines = 1,
                        )
                    },
                )
            }

            if (showInstalledSort) {
                Box {
                    OutlinedButton(
                        onClick = { sortMenuExpanded = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = androidStringResource(state.installedSort.labelRes()),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                        )
                        Icon(
                            imageVector = MaterialSymbols.Rounded.KeyboardArrowDown,
                            contentDescription = androidStringResource(R.string.meowmi_browse_installed_sort_label),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = sortMenuExpanded,
                        onDismissRequest = { sortMenuExpanded = false },
                    ) {
                        InstalledExtensionSort.entries.forEach { sort ->
                            DropdownMenuItem(
                                text = { Text(text = androidStringResource(sort.labelRes())) },
                                onClick = {
                                    sortMenuExpanded = false
                                    onSelectInstalledSort(sort)
                                },
                            )
                        }
                    }
                }
            }
        }

        if (showInstalledSort) {
            Text(
                text = androidStringResource(R.string.meowmi_browse_installed_sort_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium),
            )
        }

        if (disabledWarning != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MaterialTheme.padding.medium),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    val hintRes = if (disabledWarning == ContentWarning.NSFW) {
                        R.string.meowmi_browse_warning_disabled_nsfw
                    } else {
                        R.string.meowmi_browse_warning_disabled_mixed
                    }
                    Text(
                        text = androidStringResource(hintRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onOpenBrowseSettings,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = androidStringResource(R.string.meowmi_browse_open_settings),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

private fun ExtensionContentFilter.labelRes(): Int = when (this) {
    ExtensionContentFilter.ALL -> R.string.meowmi_browse_filter_all
    ExtensionContentFilter.SFW -> R.string.meowmi_browse_filter_sfw
    ExtensionContentFilter.MIXED -> R.string.meowmi_browse_filter_mixed
    ExtensionContentFilter.NSFW -> R.string.meowmi_browse_filter_nsfw
}

private fun InstalledExtensionSort.labelRes(): Int = when (this) {
    InstalledExtensionSort.ALPHABETICAL -> R.string.meowmi_browse_sort_alpha
    InstalledExtensionSort.FASTEST -> R.string.meowmi_browse_sort_fastest
    InstalledExtensionSort.HEALTHIEST -> R.string.meowmi_browse_sort_healthiest
    InstalledExtensionSort.MOST_IN_LIBRARY -> R.string.meowmi_browse_sort_library
}

private fun resolveWorstHealth(
    extension: Extension,
    healthMap: Map<Long, SourceHealthRecord>,
): SourceHealthRecord? {
    if (extension !is Extension.Loaded) return null
    val records = extension.sources.mapNotNull { healthMap[it.id] }
    if (records.isEmpty()) return null
    return records.maxByOrNull { record ->
        when (record.status) {
            SourceHealthStatus.DEAD -> 4
            SourceHealthStatus.CLOUDFLARE -> 3
            SourceHealthStatus.THROTTLED -> 2
            SourceHealthStatus.HEALTHY -> 1
        }
    }
}

private fun resolveMigrateSourceId(
    extension: Extension,
    healthMap: Map<Long, SourceHealthRecord>,
): Long? {
    if (extension !is Extension.Loaded) return null
    val deadSource = extension.sources.firstOrNull { healthMap[it.id]?.status == SourceHealthStatus.DEAD }
    if (deadSource != null) return deadSource.id
    if (extension.isObsolete) return extension.sources.firstOrNull()?.id
    return null
}

@Composable
private fun ExtensionItem(
    item: ExtensionUiModel.Item,
    health: SourceHealthRecord?,
    maxSpeedKbps: Int,
    libraryCount: Int,
    migrateSourceId: Long?,
    onClickItem: (Extension) -> Unit,
    onLongClickItem: (Extension) -> Unit,
    onClickItemCancel: (Extension) -> Unit,
    onClickItemAction: (Extension) -> Unit,
    onClickItemSecondaryAction: (Extension) -> Unit,
    onClickMigrate: (Long) -> Unit,
    onClickStorePicker: (AvailableRowMeta) -> Unit,
    modifier: Modifier = Modifier,
) {
    val (extension, installStep, offerMeta) = item
    val store = when (extension) {
        is Extension.Available -> extension.store
        is Extension.Installed -> extension.store
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
    ) {
        BaseBrowseItem(
            onClickItem = { onClickItem(extension) },
            onLongClickItem = { onLongClickItem(extension) },
            icon = {
                ExtensionItemIcon(extension = extension, installStep = installStep)
            },
            action = {
                ExtensionItemActions(
                    extension = extension,
                    installStep = installStep,
                    migrateSourceId = migrateSourceId,
                    onClickItemCancel = onClickItemCancel,
                    onClickItemAction = onClickItemAction,
                    onClickItemSecondaryAction = onClickItemSecondaryAction,
                    onClickMigrate = onClickMigrate,
                )
            },
        ) {
            ExtensionItemContent(
                extension = extension,
                installStep = installStep,
                store = store,
                health = health,
                maxSpeedKbps = maxSpeedKbps,
                libraryCount = libraryCount,
                offerMeta = offerMeta,
                onClickStorePicker = onClickStorePicker,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ExtensionItemContent(
    extension: Extension,
    installStep: InstallStep,
    store: ExtensionStore?,
    health: SourceHealthRecord?,
    maxSpeedKbps: Int,
    libraryCount: Int,
    offerMeta: AvailableRowMeta?,
    onClickStorePicker: (AvailableRowMeta) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(start = MaterialTheme.padding.medium),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = extension.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )

        if (store != null) {
            Text(
                text = store.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        ExtensionItemMetadata(
            extension = extension,
            installStep = installStep,
            health = health,
            maxSpeedKbps = maxSpeedKbps,
            libraryCount = libraryCount,
            offerMeta = offerMeta,
            onClickStorePicker = onClickStorePicker,
        )
    }
}

@Composable
private fun ExtensionItemIcon(
    extension: Extension,
    installStep: InstallStep,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.size(48.dp),
        contentAlignment = Alignment.Center,
    ) {
        val idle = installStep.isCompleted()
        if (!idle) {
            CircularProgressIndicator(
                modifier = Modifier.size(48.dp),
                strokeWidth = 2.dp,
            )
        }

        val padding by animateDpAsState(
            targetValue = if (idle) 0.dp else 8.dp,
            label = "iconPadding",
        )
        ExtensionIcon(
            extension = extension,
            modifier = Modifier
                .matchParentSize()
                .padding(padding),
        )
    }
}

/**
 * Plain text for what an extension simply is, pills for the few things worth noticing about it.
 * Won't look good when it wraps, but it's not like overflowing content can be ellipsized.
 */
@Composable
private fun ExtensionItemMetadata(
    extension: Extension,
    installStep: InstallStep,
    health: SourceHealthRecord?,
    maxSpeedKbps: Int,
    libraryCount: Int,
    offerMeta: AvailableRowMeta?,
    onClickStorePicker: (AvailableRowMeta) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall / 2),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val facts = listOfNotNull(
            (extension as? Extension.Loaded)
                ?.lang
                ?.takeIf { it.isNotEmpty() }
                ?.let { LocaleHelper.getSourceDisplayName(it, LocalContext.current) },
            extension.versionName.takeIf { it.isNotEmpty() },
        )
        if (facts.isNotEmpty()) {
            Text(
                text = facts.joinToString(" \u2022 "),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (health != null) {
            val (color, labelRes) = when (health.status) {
                SourceHealthStatus.HEALTHY -> MeowmiHealthColors.healthy() to R.string.meowmi_browse_health_healthy
                SourceHealthStatus.CLOUDFLARE ->
                    MeowmiHealthColors.warning() to R.string.meowmi_browse_health_cloudflare
                SourceHealthStatus.THROTTLED -> MeowmiHealthColors.throttled() to R.string.meowmi_browse_health_slow
                SourceHealthStatus.DEAD -> MeowmiHealthColors.dead() to R.string.meowmi_browse_health_dead
            }
            HealthDotBadge(text = androidStringResource(labelRes), color = color)
        }

        if (extension is Extension.Loaded && maxSpeedKbps > 0) {
            ExtensionPill(
                text = androidStringResource(R.string.meowmi_browse_speed_kbps, maxSpeedKbps),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (extension is Extension.Loaded && libraryCount > 0) {
            ExtensionPill(
                text = androidStringResource(R.string.meowmi_browse_library_count, libraryCount),
                color = MaterialTheme.colorScheme.primary,
            )
        }

        if (extension is Extension.Installed && extension.hasUpdate) {
            ExtensionPill(
                text = androidStringResource(R.string.meowmi_browse_ext_update_needed),
                color = MeowmiHealthColors.warning(),
            )
        }

        if (offerMeta != null && offerMeta.storeCount > 1) {
            val primaryColor = MaterialTheme.colorScheme.primary
            Surface(
                onClick = { onClickStorePicker(offerMeta) },
                shape = MaterialTheme.shapes.small,
                color = primaryColor.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, primaryColor.copy(alpha = 0.35f)),
            ) {
                Text(
                    text = stringResource(MR.strings.ext_stores_count, offerMeta.storeCount),
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.small, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = primaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            offerMeta.newerAlternative?.let { newerOffer ->
                val warningColor = MeowmiHealthColors.warning()
                Surface(
                    onClick = { onClickStorePicker(offerMeta) },
                    shape = MaterialTheme.shapes.small,
                    color = warningColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, warningColor.copy(alpha = 0.35f)),
                ) {
                    Text(
                        text = stringResource(MR.strings.ext_newer_build_in, newerOffer.store.name),
                        modifier = Modifier.padding(horizontal = MaterialTheme.padding.small, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = warningColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        val contentWarning = if (extension is Extension.Available && offerMeta != null) {
            offerMeta.strictestWarning
        } else {
            extension.contentWarning
        }
        val notable = listOfNotNull(
            when (installStep) {
                InstallStep.Pending -> MR.strings.ext_pending
                InstallStep.Downloading -> MR.strings.ext_downloading
                InstallStep.Installing -> MR.strings.ext_installing
                else -> null
            }?.let { stringResource(it) to MaterialTheme.colorScheme.primary },
            when {
                extension is Extension.NotLoaded ->
                    extension.reason.labelRes?.let { stringResource(it) to MeowmiHealthColors.dead() }
                extension is Extension.Loaded && extension.isObsolete ->
                    androidStringResource(R.string.meowmi_browse_ext_removed) to MeowmiHealthColors.dead()
                else -> null
            },
            contentWarning.label?.let { stringResource(it.title) to it.color },
            (extension as? Extension.Loaded)
                ?.takeIf { !it.isShared }
                ?.let {
                    stringResource(MR.strings.ext_installer_private) to MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
        notable.forEach { (label, color) ->
            ExtensionPill(text = label, color = color)
        }
    }
}

@Composable
private fun HealthDotBadge(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(color = color.copy(alpha = 0.12f), shape = MaterialTheme.shapes.small)
            .padding(horizontal = MaterialTheme.padding.small, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color = color, shape = CircleShape),
        )
        Text(
            text = text,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun ExtensionItemActions(
    extension: Extension,
    installStep: InstallStep,
    migrateSourceId: Long?,
    modifier: Modifier = Modifier,
    onClickItemCancel: (Extension) -> Unit = {},
    onClickItemAction: (Extension) -> Unit = {},
    onClickItemSecondaryAction: (Extension) -> Unit = {},
    onClickMigrate: (Long) -> Unit = {},
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!installStep.isCompleted()) {
            IconButton(onClick = { onClickItemCancel(extension) }) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Close,
                    contentDescription = stringResource(MR.strings.action_cancel),
                )
            }
            return@Row
        }

        if (migrateSourceId != null) {
            IconButton(onClick = { onClickMigrate(migrateSourceId) }) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.SwapCalls,
                    tint = MeowmiHealthColors.dead(),
                    contentDescription = androidStringResource(R.string.meowmi_browse_migrate),
                )
            }
        }

        val secondaryAction = when (extension) {
            is Extension.Available -> {
                (MaterialSymbols.Rounded.Public to MR.strings.action_open_in_web_view)
                    .takeIf { extension.sources.isNotEmpty() }
            }
            is Extension.Loaded -> MaterialSymbols.Rounded.Settings to MR.strings.action_settings
            is Extension.NotLoaded -> if (extension.reason is Extension.NotLoaded.Reason.Untrusted) {
                MaterialSymbols.Rounded.VerifiedUser to MR.strings.ext_trust
            } else {
                MaterialSymbols.Rounded.Info to MR.strings.ext_not_loaded_details
            }
        }
        secondaryAction?.let { (icon, label) ->
            IconButton(onClick = { onClickItemSecondaryAction(extension) }) {
                Icon(imageVector = icon, contentDescription = stringResource(label))
            }
        }

        val action = when {
            installStep == InstallStep.Error -> MaterialSymbols.Rounded.Refresh to MR.strings.action_retry
            extension is Extension.Available -> MaterialSymbols.Rounded.Download to MR.strings.ext_install
            extension is Extension.Installed && extension.hasUpdate -> {
                MaterialSymbols.Rounded.Download to MR.strings.ext_update
            }
            else -> null
        }
        action?.let { (icon, label) ->
            IconButton(onClick = { onClickItemAction(extension) }) {
                Icon(imageVector = icon, contentDescription = stringResource(label))
            }
        }
    }
}

@Composable
private fun ExtensionHeader(
    textRes: StringResource,
    modifier: Modifier = Modifier,
    action: @Composable RowScope.() -> Unit = {},
) {
    ExtensionHeader(
        text = stringResource(textRes),
        modifier = modifier,
        action = action,
    )
}

@Composable
private fun ExtensionHeader(
    text: String,
    modifier: Modifier = Modifier,
    action: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier.padding(start = 20.dp, end = 16.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            modifier = Modifier
                .padding(vertical = 8.dp)
                .weight(1f),
            style = MaterialTheme.typography.header,
        )
        action()
    }
}

/**
 * Only the reasons the user can act on are worth naming in the row; the rest all mean "broken" to
 * them and are spelled out in [ExtensionNotLoadedDialog] instead.
 */
private val Extension.NotLoaded.Reason.labelRes: StringResource?
    get() = when (this) {
        is Extension.NotLoaded.Reason.Untrusted -> MR.strings.ext_untrusted
        Extension.NotLoaded.Reason.Filtered -> MR.strings.ext_filtered
        // The section header already says these aren't loaded; the dialog says why
        Extension.NotLoaded.Reason.Unsigned,
        Extension.NotLoaded.Reason.UnsupportedLibVersion,
        Extension.NotLoaded.Reason.Malformed,
        is Extension.NotLoaded.Reason.Failed,
        -> null
    }

private val Extension.NotLoaded.Reason.descriptionRes: StringResource
    get() = when (this) {
        is Extension.NotLoaded.Reason.Untrusted -> MR.strings.untrusted_extension_message
        Extension.NotLoaded.Reason.Filtered -> MR.strings.ext_filtered_message
        Extension.NotLoaded.Reason.Unsigned -> MR.strings.ext_unsigned_message
        Extension.NotLoaded.Reason.UnsupportedLibVersion -> MR.strings.ext_unsupported_message
        Extension.NotLoaded.Reason.Malformed -> MR.strings.ext_malformed_message
        is Extension.NotLoaded.Reason.Failed -> MR.strings.ext_load_failed_message
    }

@Composable
private fun ExtensionNotLoadedDialog(
    reason: Extension.NotLoaded.Reason,
    onClickUninstall: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.ext_not_loaded_dialog))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
                Text(text = stringResource(reason.descriptionRes))

                if (reason is Extension.NotLoaded.Reason.Failed) {
                    Text(
                        text = reason.message,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    val context = LocalContext.current
                    TextButton(
                        onClick = {
                            context.copyToClipboard(
                                label = context.stringResource(MR.strings.ext_copy_stacktrace),
                                content = reason.stackTrace,
                            )
                        },
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Text(text = stringResource(MR.strings.ext_copy_stacktrace))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onClickUninstall) {
                Text(text = stringResource(MR.strings.ext_uninstall))
            }
        },
        onDismissRequest = onDismissRequest,
    )
}

@Composable
private fun ExtensionStorePickerDialog(
    meta: AvailableRowMeta,
    onSelectOffer: (Extension.Available) -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.ext_store_picker_title))
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val preferredKey = MeowmiKnownStores.normalizeSigningKey(meta.preferredOffer.store.signingKey)
                meta.allOffers.forEach { offer ->
                    val isPreferred = MeowmiKnownStores.normalizeSigningKey(offer.store.signingKey) == preferredKey
                    StorePickerOfferCard(
                        offer = offer,
                        isPreferred = isPreferred,
                        onInstall = { onSelectOffer(offer) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        onDismissRequest = onDismissRequest,
    )
}

@Composable
private fun StorePickerOfferCard(
    offer: Extension.Available,
    isPreferred: Boolean,
    onInstall: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor = if (isPreferred) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall / 2),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = offer.store.name,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (isPreferred) {
                    ExtensionPill(
                        text = stringResource(MR.strings.ext_store_picker_preferred),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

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
                    ContentWarning.SAFE -> MR.strings.ext_content_warning_safe to MeowmiHealthColors.healthy()
                    ContentWarning.MIXED -> MR.strings.ext_content_warning_mixed to MaterialTheme.colorScheme.primary
                    ContentWarning.NSFW -> MR.strings.ext_content_warning_nsfw to MaterialTheme.colorScheme.error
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                FilledTonalButton(
                    onClick = onInstall,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(MR.strings.ext_install),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ExtensionTrustDialog(
    onClickConfirm: () -> Unit,
    onClickDismiss: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.untrusted_extension))
        },
        text = {
            Text(text = stringResource(MR.strings.untrusted_extension_message))
        },
        confirmButton = {
            TextButton(onClick = onClickConfirm) {
                Text(text = stringResource(MR.strings.ext_trust))
            }
        },
        dismissButton = {
            TextButton(onClick = onClickDismiss) {
                Text(text = stringResource(MR.strings.ext_uninstall))
            }
        },
        onDismissRequest = onDismissRequest,
    )
}
