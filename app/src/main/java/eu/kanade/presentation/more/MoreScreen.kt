package eu.kanade.presentation.more

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.updater.MeowmiUpdateCard
import eu.kanade.presentation.components.MeowmiModeTile
import eu.kanade.presentation.components.MeowmiRowDivider
import eu.kanade.presentation.components.MeowmiSectionGroup
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.more.DownloadQueueState
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Label
import mihon.icons.materialsymbols.rounded.Autorenew
import mihon.icons.materialsymbols.rounded.CloudOff
import mihon.icons.materialsymbols.rounded.CollectionsBookmark
import mihon.icons.materialsymbols.rounded.Download
import mihon.icons.materialsymbols.rounded.Eyeglasses2
import mihon.icons.materialsymbols.rounded.Favorite
import mihon.icons.materialsymbols.rounded.Info
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import mihon.icons.materialsymbols.rounded.QueryStats
import mihon.icons.materialsymbols.rounded.Settings
import mihon.icons.materialsymbols.rounded.Storage
import mihon.icons.materialsymbols.rounded.Sync
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.MeowmiSeal
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.plus
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
fun MoreScreen(
    downloadQueueStateProvider: () -> DownloadQueueState,
    downloadedOnly: Boolean,
    onDownloadedOnlyChange: (Boolean) -> Unit,
    incognitoMode: Boolean,
    onIncognitoModeChange: (Boolean) -> Unit,
    onClickDownloadQueue: () -> Unit,
    onClickCategories: () -> Unit,
    onClickPanelBookmarks: () -> Unit,
    onClickMangaDexFollows: () -> Unit = {},
    onClickCloudSync: () -> Unit = {},
    onClickImportWizard: () -> Unit,
    onClickStats: () -> Unit,
    onClickDataAndStorage: () -> Unit,
    onClickSettings: () -> Unit,
    onClickAbout: () -> Unit,
    cloudSyncStatusText: String? = null,
    cloudSyncStatusColor: Color? = null,
) {
    Scaffold { contentPadding ->
        ScrollbarLazyColumn(
            contentPadding = contentPadding + PaddingValues(top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "more-app") {
                MoreItem {
                    MeowmiUpdateCard(
                        title = androidStringResource(R.string.meowmi_browse_brand_name),
                        leading = { MeowmiSeal(modifier = Modifier.size(44.dp)) },
                    )
                }
            }
            item(key = "more-modes") {
                MoreItem {
                    Row(
                        modifier = Modifier.height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        MeowmiModeTile(
                            title = stringResource(MR.strings.label_downloaded_only),
                            icon = MaterialSymbols.Rounded.CloudOff,
                            checked = downloadedOnly,
                            onCheckedChange = onDownloadedOnlyChange,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                        MeowmiModeTile(
                            title = stringResource(MR.strings.pref_incognito_mode),
                            icon = MaterialSymbols.Rounded.Eyeglasses2,
                            checked = incognitoMode,
                            onCheckedChange = onIncognitoModeChange,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                }
            }
            item(key = "more-library-group") {
                val downloadQueueState = downloadQueueStateProvider()
                val queueBadgeText = when (downloadQueueState) {
                    DownloadQueueState.Stopped -> null
                    is DownloadQueueState.Paused -> {
                        val pending = downloadQueueState.pending
                        if (pending == 0) {
                            stringResource(MR.strings.paused)
                        } else {
                            "${stringResource(MR.strings.paused)} · ${
                                pluralStringResource(
                                    MR.plurals.download_queue_summary,
                                    count = pending,
                                    pending,
                                )
                            }"
                        }
                    }
                    is DownloadQueueState.Downloading -> {
                        val pending = downloadQueueState.pending
                        pluralStringResource(MR.plurals.download_queue_summary, count = pending, pending)
                    }
                }
                val queueBadgeColor = if (downloadQueueState is DownloadQueueState.Downloading) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }

                MoreItem {
                    MeowmiSectionGroup(
                        title = androidStringResource(R.string.meowmi_more_section_library),
                    ) {
                        MoreActionRow(
                            title = stringResource(MR.strings.label_download_queue),
                            icon = MaterialSymbols.Rounded.Download,
                            trailingText = queueBadgeText,
                            trailingTextColor = queueBadgeColor,
                            onClick = onClickDownloadQueue,
                        )
                        MoreRowDivider()
                        MoreActionRow(
                            title = stringResource(MR.strings.categories),
                            icon = MaterialSymbols.AutoMirroredRounded.Label,
                            onClick = onClickCategories,
                        )
                        MoreRowDivider()
                        MoreActionRow(
                            title = androidStringResource(R.string.meowmi_bookmarks_title),
                            icon = MaterialSymbols.Rounded.CollectionsBookmark,
                            onClick = onClickPanelBookmarks,
                        )
                        MoreRowDivider()
                        MoreActionRow(
                            title = androidStringResource(R.string.meowmi_mangadex_follows_title),
                            icon = MaterialSymbols.Rounded.Favorite,
                            onClick = onClickMangaDexFollows,
                        )
                        MoreRowDivider()
                        MoreActionRow(
                            title = stringResource(MR.strings.label_stats),
                            icon = MaterialSymbols.Rounded.QueryStats,
                            onClick = onClickStats,
                        )
                    }
                }
            }
            item(key = "more-sync-group") {
                MoreItem {
                    MeowmiSectionGroup(
                        title = stringResource(MR.strings.meowmi_more_section_sync),
                    ) {
                        MoreActionRow(
                            title = androidStringResource(R.string.meowmi_sync_title),
                            icon = MaterialSymbols.Rounded.Autorenew,
                            trailingText = cloudSyncStatusText,
                            trailingTextColor = cloudSyncStatusColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = onClickCloudSync,
                        )
                        MoreRowDivider()
                        MoreActionRow(
                            title = stringResource(MR.strings.label_data_storage),
                            icon = MaterialSymbols.Rounded.Storage,
                            onClick = onClickDataAndStorage,
                        )
                        MoreRowDivider()
                        MoreActionRow(
                            title = androidStringResource(R.string.meowmi_browse_more_import),
                            icon = MaterialSymbols.Rounded.Sync,
                            onClick = onClickImportWizard,
                        )
                    }
                }
            }
            item(key = "more-app-group") {
                MoreItem {
                    MeowmiSectionGroup(
                        title = androidStringResource(R.string.meowmi_more_section_app),
                    ) {
                        MoreActionRow(
                            title = stringResource(MR.strings.label_settings),
                            icon = MaterialSymbols.Rounded.Settings,
                            onClick = onClickSettings,
                        )
                        MoreRowDivider()
                        MoreActionRow(
                            title = stringResource(MR.strings.pref_category_about),
                            icon = MaterialSymbols.Rounded.Info,
                            onClick = onClickAbout,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Keeps every block on the More screen in one centred column, so wide screens do not stretch the rows.
 */
@Composable
private fun MoreItem(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(modifier = Modifier.widthIn(max = ContentMaxWidth)) {
            content()
        }
    }
}

@Composable
private fun MoreActionRow(
    title: String,
    icon: ImageVector,
    onClick: () -> Unit,
    trailingText: String? = null,
    trailingTextColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 52.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!trailingText.isNullOrBlank()) {
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = trailingTextColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = MaterialSymbols.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun MoreRowDivider() {
    MeowmiRowDivider(startIndent = 52.dp)
}

private val ContentMaxWidth = 640.dp
