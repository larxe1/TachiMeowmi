package eu.kanade.presentation.library.components

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.R
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.Label
import mihon.icons.materialsymbols.rounded.FilterList
import mihon.icons.materialsymbols.rounded.FlipToBack
import mihon.icons.materialsymbols.rounded.Preview
import mihon.icons.materialsymbols.rounded.Security
import mihon.icons.materialsymbols.rounded.SelectAll
import mihon.icons.materialsymbols.rounded.Sync
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.Pill
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.theme.active
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
fun LibraryToolbar(
    hasActiveFilters: Boolean,
    selectedCount: Int,
    title: LibraryToolbarTitle,
    onClickUnselectAll: () -> Unit,
    onClickSelectAll: () -> Unit,
    onClickInvertSelection: () -> Unit,
    onClickFilter: () -> Unit,
    onClickRefresh: () -> Unit,
    onClickGlobalUpdate: () -> Unit,
    onClickOpenRandomManga: () -> Unit,
    onClickSmartShelves: () -> Unit,
    hasSmartShelf: Boolean,
    searchQuery: String?,
    onSearchQueryChange: (String?) -> Unit,
    scrollBehavior: TopAppBarScrollBehavior?,
    isVaultUnlocked: Boolean = false,
    onClickVault: (() -> Unit)? = null,
    onClickFixCovers: (() -> Unit)? = null,
    onClickSelect: (() -> Unit)? = null,
    hasActiveTagFilters: Boolean = false,
    onClickTags: (() -> Unit)? = null,
    isCloudSyncing: Boolean = false,
    onClickSync: (() -> Unit)? = null,
    onClickQuickPreview: (() -> Unit)? = null,
) = when {
    selectedCount > 0 -> LibrarySelectionToolbar(
        selectedCount = selectedCount,
        onClickUnselectAll = onClickUnselectAll,
        onClickSelectAll = onClickSelectAll,
        onClickInvertSelection = onClickInvertSelection,
        onClickQuickPreview = onClickQuickPreview,
    )
    else -> LibraryRegularToolbar(
        title = title,
        hasFilters = hasActiveFilters,
        searchQuery = searchQuery,
        onSearchQueryChange = onSearchQueryChange,
        onClickFilter = onClickFilter,
        onClickRefresh = onClickRefresh,
        onClickGlobalUpdate = onClickGlobalUpdate,
        onClickOpenRandomManga = onClickOpenRandomManga,
        onClickSmartShelves = onClickSmartShelves,
        hasSmartShelf = hasSmartShelf,
        scrollBehavior = scrollBehavior,
        isVaultUnlocked = isVaultUnlocked,
        onClickVault = onClickVault,
        onClickFixCovers = onClickFixCovers,
        onClickSelect = onClickSelect,
        hasActiveTagFilters = hasActiveTagFilters,
        onClickTags = onClickTags,
        isCloudSyncing = isCloudSyncing,
        onClickSync = onClickSync,
    )
}

@Composable
private fun LibraryRegularToolbar(
    title: LibraryToolbarTitle,
    hasFilters: Boolean,
    searchQuery: String?,
    onSearchQueryChange: (String?) -> Unit,
    onClickFilter: () -> Unit,
    onClickRefresh: () -> Unit,
    onClickGlobalUpdate: () -> Unit,
    onClickOpenRandomManga: () -> Unit,
    onClickSmartShelves: () -> Unit,
    hasSmartShelf: Boolean,
    scrollBehavior: TopAppBarScrollBehavior?,
    isVaultUnlocked: Boolean,
    onClickVault: (() -> Unit)?,
    onClickFixCovers: (() -> Unit)?,
    onClickSelect: (() -> Unit)?,
    hasActiveTagFilters: Boolean,
    onClickTags: (() -> Unit)?,
    isCloudSyncing: Boolean,
    onClickSync: (() -> Unit)?,
) {
    val pillAlpha = if (isSystemInDarkTheme()) 0.12f else 0.08f
    SearchToolbar(
        titleContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title.text,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.02).em,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.weight(1f, false),
                    overflow = TextOverflow.Ellipsis,
                )
                if (title.numberOfManga != null) {
                    Pill(
                        text = "${title.numberOfManga}",
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = pillAlpha),
                        fontSize = 13.sp,
                    )
                }
            }
        },
        searchQuery = searchQuery,
        onChangeSearchQuery = onSearchQueryChange,
        actions = {
            val filterTint = if (hasFilters) MaterialTheme.colorScheme.active else LocalContentColor.current
            val tagsTint = if (hasActiveTagFilters) MaterialTheme.colorScheme.active else LocalContentColor.current
            val vaultTint = if (isVaultUnlocked) MaterialTheme.colorScheme.primary else LocalContentColor.current
            val vaultTitle = androidStringResource(
                if (isVaultUnlocked) {
                    R.string.meowmi_home_vault_unlocked_desc
                } else {
                    R.string.meowmi_home_vault_open_desc
                },
            )
            AppBarActions(
                buildList {
                    if (onClickVault != null) {
                        add(
                            AppBar.Action(
                                title = vaultTitle,
                                icon = MaterialSymbols.Rounded.Security,
                                iconTint = vaultTint,
                                onClick = onClickVault,
                            ),
                        )
                    }
                    if (onClickSync != null) {
                        add(
                            AppBar.Action(
                                title = stringResource(
                                    if (isCloudSyncing) {
                                        MR.strings.meowmi_library_syncing
                                    } else {
                                        MR.strings.meowmi_library_sync_now
                                    },
                                ),
                                icon = MaterialSymbols.Rounded.Sync,
                                iconTint = if (isCloudSyncing) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    LocalContentColor.current
                                },
                                enabled = !isCloudSyncing,
                                onClick = {
                                    if (!isCloudSyncing) onClickSync()
                                },
                            ),
                        )
                    }
                    if (onClickTags != null) {
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.meowmi_library_action_tags),
                                icon = MaterialSymbols.AutoMirroredRounded.Label,
                                iconTint = tagsTint,
                                onClick = onClickTags,
                            ),
                        )
                    }
                    add(
                        AppBar.Action(
                            title = stringResource(MR.strings.action_filter),
                            icon = MaterialSymbols.Rounded.FilterList,
                            iconTint = filterTint,
                            onClick = onClickFilter,
                        ),
                    )
                    if (onClickSelect != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.meowmi_library_action_select),
                                onClick = onClickSelect,
                            ),
                        )
                    }
                    if (!isVaultUnlocked) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.meowmi_shelf_tools_title),
                                onClick = onClickSmartShelves,
                            ),
                        )
                    }
                    add(
                        AppBar.OverflowAction(
                            title = stringResource(MR.strings.meowmi_shelf_tools_random),
                            onClick = onClickOpenRandomManga,
                        ),
                    )
                    add(
                        AppBar.OverflowAction(
                            title = stringResource(MR.strings.action_update_library),
                            onClick = onClickGlobalUpdate,
                        ),
                    )
                    if (!hasSmartShelf) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_update_category),
                                onClick = onClickRefresh,
                            ),
                        )
                    }
                    if (onClickFixCovers != null) {
                        add(
                            AppBar.OverflowAction(
                                title = androidStringResource(R.string.meowmi_covers_fix_action),
                                onClick = onClickFixCovers,
                            ),
                        )
                    }
                },
            )
        },
        scrollBehavior = scrollBehavior,
    )
}

@Composable
private fun LibrarySelectionToolbar(
    selectedCount: Int,
    onClickUnselectAll: () -> Unit,
    onClickSelectAll: () -> Unit,
    onClickInvertSelection: () -> Unit,
    onClickQuickPreview: (() -> Unit)? = null,
) {
    AppBar(
        titleContent = { Text(text = "$selectedCount") },
        actions = {
            AppBarActions(
                buildList {
                    if (selectedCount == 1 && onClickQuickPreview != null) {
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.meowmi_quick_preview_action),
                                icon = MaterialSymbols.Rounded.Preview,
                                onClick = onClickQuickPreview,
                            ),
                        )
                    }
                    add(
                        AppBar.Action(
                            title = stringResource(MR.strings.action_select_all),
                            icon = MaterialSymbols.Rounded.SelectAll,
                            onClick = onClickSelectAll,
                        ),
                    )
                    add(
                        AppBar.Action(
                            title = stringResource(MR.strings.action_select_inverse),
                            icon = MaterialSymbols.Rounded.FlipToBack,
                            onClick = onClickInvertSelection,
                        ),
                    )
                },
            )
        },
        isActionMode = true,
        onCancelActionMode = onClickUnselectAll,
    )
}

@Immutable
data class LibraryToolbarTitle(
    val text: String,
    val numberOfManga: Int? = null,
)
