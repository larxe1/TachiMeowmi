package app.tachimeowmi.ui.migration

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.relativeDateText
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.formatChapterNumber
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.browse.migration.search.MigrateSearchScreen
import eu.kanade.tachiyomi.ui.browse.migration.search.MigrateSourceSearchScreen
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import mihon.domain.migration.models.MigrationFlag
import mihon.feature.common.utils.getLabel
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.OpenInNew
import mihon.icons.materialsymbols.rounded.ArrowDownward
import mihon.icons.materialsymbols.rounded.ArrowUpward
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Error
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihon.icons.materialsymbols.rounded.KeyboardArrowUp
import mihon.icons.materialsymbols.rounded.Refresh
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.i18n.stringResource as mokoStringResource

data class MeowmiMigratePreviewScreen(
    private val currentMangaId: Long,
    private val targetMangaId: Long,
    private val popToBrowseOnComplete: Boolean = false,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        val viewModel = assistedMetroViewModel<MeowmiMigratePreviewViewModel, MeowmiMigratePreviewViewModel.Factory> {
            create(
                currentMangaId = currentMangaId,
                targetMangaId = targetMangaId,
            )
        }
        val state by viewModel.state.collectAsStateWithLifecycle()

        val navigateAfterMigrate: (Long, Boolean) -> Unit = { newMangaId, replaced ->
            if (popToBrowseOnComplete) {
                scope.launch {
                    navigator.popUntilRoot()
                    HomeScreen.openTab(HomeScreen.Tab.Browse())
                    navigator.push(MangaScreen(newMangaId))
                }
            } else {
                navigator.popUntil { screen ->
                    screen !is MeowmiMigratePreviewScreen &&
                        screen !is MigrateSearchScreen &&
                        screen !is MigrateSourceSearchScreen
                }
                if (replaced && navigator.lastItem is MangaScreen) {
                    navigator.replace(MangaScreen(newMangaId))
                } else {
                    navigator.push(MangaScreen(newMangaId))
                }
            }
        }

        val navigateAfterLinkBackup: (Long) -> Unit = { linkedPrimaryId ->
            val sourceLabel = state.targetSourceName.ifBlank { state.targetManga?.title.orEmpty() }
            if (sourceLabel.isNotBlank()) {
                context.toast(context.getString(R.string.meowmi_migrate_preview_linked_toast, sourceLabel))
            }
            val hasExistingMangaScreen = navigator.items.any { it is MangaScreen }
            if (hasExistingMangaScreen) {
                navigator.popUntil { it is MangaScreen }
            } else if (popToBrowseOnComplete) {
                scope.launch {
                    navigator.popUntilRoot()
                    HomeScreen.openTab(HomeScreen.Tab.Browse())
                    navigator.push(MangaScreen(linkedPrimaryId))
                }
            } else {
                navigator.popUntil { screen ->
                    screen !is MeowmiMigratePreviewScreen &&
                        screen !is MigrateSearchScreen &&
                        screen !is MigrateSourceSearchScreen
                }
                navigator.push(MangaScreen(linkedPrimaryId))
            }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                topBar = { scrollBehavior ->
                    AppBar(
                        title = state.targetManga?.title
                            ?: stringResource(R.string.meowmi_migrate_preview_title),
                        subtitle = state.targetSourceName.ifBlank { null },
                        navigateUp = navigator::pop,
                        actions = {
                            IconButton(onClick = viewModel::toggleSortOrder) {
                                Icon(
                                    imageVector = if (state.sortDescending) {
                                        MaterialSymbols.Rounded.ArrowDownward
                                    } else {
                                        MaterialSymbols.Rounded.ArrowUpward
                                    },
                                    contentDescription = stringResource(
                                        if (state.sortDescending) {
                                            R.string.meowmi_migrate_preview_sort_asc
                                        } else {
                                            R.string.meowmi_migrate_preview_sort_desc
                                        },
                                    ),
                                )
                            }
                            IconButton(
                                onClick = { navigator.push(MangaScreen(targetMangaId, true)) },
                            ) {
                                Icon(
                                    imageVector = MaterialSymbols.AutoMirroredRounded.OpenInNew,
                                    contentDescription = stringResource(R.string.meowmi_migrate_preview_open_entry),
                                )
                            }
                        },
                        scrollBehavior = scrollBehavior,
                    )
                },
                bottomBar = {
                    MigratePreviewBottomBar(
                        state = state,
                        onToggleFlag = viewModel::toggleFlag,
                        onDismissError = viewModel::clearActionError,
                        onClickLinkBackup = {
                            viewModel.linkAsBackup(onSuccess = navigateAfterLinkBackup)
                        },
                        onClickCopy = {
                            viewModel.migrate(
                                replace = false,
                                onSuccess = { newId -> navigateAfterMigrate(newId, false) },
                            )
                        },
                        onClickMigrate = {
                            viewModel.migrate(
                                replace = true,
                                onSuccess = { newId -> navigateAfterMigrate(newId, true) },
                            )
                        },
                    )
                },
            ) { contentPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding),
                ) {
                    ComparisonHeaderCard(
                        state = state,
                        onRetry = viewModel::retryFetchChapters,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        when {
                            state.isLoadingChapters && state.targetChapters.isEmpty() -> {
                                ChaptersLoadingState(modifier = Modifier.fillMaxSize())
                            }
                            state.chapterLoadError != null && state.targetChapters.isEmpty() -> {
                                ChaptersErrorState(
                                    message = state.chapterLoadError
                                        ?: stringResource(R.string.meowmi_migrate_preview_load_error_fallback),
                                    onRetry = viewModel::retryFetchChapters,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            !state.isLoadingChapters && state.targetChapters.isEmpty() -> {
                                EmptyScreen(
                                    message = stringResource(R.string.meowmi_migrate_preview_empty_chapters),
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            else -> {
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(vertical = 4.dp),
                                ) {
                                    items(
                                        items = state.targetChapters,
                                        key = { it.id },
                                    ) { chapter ->
                                        PreviewChapterRow(chapter = chapter)
                                        HorizontalDivider(
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (state.isWorking) {
                LoadingScreen(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.7f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                )
            }
        }
    }
}

@Composable
private fun ComparisonHeaderCard(
    state: MeowmiMigratePreviewViewModel.State,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MangaCover.Book(
                    data = state.targetManga,
                    modifier = Modifier.width(52.dp),
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val currentSummary = if (state.currentLatestChapter != null) {
                        stringResource(
                            R.string.meowmi_migrate_preview_current_summary_latest,
                            state.currentSourceName,
                            state.currentChapterCount,
                            formatChapterNumber(state.currentLatestChapter),
                        )
                    } else {
                        stringResource(
                            R.string.meowmi_migrate_preview_current_summary,
                            state.currentSourceName,
                            state.currentChapterCount,
                        )
                    }
                    Text(
                        text = currentSummary,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    val newSummary = when {
                        state.isLoadingChapters && state.targetChapters.isEmpty() -> {
                            stringResource(
                                R.string.meowmi_migrate_preview_new_loading,
                                state.targetSourceName,
                            )
                        }
                        state.targetLatestChapter != null -> {
                            stringResource(
                                R.string.meowmi_migrate_preview_new_summary_latest,
                                state.targetSourceName,
                                state.targetChapters.size,
                                formatChapterNumber(state.targetLatestChapter),
                            )
                        }
                        else -> {
                            stringResource(
                                R.string.meowmi_migrate_preview_new_summary,
                                state.targetSourceName,
                                state.targetChapters.size,
                            )
                        }
                    }
                    Text(
                        text = newSummary,
                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (state.isLoadingChapters && state.targetChapters.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.meowmi_migrate_preview_refreshing_chapters),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            if (state.chapterLoadError != null && state.targetChapters.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = state.chapterLoadError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(text = stringResource(R.string.meowmi_migrate_preview_retry))
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewChapterRow(
    chapter: Chapter,
) {
    val uploadDateText = chapter.dateUpload?.let { relativeDateText(it) }
    val scanlatorText = chapter.scanlator?.takeIf { it.isNotBlank() }
    val subtitle = remember(uploadDateText, scanlatorText) {
        listOfNotNull(uploadDateText, scanlatorText).joinToString(" • ")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = chapter.name,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChaptersLoadingState(
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.meowmi_migrate_preview_loading_chapters),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ChaptersErrorState(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = MaterialSymbols.Rounded.Error,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(36.dp),
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(14.dp))
        FilledTonalButton(onClick = onRetry) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Refresh,
                contentDescription = null,
                modifier = Modifier
                    .padding(end = 6.dp)
                    .size(18.dp),
            )
            Text(text = stringResource(R.string.meowmi_migrate_preview_retry))
        }
    }
}

@Composable
private fun MigratePreviewBottomBar(
    state: MeowmiMigratePreviewViewModel.State,
    onToggleFlag: (MigrationFlag) -> Unit,
    onDismissError: () -> Unit,
    onClickLinkBackup: () -> Unit,
    onClickCopy: () -> Unit,
    onClickMigrate: () -> Unit,
) {
    var optionsExpanded by rememberSaveable { mutableStateOf(false) }
    val actionsEnabled = !state.isWorking && state.currentManga != null && state.targetManga != null
    val activeFlagCount = state.applicableFlags.count { it in state.selectedFlags }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 3.dp,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (state.actionError != null) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 8.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = state.actionError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Close,
                                contentDescription = stringResource(R.string.meowmi_migrate_preview_dismiss_error),
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            if (state.applicableFlags.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { optionsExpanded = !optionsExpanded }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_migrate_preview_options_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(
                            R.string.meowmi_migrate_preview_options_count,
                            activeFlagCount,
                            state.applicableFlags.size,
                        ),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        imageVector = if (optionsExpanded) {
                            MaterialSymbols.Rounded.KeyboardArrowDown
                        } else {
                            MaterialSymbols.Rounded.KeyboardArrowUp
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                AnimatedVisibility(visible = optionsExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        state.applicableFlags.fastForEach { flag ->
                            LabeledCheckbox(
                                label = mokoStringResource(flag.getLabel()),
                                checked = flag in state.selectedFlags,
                                onCheckedChange = { onToggleFlag(flag) },
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = onClickLinkBackup,
                    enabled = actionsEnabled,
                    modifier = Modifier.weight(1.15f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_migrate_preview_action_link_backup),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onClickCopy,
                    enabled = actionsEnabled,
                    modifier = Modifier.weight(0.85f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_migrate_preview_action_copy),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Button(
                    onClick = onClickMigrate,
                    enabled = actionsEnabled,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_migrate_preview_action_migrate),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
