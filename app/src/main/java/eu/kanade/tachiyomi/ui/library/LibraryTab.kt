package eu.kanade.tachiyomi.ui.library

import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.util.fastAll
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tachimeowmi.covers.MeowmiCoverWorker
import app.tachimeowmi.ui.accounts.MeowmiNhentaiFavoritesScreen
import app.tachimeowmi.ui.home.MeowmiEmptyLibraryContent
import app.tachimeowmi.ui.home.MeowmiQuickPreviewDialog
import app.tachimeowmi.ui.home.MeowmiShelfBar
import app.tachimeowmi.ui.home.MeowmiShelfTools
import app.tachimeowmi.ui.home.MeowmiSmartHomeHeader
import app.tachimeowmi.ui.home.MeowmiTagFilterSheet
import app.tachimeowmi.ui.home.MeowmiVaultNavigator
import app.tachimeowmi.ui.home.MeowmiVaultSheet
import app.tachimeowmi.ui.home.SmartShelfSettings
import app.tachimeowmi.ui.home.globalLibraryQuery
import app.tachimeowmi.ui.importwizard.MeowmiImportWizardScreen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.TabOptions
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.library.DeleteLibraryMangaDialog
import eu.kanade.presentation.library.LibrarySettingsDialog
import eu.kanade.presentation.library.components.LibraryContent
import eu.kanade.presentation.library.components.LibraryToolbar
import eu.kanade.presentation.library.components.MeowmiContinueReadingBanner
import eu.kanade.presentation.manga.components.LibraryBottomActionMenu
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.library.LibraryUpdateWorker
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.GlobalSearchScreen
import eu.kanade.tachiyomi.ui.category.CategoryScreen
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import mihon.feature.migration.config.MigrationConfigScreen
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.CollectionsBookmark
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.source.local.isLocal
import androidx.compose.ui.res.stringResource as androidStringResource

data object LibraryTab : Tab {

    override val options: TabOptions
        @Composable
        get() = TabOptions(
            index = 0u,
            title = androidStringResource(R.string.meowmi_home_tab),
            icon = rememberVectorPainter(MaterialSymbols.Rounded.CollectionsBookmark),
        )

    override suspend fun onReselect(navigator: Navigator) {
        requestOpenSettingsSheet()
    }

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val haptic = LocalHapticFeedback.current

        val viewModel = metroViewModel<LibraryViewModel>()
        val settingsViewModel = metroViewModel<LibrarySettingsViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()

        val snackbarHostState = remember { SnackbarHostState() }
        var showVaultSheet by rememberSaveable { mutableStateOf(false) }
        var showShelfTools by remember { mutableStateOf(false) }
        var showTagFilterSheet by remember { mutableStateOf(false) }
        val shelfSettings by viewModel.shelfSettings.collectAsStateWithLifecycle()
        val shelf = state.libraryData.activeShelf
        val globalQuery = remember(state.searchQuery) { globalLibraryQuery(state.searchQuery) }
        val localSearch = !state.searchQuery.isNullOrBlank() && globalQuery == null
        val defaultCategoryTitle = stringResource(MR.strings.label_default)
        val homeTitle = androidStringResource(R.string.meowmi_home_tab)
        val customCollections = remember(
            state.displayedCategories,
            state.libraryData.shelfMeta,
            state.libraryData.visibleCategoryCounts,
            defaultCategoryTitle,
        ) {
            state.getCustomCollections(defaultCategoryTitle)
        }
        val activeBanner = state.continueReadingBanner.takeIf {
            shelf == null && !state.selectionMode && state.searchQuery.isNullOrEmpty()
        }
        val showSmartHeader = shelf == null && !state.selectionMode &&
            state.searchQuery.isNullOrEmpty() &&
            (
                state.hasSampleManga ||
                    state.continueReading.isNotEmpty() ||
                    state.statusShelves.isNotEmpty() ||
                    customCollections.isNotEmpty()
                )

        val onClickRefresh: suspend (Category?) -> Boolean = { category ->
            val started = LibraryUpdateWorker.startNow(context.workManager, category)
            scope.launch {
                val msgRes = when {
                    !started -> MR.strings.update_already_running
                    category != null -> MR.strings.updating_category
                    else -> MR.strings.updating_library
                }
                snackbarHostState.showSnackbar(context.stringResource(msgRes))
            }
            started
        }

        Scaffold(
            topBar = { scrollBehavior ->
                val title = state.getToolbarTitle(
                    defaultTitle = homeTitle,
                    defaultCategoryTitle = defaultCategoryTitle,
                    page = state.coercedActiveCategoryIndex,
                )
                val hasVisibleItemsInActiveCategory = state.getItemsForCategoryId(state.activeCategory?.id).isNotEmpty()
                LibraryToolbar(
                    hasActiveFilters = state.hasActiveFilters,
                    selectedCount = state.selection.size,
                    title = title,
                    onClickUnselectAll = viewModel::clearSelection,
                    onClickSelectAll = viewModel::selectAll,
                    onClickInvertSelection = viewModel::invertSelection,
                    onClickFilter = viewModel::showSettingsDialog,
                    onClickRefresh = { scope.launch { onClickRefresh(state.activeCategory) } },
                    onClickGlobalUpdate = { scope.launch { onClickRefresh(null) } },
                    onClickSmartShelves = { showShelfTools = true },
                    hasSmartShelf = shelf != null,
                    onClickOpenRandomManga = {
                        scope.launch {
                            val randomItem = viewModel.getRandomLibraryItemForCurrentCategory()
                            if (randomItem != null) {
                                navigator.push(MangaScreen(randomItem.libraryManga.manga.id))
                            } else {
                                snackbarHostState.showSnackbar(
                                    context.stringResource(MR.strings.information_no_entries_found),
                                )
                            }
                        }
                    },
                    searchQuery = state.searchQuery,
                    onSearchQueryChange = viewModel::search,
                    // For scroll overlay when no tab
                    scrollBehavior = scrollBehavior.takeIf {
                        !state.showCategoryTabs && !showSmartHeader && !state.isLibraryEmpty
                    },
                    isVaultUnlocked = state.isVaultUnlocked,
                    onClickVault = { showVaultSheet = true },
                    isCloudSyncing = state.isCloudSyncing,
                    onClickSync = {
                        viewModel.syncCloudNow { _, message ->
                            context.toast(message)
                        }
                    },
                    onClickFixCovers = {
                        MeowmiCoverWorker.enqueue(context, manual = true)
                        scope.launch {
                            snackbarHostState.showSnackbar(context.getString(R.string.meowmi_covers_fix_started))
                        }
                    },
                    onClickSelect = if (hasVisibleItemsInActiveCategory) viewModel::selectFirstVisible else null,
                    hasActiveTagFilters = state.tagFilter.isActive,
                    onClickTags = { showTagFilterSheet = true },
                    onClickQuickPreview = {
                        val selectedId = state.selection.singleOrNull()
                        if (selectedId != null) {
                            viewModel.clearSelection()
                            viewModel.openQuickPreview(selectedId)
                        }
                    }.takeIf { state.selection.size == 1 && state.homeHoverPreview },
                )
            },
            bottomBar = {
                LibraryBottomActionMenu(
                    visible = state.selectionMode,
                    onChangeCategoryClicked = viewModel::openChangeCategoryDialog,
                    onMarkAsReadClicked = { viewModel.markReadSelection(true) },
                    onMarkAsUnreadClicked = { viewModel.markReadSelection(false) },
                    onDownloadClicked = viewModel::performDownloadAction
                        .takeIf { state.selectedManga.fastAll { !it.isLocal() } },
                    onDeleteClicked = viewModel::openDeleteMangaDialog,
                    onMigrateClicked = {
                        val selection = state.selection
                        viewModel.clearSelection()
                        navigator.push(MigrationConfigScreen(selection))
                    },
                )
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { contentPadding ->
            when {
                state.isLoading -> {
                    LoadingScreen(Modifier.padding(contentPadding))
                }
                shelf == null && state.searchQuery.isNullOrEmpty() && !state.hasActiveFilters &&
                    !state.tagFilter.isActive && state.isLibraryEmpty -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(contentPadding)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        if (state.hasSampleManga || state.statusShelves.isNotEmpty() ||
                            customCollections.isNotEmpty()
                        ) {
                            MeowmiSmartHomeHeader(
                                continueReading = state.continueReading,
                                statusShelves = state.statusShelves,
                                customCollections = customCollections,
                                activeCategoryId = state.activeCategory?.id,
                                onClickContinueManga = { navigator.push(MangaScreen(it)) },
                                onClickResumeChapter = { item ->
                                    context.startActivity(
                                        ReaderActivity.newIntent(context, item.mangaId, item.chapterId),
                                    )
                                },
                                onSelectCategoryPage = viewModel::updateActiveCategoryIndex,
                                hasSampleManga = state.hasSampleManga,
                                onClearSamples = viewModel::clearSampleManga,
                                enableHoverPreview = state.homeHoverPreview,
                                onHoverPreview = viewModel::openQuickPreview,
                            )
                        }
                        MeowmiEmptyLibraryContent(
                            onBrowseSources = {
                                scope.launch { HomeScreen.openTab(HomeScreen.Tab.Browse()) }
                            },
                            onImportFromMihon = {
                                navigator.push(MeowmiImportWizardScreen)
                            },
                            onLoadSamples = viewModel::loadSampleManga,
                        )
                    }
                }
                else -> key(shelf) {
                    LibraryContent(
                        categories = if (shelf == null) {
                            state.displayedCategories
                        } else {
                            listOfNotNull(state.activeCategory)
                        },
                        searchQuery = globalQuery,
                        selection = state.selection,
                        contentPadding = contentPadding,
                        currentPage = if (shelf == null) state.coercedActiveCategoryIndex else 0,
                        hasActiveFilters = state.hasActiveFilters || state.tagFilter.isActive ||
                            shelf != null || localSearch,
                        showPageTabs = shelf == null &&
                            ((state.showCategoryTabs && !showSmartHeader) || !state.searchQuery.isNullOrEmpty()),
                        onChangeCurrentPage = { if (shelf == null) viewModel.updateActiveCategoryIndex(it) },
                        onClickManga = { navigator.push(MangaScreen(it)) },
                        onContinueReadingClicked = { it: LibraryManga ->
                            scope.launch {
                                val chapter = viewModel.getNextUnreadChapter(it.manga)
                                if (chapter != null) {
                                    context.startActivity(
                                        ReaderActivity.newIntent(context, chapter.mangaId, chapter.id),
                                    )
                                } else {
                                    snackbarHostState.showSnackbar(context.stringResource(MR.strings.no_next_chapter))
                                }
                            }
                            Unit
                        }.takeIf { state.showMangaContinueButton },
                        onToggleSelection = viewModel::toggleSelection,
                        onToggleRangeSelection = { category, manga ->
                            viewModel.toggleRangeSelection(category, manga)
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        },
                        onRefresh = { onClickRefresh(state.activeCategory.takeIf { shelf == null }) },
                        onGlobalSearchClicked = {
                            globalQuery?.let { navigator.push(GlobalSearchScreen(it)) }
                        },
                        getItemCountForCategory = { state.getItemCountForCategory(it) },
                        getDisplayMode = { viewModel.getDisplayMode() },
                        getColumnsForOrientation = { viewModel.getColumnsForOrientation(it) },
                        getItemsForCategory = { state.getItemsForCategory(it) },
                        headerContent = if (shelf != null && !state.selectionMode) {
                            {
                                MeowmiShelfBar(
                                    shelf = shelf,
                                    onOpen = { showShelfTools = true },
                                    onClear = { viewModel.applySmartShelf(null) },
                                )
                            }
                        } else if (activeBanner != null || showSmartHeader) {
                            {
                                Column {
                                    if (activeBanner != null) {
                                        MeowmiContinueReadingBanner(
                                            banner = activeBanner,
                                            onOpenManga = { navigator.push(MangaScreen(activeBanner.mangaId)) },
                                            onContinue = {
                                                val directChapterId = activeBanner.chapterId
                                                if (directChapterId != null) {
                                                    context.startActivity(
                                                        ReaderActivity.newIntent(
                                                            context,
                                                            activeBanner.mangaId,
                                                            directChapterId,
                                                        ),
                                                    )
                                                } else {
                                                    scope.launch {
                                                        val ch = viewModel.getContinueChapter(activeBanner.mangaId)
                                                        if (ch != null) {
                                                            context.startActivity(
                                                                ReaderActivity.newIntent(context, ch.mangaId, ch.id),
                                                            )
                                                        } else {
                                                            snackbarHostState.showSnackbar(
                                                                context.stringResource(MR.strings.no_next_chapter),
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                            onDismiss = {
                                                viewModel.dismissContinueReadingBanner(activeBanner.dismissKey)
                                            },
                                        )
                                    }
                                    if (showSmartHeader) {
                                        MeowmiSmartHomeHeader(
                                            continueReading = state.continueReading,
                                            statusShelves = state.statusShelves,
                                            customCollections = customCollections,
                                            activeCategoryId = state.activeCategory?.id,
                                            onClickContinueManga = { navigator.push(MangaScreen(it)) },
                                            onClickResumeChapter = { item ->
                                                context.startActivity(
                                                    ReaderActivity.newIntent(context, item.mangaId, item.chapterId),
                                                )
                                            },
                                            onSelectCategoryPage = viewModel::updateActiveCategoryIndex,
                                            hasSampleManga = state.hasSampleManga,
                                            onClearSamples = viewModel::clearSampleManga,
                                            enableHoverPreview = state.homeHoverPreview,
                                            onHoverPreview = viewModel::openQuickPreview,
                                        )
                                    }
                                }
                            }
                        } else {
                            null
                        },
                        vaultCategoryIds = state.vaultCategoryIds,
                    )
                }
            }
        }

        val onDismissRequest = viewModel::closeDialog
        when (val dialog = state.dialog) {
            is LibraryViewModel.Dialog.SettingsSheet -> run {
                LibrarySettingsDialog(
                    onDismissRequest = onDismissRequest,
                    viewModel = settingsViewModel,
                    category = state.activeCategory,
                    reviewScoreProgress = state.reviewScoreProgress,
                    hasCachedReviewScores = state.libraryData.reviewScoresMap.isNotEmpty(),
                    onFetchReviewScores = { viewModel.fetchReviewScoresForVisibleLibrary() },
                    onRetryUnratedScores = { viewModel.fetchReviewScoresForVisibleLibrary(retryUnrated = true) },
                    onCancelReviewScoreFetch = viewModel::cancelReviewScoreFetch,
                )
            }
            is LibraryViewModel.Dialog.ChangeCategory -> {
                ChangeCategoryDialog(
                    initialSelection = dialog.initialSelection,
                    onDismissRequest = onDismissRequest,
                    onEditCategories = {
                        viewModel.clearSelection()
                        navigator.push(CategoryScreen())
                    },
                    onConfirm = { include, exclude ->
                        viewModel.clearSelection()
                        viewModel.setMangaCategories(dialog.manga, include, exclude)
                    },
                    requireSelection = true,
                )
            }
            is LibraryViewModel.Dialog.DeleteManga -> {
                DeleteLibraryMangaDialog(
                    containsLocalManga = dialog.manga.any(Manga::isLocal),
                    onDismissRequest = onDismissRequest,
                    onConfirm = { deleteManga, deleteChapter ->
                        viewModel.removeMangas(dialog.manga, deleteManga, deleteChapter)
                        viewModel.clearSelection()
                    },
                )
            }
            null -> {}
        }

        if (showVaultSheet) {
            MeowmiVaultSheet(
                isUnlocked = state.isVaultUnlocked,
                vaultCategories = state.vaultCategories,
                onUnlock = viewModel::unlockVault,
                onUnlocked = {
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            context.getString(R.string.meowmi_home_vault_unlocked_message),
                        )
                    }
                },
                onLock = viewModel::lockVault,
                onSetViewingVaultSurface = viewModel::setViewingVaultSurface,
                onToggleCategoryHidden = viewModel::toggleCategoryHiddenVault,
                onOpenNhentaiFavorites = { navigator.push(MeowmiNhentaiFavoritesScreen) },
                onDismiss = { showVaultSheet = false },
            )
        }

        if (showShelfTools && !state.isVaultUnlocked) {
            MeowmiShelfTools(
                settings = shelfSettings ?: SmartShelfSettings(),
                searchQuery = state.searchQuery.orEmpty(),
                activeShelf = shelf,
                reviewScoreProgress = state.reviewScoreProgress,
                hasCachedReviewScores = state.libraryData.reviewScoresMap.isNotEmpty(),
                onFetchReviewScores = { viewModel.fetchReviewScoresForVisibleLibrary() },
                onRetryUnratedScores = { viewModel.fetchReviewScoresForVisibleLibrary(retryUnrated = true) },
                onCancelReviewScoreFetch = viewModel::cancelReviewScoreFetch,
                onChange = viewModel::changeSmartShelves,
                onApply = viewModel::applySmartShelf,
                onUpdateActiveSort = viewModel::updateActiveShelfSort,
                onDismiss = { showShelfTools = false },
            )
        }

        state.quickPreview?.let { preview ->
            MeowmiQuickPreviewDialog(
                data = preview,
                onOpenDetails = {
                    viewModel.dismissQuickPreview()
                    navigator.push(MangaScreen(preview.mangaId))
                },
                onRead = {
                    viewModel.dismissQuickPreview()
                    scope.launch {
                        val chapter = viewModel.getContinueChapter(preview.mangaId)
                        if (chapter != null) {
                            context.startActivity(ReaderActivity.newIntent(context, chapter.mangaId, chapter.id))
                        } else {
                            snackbarHostState.showSnackbar(context.stringResource(MR.strings.no_next_chapter))
                        }
                    }
                },
                onDismiss = viewModel::dismissQuickPreview,
            )
        }

        if (showTagFilterSheet) {
            MeowmiTagFilterSheet(
                availableTags = state.libraryData.availableTags,
                filterState = state.tagFilter,
                enrichmentProgress = state.tagEnrichmentProgress,
                onToggleTag = viewModel::toggleTagFilter,
                onModeChange = viewModel::setTagFilterMode,
                onClearFilters = viewModel::clearTagFilters,
                onFetchTags = { viewModel.fetchTagsForVisibleLibrary() },
                onDismiss = { showTagFilterSheet = false },
            )
        }

        LaunchedEffect(state.isVaultUnlocked) {
            if (state.isVaultUnlocked) {
                showShelfTools = false
            } else {
                showTagFilterSheet = false
            }
        }

        BackHandler(enabled = state.selectionMode || state.searchQuery != null || shelf != null) {
            when {
                state.selectionMode -> viewModel.clearSelection()
                state.searchQuery != null -> viewModel.search(null)
                shelf != null -> viewModel.applySmartShelf(null)
            }
        }

        LaunchedEffect(state.selectionMode, state.dialog) {
            HomeScreen.showBottomNav(!state.selectionMode)
        }

        LaunchedEffect(state.isLoading) {
            if (!state.isLoading) {
                (context as? MainActivity)?.ready = true
            }
        }
        // Lets startup be measured up to the library, not just its loading screen
        ReportDrawnWhen { !state.isLoading }

        LaunchedEffect(Unit) {
            launch { queryEvent.receiveAsFlow().collect(viewModel::search) }
            launch { requestSettingsSheetEvent.receiveAsFlow().collectLatest { viewModel.showSettingsDialog() } }
            launch { MeowmiVaultNavigator.openVaultRequests.collectLatest { showVaultSheet = true } }
        }
    }

    // For invoking search from other screen
    private val queryEvent = Channel<String>()
    suspend fun search(query: String) = queryEvent.send(query)

    // For opening settings sheet in LibraryController
    private val requestSettingsSheetEvent = Channel<Unit>()
    private suspend fun requestOpenSettingsSheet() = requestSettingsSheetEvent.send(Unit)
}
