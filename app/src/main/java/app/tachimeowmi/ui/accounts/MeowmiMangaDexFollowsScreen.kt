package app.tachimeowmi.ui.accounts

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.ContentCopy
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihon.icons.materialsymbols.rounded.KeyboardArrowUp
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
import java.io.ByteArrayOutputStream
import java.io.IOException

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
        val clipboard = LocalClipboard.current
        val scope = rememberCoroutineScope()
        val viewModel = metroViewModel<MeowmiMangaDexFollowsViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()
        val snackbarHostState = remember { SnackbarHostState() }
        var query by rememberSaveable { mutableStateOf(state.filter.query) }
        LaunchedEffect(state.filter.query) {
            if (query != state.filter.query) query = state.filter.query
        }
        var listInput by rememberSaveable { mutableStateOf("") }
        val scriptCopiedMessage = stringResource(R.string.meowmi_mangadex_follows_import_script_copied)
        val fileReadErrorMessage = stringResource(R.string.meowmi_mangadex_follows_import_file_error)
        val fileTooLargeMessage = stringResource(R.string.meowmi_mangadex_follows_import_file_too_large)
        val scriptLabel = stringResource(R.string.meowmi_mangadex_follows_import_copy_script)

        val jsonPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val readResult = try {
                    withContext(Dispatchers.IO) {
                        readPickedJson(context, uri)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: FileTooLargeException) {
                    viewModel.reportImportFileError(fileTooLargeMessage)
                    return@launch
                } catch (_: IOException) {
                    viewModel.reportImportFileError(fileReadErrorMessage)
                    return@launch
                } catch (_: SecurityException) {
                    viewModel.reportImportFileError(fileReadErrorMessage)
                    return@launch
                }
                viewModel.loadImportedJson(readResult.text, readResult.fileName)
            }
        }

        val onCopyExportScript: () -> Unit = {
            scope.launch {
                clipboard.setClipEntry(
                    ClipData.newPlainText(scriptLabel, MeowmiMangaDexFollows.BROWSER_EXPORT_SCRIPT).toClipEntry(),
                )
                snackbarHostState.showSnackbar(scriptCopiedMessage)
            }
        }
        val onPickJson: () -> Unit = {
            viewModel.clearImportProblem()
            jsonPicker.launch(arrayOf("application/json", "*/*"))
        }
        val onLoadPublicList: () -> Unit = {
            viewModel.loadPublicList(listInput)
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

        BackHandler(enabled = state.selected.isNotEmpty()) {
            viewModel.clearSelection()
        }

        val phase = state.phase
        val selectAll = AppBar.Action(
            title = stringResource(R.string.meowmi_mangadex_follows_action_select_all),
            icon = MaterialSymbols.Rounded.SelectAll,
            onClick = viewModel::selectAllShown,
        )
        val importOther = AppBar.OverflowAction(
            title = stringResource(R.string.meowmi_mangadex_follows_import_open_dialog),
            onClick = viewModel::openImportDialog,
        )
        val signOut = AppBar.OverflowAction(
            title = stringResource(R.string.meowmi_mangadex_follows_action_sign_out),
            onClick = viewModel::signOut,
        )

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(R.string.meowmi_mangadex_follows_title),
                    subtitle = when {
                        phase is Phase.Ready && !state.importLabel.isNullOrBlank() -> state.importLabel
                        phase is Phase.Ready -> state.source?.let { "${it.name} (${it.lang.uppercase()})" }
                        else -> null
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
                                    importOther,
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
                    listInput = listInput,
                    onListInputChange = { listInput = it },
                    isLoadingImport = state.isLoadingImport,
                    importProblem = state.importProblem,
                    onLoadPublicList = onLoadPublicList,
                    onPickJson = onPickJson,
                    onCopyExportScript = onCopyExportScript,
                    contentPadding = contentPadding,
                )

                is Phase.Failed -> StatusPanel(
                    title = stringResource(R.string.meowmi_mangadex_follows_error_title),
                    body = problemText(phase.problem),
                    primaryLabel = stringResource(R.string.meowmi_mangadex_follows_action_try_again),
                    onPrimary = viewModel::start,
                    contentPadding = contentPadding,
                    extraContent = {
                        ImportWithoutLoginCard(
                            listInput = listInput,
                            onListInputChange = { listInput = it },
                            isBusy = state.isLoadingImport,
                            problem = state.importProblem,
                            onLoadPublicList = onLoadPublicList,
                            onPickJson = onPickJson,
                            onCopyExportScript = onCopyExportScript,
                        )
                    },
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
                                importLabel = state.importLabel,
                                onImportOther = viewModel::openImportDialog,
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
            Dialog.ImportOptions -> ImportOptionsDialog(
                listInput = listInput,
                onListInputChange = { listInput = it },
                isBusy = state.isLoadingImport,
                problem = state.importProblem,
                onLoadPublicList = onLoadPublicList,
                onPickJson = onPickJson,
                onCopyExportScript = onCopyExportScript,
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
        Problem.InvalidListId -> stringResource(R.string.meowmi_mangadex_follows_problem_invalid_list_id)
        Problem.ListNotFound -> stringResource(R.string.meowmi_mangadex_follows_problem_list_not_found)
        is Problem.InvalidImport -> {
            val detail = problem.detail?.takeIf { it.isNotBlank() }
            if (detail == null) {
                stringResource(R.string.meowmi_mangadex_follows_problem_invalid_import)
            } else {
                stringResource(R.string.meowmi_mangadex_follows_problem_invalid_import_detail, detail)
            }
        }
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
    listInput: String,
    onListInputChange: (String) -> Unit,
    isLoadingImport: Boolean,
    importProblem: Problem?,
    onLoadPublicList: () -> Unit,
    onPickJson: () -> Unit,
    onCopyExportScript: () -> Unit,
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

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            ImportWithoutLoginCard(
                listInput = listInput,
                onListInputChange = onListInputChange,
                isBusy = isLoadingImport,
                problem = importProblem,
                onLoadPublicList = onLoadPublicList,
                onPickJson = onPickJson,
                onCopyExportScript = onCopyExportScript,
            )
        }
    }
}

@Composable
private fun ImportWithoutLoginCard(
    listInput: String,
    onListInputChange: (String) -> Unit,
    isBusy: Boolean,
    problem: Problem?,
    onLoadPublicList: () -> Unit,
    onPickJson: () -> Unit,
    onCopyExportScript: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showGuide by rememberSaveable { mutableStateOf(false) }

    OutlinedCard(
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.meowmi_mangadex_follows_import_card_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.meowmi_mangadex_follows_import_card_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = listInput,
                onValueChange = onListInputChange,
                enabled = !isBusy,
                label = { Text(text = stringResource(R.string.meowmi_mangadex_follows_import_list_label)) },
                placeholder = {
                    Text(
                        text = stringResource(R.string.meowmi_mangadex_follows_import_list_placeholder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            if (problem != null) {
                Text(
                    text = problemText(problem),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Button(
                onClick = onLoadPublicList,
                enabled = !isBusy && listInput.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(
                        if (isBusy) {
                            R.string.meowmi_mangadex_follows_import_loading
                        } else {
                            R.string.meowmi_mangadex_follows_import_list_action
                        },
                    ),
                )
            }

            OutlinedButton(
                onClick = onPickJson,
                enabled = !isBusy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.meowmi_mangadex_follows_import_json_action))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showGuide = !showGuide }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.meowmi_mangadex_follows_import_guide_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (showGuide) {
                        MaterialSymbols.Rounded.KeyboardArrowUp
                    } else {
                        MaterialSymbols.Rounded.KeyboardArrowDown
                    },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }

            AnimatedVisibility(visible = showGuide) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.meowmi_mangadex_follows_import_guide_step1),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.meowmi_mangadex_follows_import_guide_step2),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.meowmi_mangadex_follows_import_guide_step3),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = onCopyExportScript,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.meowmi_mangadex_follows_import_copy_script))
                    }
                }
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
    importLabel: String?,
    onImportOther: () -> Unit,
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
        if (!importLabel.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = importLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onImportOther) {
                        Text(text = stringResource(R.string.meowmi_mangadex_follows_import_open_dialog))
                    }
                }
            }
        }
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
    extraContent: (@Composable () -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 24.dp),
        contentAlignment = if (extraContent == null) Alignment.Center else Alignment.TopCenter,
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
            if (extraContent != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                extraContent()
            }
        }
    }
}

@Composable
private fun ImportOptionsDialog(
    listInput: String,
    onListInputChange: (String) -> Unit,
    isBusy: Boolean,
    problem: Problem?,
    onLoadPublicList: () -> Unit,
    onPickJson: () -> Unit,
    onCopyExportScript: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.meowmi_mangadex_follows_import_card_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                ImportWithoutLoginCard(
                    listInput = listInput,
                    onListInputChange = onListInputChange,
                    isBusy = isBusy,
                    problem = problem,
                    onLoadPublicList = onLoadPublicList,
                    onPickJson = onPickJson,
                    onCopyExportScript = onCopyExportScript,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.meowmi_mangadex_follows_import_close))
            }
        },
    )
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

private const val MAX_IMPORT_JSON_BYTES = 15L * 1024L * 1024L

private class FileTooLargeException : IOException()

private data class PickedJson(val text: String, val fileName: String?)

private fun readPickedJson(context: Context, uri: Uri): PickedJson {
    val resolver = context.contentResolver
    val fileName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
    val stream = resolver.openInputStream(uri) ?: throw IOException("Unable to open selected file.")
    val text = stream.use { input ->
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > MAX_IMPORT_JSON_BYTES) throw FileTooLargeException()
            out.write(buffer, 0, read)
        }
        out.toString(Charsets.UTF_8.name())
    }
    return PickedJson(text = text, fileName = fileName)
}
