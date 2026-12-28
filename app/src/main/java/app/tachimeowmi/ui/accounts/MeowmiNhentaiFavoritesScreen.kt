package app.tachimeowmi.ui.accounts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import app.tachimeowmi.accounts.MeowmiNhentaiFavorites
import app.tachimeowmi.ui.accounts.MeowmiNhentaiFavoritesViewModel.Dialog
import app.tachimeowmi.ui.accounts.MeowmiNhentaiFavoritesViewModel.ImportResult
import app.tachimeowmi.ui.accounts.MeowmiNhentaiFavoritesViewModel.Setup
import app.tachimeowmi.ui.accounts.MeowmiNhentaiFavoritesViewModel.VaultShelf
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.browse.components.BrowseSourceLoadingItem
import eu.kanade.presentation.browse.components.InLibraryBadge
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.library.components.CommonMangaItemDefaults
import eu.kanade.presentation.library.components.MangaCompactGridItem
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Public
import mihon.icons.materialsymbols.rounded.RadioButtonChecked
import mihon.icons.materialsymbols.rounded.RadioButtonUnchecked
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.presentation.core.util.collectAsLazyPagingItems
import tachiyomi.data.source.NoResultsException
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.util.plus

/**
 * The favorites of the user's nhentai account, reachable only from the unlocked Vault. The list is
 * view only: tapping a cover opens the title, holding a cover picks it for a Vault shelf.
 */
object MeowmiNhentaiFavoritesScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val viewModel = metroViewModel<MeowmiNhentaiFavoritesViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()
        val isVaultUnlocked by viewModel.isVaultUnlocked.collectAsStateWithLifecycle()
        val favorites = viewModel.favoritesPagerFlow.collectAsLazyPagingItems()
        val snackbarHostState = remember { SnackbarHostState() }

        // The Vault relocks when the app goes to the background; this screen must not outlive it.
        LaunchedEffect(isVaultUnlocked) {
            if (!isVaultUnlocked) navigator.pop()
        }

        DisposableEffect(Unit) {
            viewModel.setViewingVaultSurface(true)
            onDispose { viewModel.setViewingVaultSurface(false) }
        }

        LaunchedEffect(Unit) {
            viewModel.reloadAfterSignIn()
        }

        val importResult = state.importResult
        LaunchedEffect(importResult) {
            if (importResult != null) {
                snackbarHostState.showSnackbar(
                    importResult.toMessage { id, args -> context.getString(id, *args) },
                )
                viewModel.consumeImportResult()
            }
        }

        val ready = state.setup as? Setup.Ready
        val openSite: (String) -> Unit = { url ->
            if (ready != null) {
                viewModel.markAwaitingSignIn()
                navigator.push(
                    WebViewScreen(
                        url = url,
                        initialTitle = MeowmiNhentaiFavorites.SITE_NAME,
                        sourceId = ready.sourceId,
                    ),
                )
            }
        }

        BackHandler(enabled = state.selected.isNotEmpty()) {
            viewModel.clearSelection()
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(R.string.meowmi_nhentai_favorites_title),
                    navigateUp = navigator::pop,
                    actions = {
                        if (ready != null) {
                            AppBarActions(
                                actions = listOf(
                                    AppBar.Action(
                                        title = stringResource(R.string.meowmi_nhentai_favorites_action_open_site),
                                        icon = MaterialSymbols.Rounded.Public,
                                        onClick = { openSite(MeowmiNhentaiFavorites.LOGIN_URL) },
                                    ),
                                    AppBar.Action(
                                        title = stringResource(R.string.meowmi_nhentai_favorites_action_reload),
                                        icon = MaterialSymbols.Rounded.Refresh,
                                        onClick = viewModel::reload,
                                    ),
                                ),
                            )
                        }
                    },
                    actionModeCounter = state.selected.size,
                    onCancelActionMode = viewModel::clearSelection,
                    scrollBehavior = scrollBehavior,
                )
            },
            bottomBar = {
                if (state.selected.isNotEmpty() || state.isImporting) {
                    AddSelectedBar(
                        count = state.selected.size,
                        isImporting = state.isImporting,
                        onClick = viewModel::openShelfPicker,
                    )
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { contentPadding ->
            val refresh = favorites.loadState.refresh
            when {
                state.setup is Setup.Loading -> LoadingScreen(Modifier.padding(contentPadding))

                state.setup is Setup.ExtensionMissing -> StatusPanel(
                    title = stringResource(R.string.meowmi_nhentai_favorites_missing_extension_title),
                    body = stringResource(R.string.meowmi_nhentai_favorites_missing_extension_body),
                    primaryLabel = stringResource(R.string.meowmi_nhentai_favorites_action_check_again),
                    onPrimary = viewModel::resolveSource,
                    contentPadding = contentPadding,
                )

                state.setup is Setup.FilterMissing -> StatusPanel(
                    title = stringResource(R.string.meowmi_nhentai_favorites_missing_filter_title),
                    body = stringResource(R.string.meowmi_nhentai_favorites_missing_filter_body),
                    primaryLabel = stringResource(R.string.meowmi_nhentai_favorites_action_check_again),
                    onPrimary = viewModel::resolveSource,
                    contentPadding = contentPadding,
                )

                refresh is LoadState.Error && refresh.error is NoResultsException -> StatusPanel(
                    title = stringResource(R.string.meowmi_nhentai_favorites_empty_title),
                    body = stringResource(R.string.meowmi_nhentai_favorites_empty_body),
                    primaryLabel = stringResource(R.string.meowmi_nhentai_favorites_action_reload),
                    onPrimary = viewModel::reload,
                    contentPadding = contentPadding,
                )

                refresh is LoadState.Error && MeowmiNhentaiFavorites.isSignInError(refresh.error.message) ->
                    StatusPanel(
                        title = stringResource(R.string.meowmi_nhentai_favorites_sign_in_title),
                        body = stringResource(R.string.meowmi_nhentai_favorites_sign_in_body),
                        primaryLabel = stringResource(R.string.meowmi_nhentai_favorites_action_sign_in),
                        onPrimary = { openSite(MeowmiNhentaiFavorites.LOGIN_URL) },
                        secondaryLabel = stringResource(R.string.meowmi_nhentai_favorites_action_try_again),
                        onSecondary = viewModel::reload,
                        contentPadding = contentPadding,
                    )

                refresh is LoadState.Error -> StatusPanel(
                    title = stringResource(R.string.meowmi_nhentai_favorites_error_title),
                    body = refresh.error.message?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.meowmi_nhentai_favorites_error_body_fallback),
                    primaryLabel = stringResource(R.string.meowmi_nhentai_favorites_action_try_again),
                    onPrimary = viewModel::reload,
                    secondaryLabel = stringResource(R.string.meowmi_nhentai_favorites_action_open_site),
                    onSecondary = { openSite(MeowmiNhentaiFavorites.LOGIN_URL) },
                    contentPadding = contentPadding,
                )

                favorites.itemCount == 0 -> LoadingScreen(Modifier.padding(contentPadding))

                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(112.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = contentPadding + PaddingValues(8.dp),
                    verticalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridVerticalSpacer),
                    horizontalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridHorizontalSpacer),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = stringResource(R.string.meowmi_nhentai_favorites_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }

                    items(count = favorites.itemCount) { index ->
                        val manga by favorites[index]?.collectAsState() ?: return@items
                        FavoriteGridItem(
                            manga = manga,
                            isSelected = manga.id in state.selected,
                            onClick = {
                                if (state.selected.isNotEmpty()) {
                                    viewModel.toggleSelection(manga)
                                } else {
                                    navigator.push(MangaScreen(manga.id, fromSource = true))
                                }
                            },
                            onLongClick = { viewModel.toggleSelection(manga) },
                        )
                    }

                    when (favorites.loadState.append) {
                        is LoadState.Loading -> item(span = { GridItemSpan(maxLineSpan) }) {
                            BrowseSourceLoadingItem()
                        }
                        is LoadState.Error -> item(span = { GridItemSpan(maxLineSpan) }) {
                            LoadMoreFailedRow(onRetry = favorites::retry)
                        }
                        else -> {}
                    }
                }
            }
        }

        when (val dialog = state.dialog) {
            is Dialog.ChooseShelf -> ChooseShelfDialog(
                shelves = dialog.shelves,
                onConfirm = viewModel::importSelected,
                onDismiss = viewModel::dismissDialog,
            )
            null -> {}
        }
    }
}

private fun ImportResult.toMessage(getString: (Int, Array<Any>) -> String): String {
    return buildList {
        if (added > 0 || (alreadySaved == 0 && failed == 0)) {
            add(getString(R.string.meowmi_nhentai_favorites_result_added, arrayOf(added, shelfName)))
        }
        if (alreadySaved > 0) {
            add(getString(R.string.meowmi_nhentai_favorites_result_already_saved, arrayOf(alreadySaved)))
        }
        if (failed > 0) {
            add(getString(R.string.meowmi_nhentai_favorites_result_failed, arrayOf(failed)))
        }
    }.joinToString(separator = " ")
}

@Composable
private fun FavoriteGridItem(
    manga: Manga,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    MangaCompactGridItem(
        title = manga.title,
        coverData = MangaCover(
            mangaId = manga.id,
            sourceId = manga.source,
            isMangaFavorite = manga.favorite,
            url = manga.thumbnailUrl,
            lastModified = manga.coverLastModified,
        ),
        isSelected = isSelected,
        coverAlpha = if (manga.favorite) CommonMangaItemDefaults.BrowseFavoriteCoverAlpha else 1f,
        coverBadgeStart = {
            InLibraryBadge(enabled = manga.favorite)
        },
        onClick = onClick,
        onLongClick = onLongClick,
    )
}

@Composable
private fun StatusPanel(
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    contentPadding: PaddingValues,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Button(
                onClick = onPrimary,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                Text(text = primaryLabel)
            }
            if (secondaryLabel != null && onSecondary != null) {
                TextButton(onClick = onSecondary) {
                    Text(text = secondaryLabel)
                }
            }
        }
    }
}

@Composable
private fun LoadMoreFailedRow(onRetry: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.meowmi_nhentai_favorites_more_failed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(
            onClick = onRetry,
            shape = RoundedCornerShape(10.dp),
        ) {
            Text(text = stringResource(R.string.meowmi_nhentai_favorites_action_load_more))
        }
    }
}

@Composable
private fun AddSelectedBar(
    count: Int,
    isImporting: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 0.dp,
    ) {
        Button(
            onClick = onClick,
            enabled = !isImporting && count > 0,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .heightIn(min = 48.dp),
        ) {
            Text(
                text = if (isImporting) {
                    stringResource(R.string.meowmi_nhentai_favorites_adding)
                } else {
                    stringResource(R.string.meowmi_nhentai_favorites_add_selected, count)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChooseShelfDialog(
    shelves: List<VaultShelf>,
    onConfirm: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    if (shelves.isEmpty()) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(text = stringResource(R.string.meowmi_nhentai_favorites_no_shelf_title)) },
            text = { Text(text = stringResource(R.string.meowmi_nhentai_favorites_no_shelf_body)) },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text(text = stringResource(R.string.meowmi_nhentai_favorites_no_shelf_confirm))
                }
            },
        )
        return
    }

    var selectedId by remember(shelves) { mutableStateOf(shelves.first().categoryId) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.meowmi_nhentai_favorites_choose_shelf_title)) },
        text = {
            Column {
                shelves.forEach { shelf ->
                    val isSelected = shelf.categoryId == selectedId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { selectedId = shelf.categoryId },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = if (isSelected) {
                                MaterialSymbols.Rounded.RadioButtonChecked
                            } else {
                                MaterialSymbols.Rounded.RadioButtonUnchecked
                            },
                            contentDescription = null,
                            tint = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Text(
                            text = shelf.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selectedId) }) {
                Text(text = stringResource(R.string.meowmi_nhentai_favorites_choose_shelf_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.meowmi_nhentai_favorites_choose_shelf_cancel))
            }
        },
    )
}
