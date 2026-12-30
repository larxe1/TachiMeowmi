package app.tachimeowmi.ui.accounts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tachimeowmi.accounts.MeowmiMangaDexFollows
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.Card
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.Filter
import app.tachimeowmi.accounts.MeowmiMangaDexFollows.ReadingStatus
import app.tachimeowmi.ui.accounts.MeowmiMangaDexFollowsViewModel.Dialog
import app.tachimeowmi.ui.accounts.MeowmiMangaDexFollowsViewModel.ImportResult
import app.tachimeowmi.ui.accounts.MeowmiMangaDexFollowsViewModel.Phase
import app.tachimeowmi.ui.accounts.MeowmiMangaDexFollowsViewModel.Problem
import app.tachimeowmi.ui.accounts.MeowmiMangaDexFollowsViewModel.Shelf
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.browse.components.InLibraryBadge
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.library.components.CommonMangaItemDefaults
import eu.kanade.presentation.library.components.MangaCompactGridItem
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.RadioButtonChecked
import mihon.icons.materialsymbols.rounded.RadioButtonUnchecked
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.Search
import mihon.icons.materialsymbols.rounded.SelectAll
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.presentation.core.components.Badge
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.util.plus

/**
 * What the user's MangaDex account follows or has a reading status for. Nothing is ticked to begin
 * with: the user taps the covers they want and adds only those to a shelf. The list is view only, so
 * nothing changes on the MangaDex account.
 */
object MeowmiMangaDexFollowsScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val viewModel = metroViewModel<MeowmiMangaDexFollowsViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()
        val snackbarHostState = remember { SnackbarHostState() }
        var query by rememberSaveable { mutableStateOf(state.filter.query) }

        val importResult = state.importResult
        LaunchedEffect(importResult) {
            if (importResult != null) {
                snackbarHostState.showSnackbar(
                    importResult.toMessage { id, args -> context.getString(id, *args) },
                )
                viewModel.consumeImportResult()
            }
        }

        BackHandler(enabled = state.selected.isNotEmpty()) {
            viewModel.clearSelection()
        }

        val phase = state.phase
        val selectAll = AppBar.Action(
            title = stringResource(R.string.meowmi_mangadex_follows_action_select_all),
            icon = MaterialSymbols.Rounded.SelectAll,
            onClick = viewModel::selectAllShown,
        )
        val signOut = AppBar.OverflowAction(
            title = stringResource(R.string.meowmi_mangadex_follows_action_sign_out),
            onClick = viewModel::signOut,
        )

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(R.string.meowmi_mangadex_follows_title),
                    subtitle = state.source?.takeIf { phase is Phase.Ready }?.let {
                        "${it.name} (${it.lang.uppercase()})"
                    },
                    navigateUp = navigator::pop,
                    actions = {
                        when (phase) {
                            is Phase.Ready -> AppBarActions(
                                actions = listOf(
                                    selectAll,
                                    AppBar.Action(
                                        title = stringResource(R.string.meowmi_mangadex_follows_action_reload),
                                        icon = MaterialSymbols.Rounded.Refresh,
                                        onClick = viewModel::reload,
                                    ),
                                    signOut,
                                ),
                            )
                            is Phase.Failed -> AppBarActions(actions = listOf(signOut))
                            else -> {}
                        }
                    },
                    actionModeCounter = state.selected.size,
                    onCancelActionMode = viewModel::clearSelection,
                    actionModeActions = { AppBarActions(actions = listOf(selectAll)) },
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
            when (phase) {
                is Phase.Loading -> LoadingScreen(Modifier.padding(contentPadding))

                is Phase.ExtensionMissing -> StatusPanel(
                    title = stringResource(R.string.meowmi_mangadex_follows_missing_extension_title),
                    body = stringResource(R.string.meowmi_mangadex_follows_missing_extension_body),
                    primaryLabel = stringResource(R.string.meowmi_mangadex_follows_action_check_again),
                    onPrimary = viewModel::start,
                    contentPadding = contentPadding,
                )

                is Phase.SignedOut -> SignInForm(
                    clientSaved = phase.clientSaved,
                    isBusy = state.isSigningIn,
                    problem = state.signInProblem,
                    onSignIn = viewModel::signIn,
                    contentPadding = contentPadding,
                )

                is Phase.Failed -> StatusPanel(
                    title = stringResource(R.string.meowmi_mangadex_follows_error_title),
                    body = problemText(phase.problem),
                    primaryLabel = stringResource(R.string.meowmi_mangadex_follows_action_try_again),
                    onPrimary = viewModel::start,
                    contentPadding = contentPadding,
                )

                is Phase.Ready -> {
                    val visible = state.visibleCards
                    val sourceId = state.source?.id ?: -1L
                    val sourceLang = state.source?.lang.orEmpty()
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(112.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = contentPadding + PaddingValues(8.dp),
                        verticalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridVerticalSpacer),
                        horizontalArrangement = Arrangement.spacedBy(CommonMangaItemDefaults.GridHorizontalSpacer),
                    ) {
                        item(key = "controls", span = { GridItemSpan(maxLineSpan) }) {
                            ListControls(
                                query = query,
                                onQueryChange = {
                                    query = it
                                    viewModel.setQuery(it)
                                },
                                filter = state.filter,
                                shownCount = visible.size,
                                missingDetails = state.missingDetails,
                                onShowAll = viewModel::showAll,
                                onShowFollowed = viewModel::showFollowed,
                                onShowStatus = viewModel::showStatus,
                                onHideInLibraryChange = viewModel::setHideInLibrary,
                            )
                        }

                        if (visible.isEmpty()) {
                            item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                                EmptyNote()
                            }
                        }

                        items(items = visible, key = { it.id }) { card ->
                            FollowGridItem(
                                card = card,
                                sourceId = sourceId,
                                sourceLang = sourceLang,
                                isSelected = card.id in state.selected,
                                onToggle = { viewModel.toggleSelection(card.id) },
                            )
                        }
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
    val shelfName = when {
        shelf == null -> ""
        shelf.isDefault -> getString(R.string.meowmi_mangadex_follows_shelf_default, emptyArray())
        else -> shelf.name
    }
    return buildList {
        if (added > 0 || (alreadySaved == 0 && failed == 0)) {
            add(getString(R.string.meowmi_mangadex_follows_result_added, arrayOf(added, shelfName)))
        }
        if (alreadySaved > 0) {
            add(getString(R.string.meowmi_mangadex_follows_result_already_saved, arrayOf(alreadySaved)))
        }
        if (failed > 0) {
            add(getString(R.string.meowmi_mangadex_follows_result_failed, arrayOf(failed)))
        }
    }.joinToString(separator = " ")
}

@Composable
private fun problemText(problem: Problem): String {
    return when (problem) {
        Problem.InvalidCredentials -> stringResource(R.string.meowmi_mangadex_follows_problem_invalid)
        is Problem.RateLimited -> stringResource(R.string.meowmi_mangadex_follows_problem_rate_limited)
        is Problem.Server -> {
            val base = if (problem.detail.isNullOrBlank()) {
                stringResource(R.string.meowmi_mangadex_follows_problem_server, problem.code)
            } else {
                stringResource(R.string.meowmi_mangadex_follows_problem_server_detail, problem.code, problem.detail)
            }
            val hasTokenSubError = problem.detail?.let { TOKEN_SUB_ERROR_REGEX.containsMatchIn(it) } == true
            if (hasTokenSubError) {
                "$base\n\n${stringResource(R.string.meowmi_mangadex_follows_problem_token_sub_hint)}"
            } else {
                base
            }
        }
        Problem.BadResponse -> stringResource(R.string.meowmi_mangadex_follows_problem_bad_response)
        Problem.Network -> stringResource(R.string.meowmi_mangadex_follows_problem_network)
        Problem.SecureStorage -> stringResource(R.string.meowmi_mangadex_follows_problem_secure_storage)
        Problem.Unexpected -> stringResource(R.string.meowmi_mangadex_follows_problem_unexpected)
    }
}

@Composable
private fun statusLabel(status: ReadingStatus): String {
    return stringResource(
        when (status) {
            ReadingStatus.READING -> R.string.meowmi_mangadex_follows_status_reading
            ReadingStatus.ON_HOLD -> R.string.meowmi_mangadex_follows_status_on_hold
            ReadingStatus.PLAN_TO_READ -> R.string.meowmi_mangadex_follows_status_plan_to_read
            ReadingStatus.DROPPED -> R.string.meowmi_mangadex_follows_status_dropped
            ReadingStatus.RE_READING -> R.string.meowmi_mangadex_follows_status_re_reading
            ReadingStatus.COMPLETED -> R.string.meowmi_mangadex_follows_status_completed
        },
    )
}

/**
 * The sign-in form. What is typed lives only in this form while it is open: it is deliberately not
 * kept across a restart of the screen, so the password is never written anywhere.
 */
@Composable
private fun SignInForm(
    clientSaved: Boolean,
    isBusy: Boolean,
    problem: Problem?,
    onSignIn: (username: String, password: String, clientId: String, clientSecret: String) -> Unit,
    contentPadding: PaddingValues,
) {
    // Plain remember on purpose: rememberTextFieldState would keep the text across a restart.
    val username = remember { TextFieldState() }
    val password = remember { TextFieldState() }
    val clientId = remember { TextFieldState() }
    val clientSecret = remember { TextFieldState() }

    val canSubmit = !isBusy && username.text.isNotBlank() && password.text.isNotEmpty() &&
        (clientSaved || (clientId.text.isNotBlank() && clientSecret.text.isNotBlank()))
    val submit = {
        if (canSubmit) {
            onSignIn(
                username.text.toString(),
                password.text.toString(),
                clientId.text.toString(),
                clientSecret.text.toString(),
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.meowmi_mangadex_follows_sign_in_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(
                    if (clientSaved) {
                        R.string.meowmi_mangadex_follows_sign_in_body_saved
                    } else {
                        R.string.meowmi_mangadex_follows_sign_in_body
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SignInField(
                state = username,
                label = stringResource(R.string.meowmi_mangadex_follows_field_username),
                enabled = !isBusy,
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Next,
            )
            SignInField(
                state = password,
                label = stringResource(R.string.meowmi_mangadex_follows_field_password),
                enabled = !isBusy,
                keyboardType = KeyboardType.Password,
                imeAction = if (clientSaved) ImeAction.Done else ImeAction.Next,
                isSecret = true,
                onDone = if (clientSaved) submit else null,
            )
            if (!clientSaved) {
                SignInField(
                    state = clientId,
                    label = stringResource(R.string.meowmi_mangadex_follows_field_client_id),
                    enabled = !isBusy,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Next,
                )
                SignInField(
                    state = clientSecret,
                    label = stringResource(R.string.meowmi_mangadex_follows_field_client_secret),
                    enabled = !isBusy,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                    isSecret = true,
                    onDone = submit,
                )
                Text(
                    text = stringResource(R.string.meowmi_mangadex_follows_sign_in_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (problem != null) {
                Text(
                    text = problemText(problem),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Button(
                onClick = submit,
                enabled = canSubmit,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(
                        if (isBusy) {
                            R.string.meowmi_mangadex_follows_signing_in
                        } else {
                            R.string.meowmi_mangadex_follows_action_sign_in
                        },
                    ),
                )
            }
        }
    }
}

@Composable
private fun SignInField(
    state: TextFieldState,
    label: String,
    enabled: Boolean,
    keyboardType: KeyboardType,
    imeAction: ImeAction,
    isSecret: Boolean = false,
    onDone: (() -> Unit)? = null,
) {
    val keyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        keyboardType = keyboardType,
        imeAction = imeAction,
    )
    // Without a handler the keyboard's own action runs, which moves on to the next field.
    val onKeyboardAction = onDone?.let { done -> KeyboardActionHandler { done() } }
    if (isSecret) {
        OutlinedSecureTextField(
            state = state,
            label = { Text(text = label) },
            enabled = enabled,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction,
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        OutlinedTextField(
            state = state,
            label = { Text(text = label) },
            enabled = enabled,
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ListControls(
    query: String,
    onQueryChange: (String) -> Unit,
    filter: Filter,
    shownCount: Int,
    missingDetails: Int,
    onShowAll: () -> Unit,
    onShowFollowed: () -> Unit,
    onShowStatus: (ReadingStatus) -> Unit,
    onHideInLibraryChange: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = {
                Text(
                    text = stringResource(R.string.meowmi_mangadex_follows_search_placeholder),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            leadingIcon = {
                Icon(imageVector = MaterialSymbols.Rounded.Search, contentDescription = null)
            },
            trailingIcon = if (query.isEmpty()) {
                null
            } else {
                {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Close,
                            contentDescription = stringResource(
                                R.string.meowmi_mangadex_follows_action_clear_search,
                            ),
                        )
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ViewChip(
                label = stringResource(R.string.meowmi_mangadex_follows_filter_all),
                selected = filter.status == null && !filter.followedOnly,
                onClick = onShowAll,
            )
            ViewChip(
                label = stringResource(R.string.meowmi_mangadex_follows_filter_followed),
                selected = filter.status == null && filter.followedOnly,
                onClick = onShowFollowed,
            )
            ReadingStatus.entries.forEach { status ->
                ViewChip(
                    label = statusLabel(status),
                    selected = filter.status == status,
                    onClick = { onShowStatus(status) },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.meowmi_mangadex_follows_hide_saved),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.meowmi_mangadex_follows_shown_count, shownCount),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = filter.hideInLibrary,
                onCheckedChange = onHideInLibraryChange,
            )
        }

        if (missingDetails > 0) {
            Text(
                text = stringResource(R.string.meowmi_mangadex_follows_missing_details, missingDetails),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ViewChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        },
    )
}

@Composable
private fun EmptyNote() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.meowmi_mangadex_follows_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.meowmi_mangadex_follows_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun FollowGridItem(
    card: Card,
    sourceId: Long,
    sourceLang: String,
    isSelected: Boolean,
    onToggle: () -> Unit,
) {
    val isAdult = card.contentRating in ADULT_RATINGS
    val lacksEnglish = MeowmiMangaDexFollows.lacksEnglishChapters(card, sourceLang)
    val endBadges: (@Composable RowScope.() -> Unit)? = if (isAdult || lacksEnglish) {
        {
            if (isAdult) {
                Badge(text = stringResource(R.string.meowmi_mangadex_follows_badge_adult))
            }
            if (lacksEnglish) {
                Badge(
                    text = stringResource(R.string.meowmi_mangadex_follows_badge_no_english),
                    color = MaterialTheme.colorScheme.tertiary,
                    textColor = MaterialTheme.colorScheme.onTertiary,
                )
            }
        }
    } else {
        null
    }

    MangaCompactGridItem(
        title = card.title,
        coverData = MangaCover(
            // The title is not in the library yet, so it has no number of its own; this one only
            // has to stay the same for the same title while the list is on screen.
            mangaId = card.id.hashCode().toLong(),
            sourceId = sourceId,
            isMangaFavorite = false,
            url = MeowmiMangaDexFollows.coverUrl(card.id, card.coverFileName),
            lastModified = null,
        ),
        isSelected = isSelected,
        coverAlpha = if (card.inLibrary) CommonMangaItemDefaults.BrowseFavoriteCoverAlpha else 1f,
        coverBadgeStart = {
            InLibraryBadge(enabled = card.inLibrary)
        },
        coverBadgeEnd = endBadges,
        onClick = onToggle,
        onLongClick = onToggle,
    )
}

@Composable
private fun StatusPanel(
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    contentPadding: PaddingValues,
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
                    stringResource(R.string.meowmi_mangadex_follows_adding)
                } else {
                    stringResource(R.string.meowmi_mangadex_follows_add_selected, count)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChooseShelfDialog(
    shelves: List<Shelf>,
    onConfirm: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    if (shelves.isEmpty()) return

    var selectedId by remember(shelves) { mutableStateOf(shelves.first().categoryId) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.meowmi_mangadex_follows_choose_shelf_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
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
                            text = when {
                                shelf.isDefault -> stringResource(R.string.meowmi_mangadex_follows_shelf_default)
                                shelf.isVault -> stringResource(
                                    R.string.meowmi_mangadex_follows_shelf_vault,
                                    shelf.name,
                                )
                                else -> shelf.name
                            },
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
                Text(text = stringResource(R.string.meowmi_mangadex_follows_choose_shelf_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.meowmi_mangadex_follows_choose_shelf_cancel))
            }
        },
    )
}

/** MangaDex content ratings that mark a title as adult-only. */
private val ADULT_RATINGS = setOf("erotica", "pornographic")

private val TOKEN_SUB_ERROR_REGEX = Regex("invalid token sub format|token sub", RegexOption.IGNORE_CASE)
