package eu.kanade.tachiyomi.ui.updates

import android.content.Context
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as androidStringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.history.HistoryScreen
import eu.kanade.presentation.history.components.HistoryDeleteAllDialog
import eu.kanade.presentation.history.components.HistoryDeleteDialog
import eu.kanade.presentation.manga.DuplicateMangaDialog
import eu.kanade.presentation.updates.UpdateScreen
import eu.kanade.presentation.updates.UpdatesDeleteConfirmationDialog
import eu.kanade.presentation.updates.UpdatesFilterDialog
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.category.CategoryScreen
import eu.kanade.tachiyomi.ui.download.DownloadQueueScreen
import eu.kanade.tachiyomi.ui.history.HistoryViewModel
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.updates.UpdatesViewModel.Event
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import mihon.feature.migration.dialog.MigrateMangaDialog
import mihon.feature.upcoming.UpcomingScreen
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.i18n.MR

data object UpdatesTab : Tab {

    private val showHistoryFlow = MutableStateFlow(false)
    private val resumeLastChapterReadEvent = Channel<Unit>(Channel.BUFFERED)

    fun selectSegment(showHistory: Boolean) {
        showHistoryFlow.value = showHistory
    }

    override val options: TabOptions
        @Composable
        get() {
            val isSelected = LocalTabNavigator.current.current.key == key
            val image = AnimatedImageVector.animatedVectorResource(R.drawable.animated_updates)
            return TabOptions(
                index = 1u,
                title = androidStringResource(R.string.meowmi_updates_tab_title),
                icon = rememberAnimatedVectorPainter(image, isSelected),
            )
        }

    override suspend fun onReselect(navigator: Navigator) {
        if (showHistoryFlow.value) {
            resumeLastChapterReadEvent.send(Unit)
        } else {
            navigator.push(DownloadQueueScreen)
        }
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val updatesViewModel = metroViewModel<UpdatesViewModel>()
        val settingsViewModel = metroViewModel<UpdatesSettingsViewModel>()
        val historyViewModel = metroViewModel<HistoryViewModel>()
        val updatesState by updatesViewModel.state.collectAsStateWithLifecycle()
        val historyState by historyViewModel.state.collectAsStateWithLifecycle()
        val showHistory by showHistoryFlow.collectAsStateWithLifecycle()

        Crossfade(
            targetState = showHistory,
            animationSpec = tween(durationMillis = 160),
            label = "updatesHistorySegment",
        ) { isHistory ->
            if (isHistory) {
                HistoryScreen(
                    state = historyState,
                    snackbarHostState = historyViewModel.snackbarHostState,
                    onSearchQueryChange = historyViewModel::updateSearchQuery,
                    onClickCover = { navigator.push(MangaScreen(it)) },
                    onClickResume = historyViewModel::getNextChapterForManga,
                    onClickFavorite = historyViewModel::addFavorite,
                    onDialogChange = historyViewModel::setDialog,
                    embeddedInUpdatesTab = true,
                    onSelectUpdatesSegment = { selectSegment(false) },
                )
            } else {
                UpdateScreen(
                    state = updatesState,
                    snackbarHostState = updatesViewModel.snackbarHostState,
                    lastUpdated = updatesViewModel.lastUpdated,
                    onClickCover = { item -> navigator.push(MangaScreen(item.update.mangaId)) },
                    onSelectAll = updatesViewModel::toggleAllSelection,
                    onInvertSelection = updatesViewModel::invertSelection,
                    onUpdateLibrary = updatesViewModel::updateLibrary,
                    onDownloadChapter = updatesViewModel::downloadChapters,
                    onMultiBookmarkClicked = updatesViewModel::bookmarkUpdates,
                    onMultiMarkAsReadClicked = updatesViewModel::markUpdatesRead,
                    onMultiDeleteClicked = updatesViewModel::showConfirmDeleteChapters,
                    onUpdateSelected = updatesViewModel::toggleSelection,
                    onOpenChapter = {
                        val intent = ReaderActivity.newIntent(context, it.update.mangaId, it.update.chapterId)
                        context.startActivity(intent)
                    },
                    onCalendarClicked = { navigator.push(UpcomingScreen()) },
                    onFilterClicked = updatesViewModel::showFilterDialog,
                    hasActiveFilters = updatesState.hasActiveFilters,
                    onSelectHistorySegment = { selectSegment(true) },
                    onSelectScope = updatesViewModel::setScope,
                    onClearFailures = updatesViewModel::clearFailures,
                    onRetryFailure = updatesViewModel::retryFailedManga,
                    onOpenManga = { mangaId -> navigator.push(MangaScreen(mangaId)) },
                )
            }
        }

        if (!showHistory) {
            val onDismissDialog = { updatesViewModel.setDialog(null) }
            when (val dialog = updatesState.dialog) {
                is UpdatesViewModel.Dialog.DeleteConfirmation -> {
                    UpdatesDeleteConfirmationDialog(
                        onDismissRequest = onDismissDialog,
                        onConfirm = { updatesViewModel.deleteChapters(dialog.toDelete) },
                    )
                }
                is UpdatesViewModel.Dialog.FilterSheet -> {
                    UpdatesFilterDialog(
                        onDismissRequest = onDismissDialog,
                        viewModel = settingsViewModel,
                    )
                }
                null -> {}
            }
        } else {
            val onDismissRequest = { historyViewModel.setDialog(null) }
            when (val dialog = historyState.dialog) {
                is HistoryViewModel.Dialog.Delete -> {
                    HistoryDeleteDialog(
                        onDismissRequest = onDismissRequest,
                        onDelete = { all ->
                            if (all) {
                                historyViewModel.removeAllFromHistory(dialog.history.mangaId)
                            } else {
                                historyViewModel.removeFromHistory(dialog.history)
                            }
                        },
                    )
                }
                is HistoryViewModel.Dialog.DeleteAll -> {
                    HistoryDeleteAllDialog(
                        onDismissRequest = onDismissRequest,
                        onDelete = historyViewModel::removeAllHistory,
                    )
                }
                is HistoryViewModel.Dialog.DuplicateManga -> {
                    DuplicateMangaDialog(
                        duplicates = dialog.duplicates,
                        onDismissRequest = onDismissRequest,
                        onConfirm = { historyViewModel.addFavorite(dialog.manga) },
                        onOpenManga = { navigator.push(MangaScreen(it.id)) },
                        onMigrate = { historyViewModel.showMigrateDialog(dialog.manga, it) },
                    )
                }
                is HistoryViewModel.Dialog.ChangeCategory -> {
                    ChangeCategoryDialog(
                        initialSelection = dialog.initialSelection,
                        onDismissRequest = onDismissRequest,
                        onEditCategories = { navigator.push(CategoryScreen()) },
                        onConfirm = { include, _ ->
                            historyViewModel.moveMangaToCategoriesAndAddToLibrary(dialog.manga, include)
                        },
                    )
                }
                is HistoryViewModel.Dialog.Migrate -> {
                    MigrateMangaDialog(
                        current = dialog.current,
                        target = dialog.target,
                        onClickTitle = { navigator.push(MangaScreen(dialog.current.id)) },
                        onDismissRequest = onDismissRequest,
                    )
                }
                null -> {}
            }
        }

        LaunchedEffect(Unit) {
            updatesViewModel.events.collectLatest { event ->
                when (event) {
                    Event.InternalError -> updatesViewModel.snackbarHostState.showSnackbar(
                        context.stringResource(MR.strings.internal_error),
                    )
                    is Event.LibraryUpdateTriggered -> {
                        val msg = if (event.started) {
                            MR.strings.updating_library
                        } else {
                            MR.strings.update_already_running
                        }
                        updatesViewModel.snackbarHostState.showSnackbar(context.stringResource(msg))
                    }
                    is Event.OpenWebView -> {
                        navigator.push(
                            WebViewScreen(
                                url = event.url,
                                initialTitle = event.title,
                                sourceId = event.sourceId,
                            ),
                        )
                    }
                    is Event.OpenManga -> {
                        navigator.push(MangaScreen(event.mangaId))
                    }
                    is Event.SingleRefreshComplete -> {
                        updatesViewModel.snackbarHostState.showSnackbar(
                            context.getString(
                                R.string.meowmi_updates_single_refresh_done,
                                event.mangaTitle,
                                event.newChaptersCount,
                            ),
                        )
                    }
                    is Event.SingleRefreshFailed -> {
                        updatesViewModel.snackbarHostState.showSnackbar(
                            context.getString(
                                R.string.meowmi_updates_single_refresh_failed,
                                event.mangaTitle,
                            ),
                        )
                    }
                }
            }
        }

        LaunchedEffect(Unit) {
            historyViewModel.events.collectLatest { event ->
                when (event) {
                    HistoryViewModel.Event.InternalError ->
                        historyViewModel.snackbarHostState.showSnackbar(
                            context.stringResource(MR.strings.internal_error),
                        )
                    HistoryViewModel.Event.HistoryCleared ->
                        historyViewModel.snackbarHostState.showSnackbar(
                            context.stringResource(MR.strings.clear_history_completed),
                        )
                    is HistoryViewModel.Event.OpenChapter ->
                        openChapter(context, historyViewModel.snackbarHostState, event.chapter)
                }
            }
        }

        LaunchedEffect(Unit) {
            resumeLastChapterReadEvent.receiveAsFlow().collectLatest {
                openChapter(context, historyViewModel.snackbarHostState, historyViewModel.getNextChapter())
            }
        }

        LaunchedEffect(showHistory, updatesState.selectionMode) {
            HomeScreen.showBottomNav(showHistory || !updatesState.selectionMode)
        }

        LaunchedEffect(showHistory, updatesState.isLoading, historyState.list) {
            val isReady = if (showHistory) historyState.list != null else !updatesState.isLoading
            if (isReady) {
                (context as? MainActivity)?.ready = true
            }
        }

        DisposableEffect(Unit) {
            updatesViewModel.resetNewUpdatesCount()

            onDispose {
                updatesViewModel.resetNewUpdatesCount()
            }
        }
    }

    private suspend fun openChapter(
        context: Context,
        snackbarHostState: SnackbarHostState,
        chapter: Chapter?,
    ) {
        if (chapter != null) {
            val intent = ReaderActivity.newIntent(context, chapter.mangaId, chapter.id)
            context.startActivity(intent)
        } else {
            snackbarHostState.showSnackbar(context.stringResource(MR.strings.no_next_chapter))
        }
    }
}
