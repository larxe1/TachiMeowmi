package eu.kanade.presentation.updates

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastAny
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.tachimeowmi.data.UpdateRunFailure
import app.tachimeowmi.data.UpdateRunState
import app.tachimeowmi.data.UpdateScope
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.presentation.manga.components.MangaBottomActionMenu
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.updates.UpdatesItem
import eu.kanade.tachiyomi.ui.updates.UpdatesViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.OpenInNew
import mihon.icons.materialsymbols.rounded.CalendarMonth
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Error
import mihon.icons.materialsymbols.rounded.FilterList
import mihon.icons.materialsymbols.rounded.FlipToBack
import mihon.icons.materialsymbols.rounded.Info
import mihon.icons.materialsymbols.rounded.Public
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.SelectAll
import mihon.icons.materialsymbols.roundedfilled.Warning
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.theme.MeowmiHealthColors
import tachiyomi.presentation.core.theme.active
import kotlin.time.Duration.Companion.seconds
import androidx.compose.ui.res.stringResource as androidStringResource

private const val PREFS_UPDATES_UI = "meowmi_updates_ui"
private const val KEY_BATTERY_PROMPT_DISMISSED = "battery_prompt_dismissed"

@Composable
fun UpdateScreen(
    state: UpdatesViewModel.State,
    snackbarHostState: SnackbarHostState,
    lastUpdated: Long,
    onClickCover: (UpdatesItem) -> Unit,
    onSelectAll: (Boolean) -> Unit,
    onInvertSelection: () -> Unit,
    onCalendarClicked: () -> Unit,
    onUpdateLibrary: suspend () -> Boolean,
    onDownloadChapter: (List<UpdatesItem>, ChapterDownloadAction) -> Unit,
    onMultiBookmarkClicked: (List<UpdatesItem>, bookmark: Boolean) -> Unit,
    onMultiMarkAsReadClicked: (List<UpdatesItem>, read: Boolean) -> Unit,
    onMultiDeleteClicked: (List<UpdatesItem>) -> Unit,
    onUpdateSelected: (UpdatesItem, Boolean, Boolean) -> Unit,
    onOpenChapter: (UpdatesItem) -> Unit,
    onFilterClicked: () -> Unit,
    hasActiveFilters: Boolean,
    onSelectHistorySegment: (() -> Unit)? = null,
    onSelectScope: (UpdateScope) -> Unit = {},
    onClearFailures: () -> Unit = {},
    onRetryFailure: (UpdateRunFailure) -> Unit = {},
    onOpenManga: (Long) -> Unit = {},
) {
    BackHandler(enabled = state.selectionMode) {
        onSelectAll(false)
    }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showFailuresSheet by remember { mutableStateOf(false) }

    val effectiveLastUpdated = maxOf(lastUpdated, state.lastUpdatedAt)
    val shouldShowBatteryPrompt = rememberBatteryPromptVisible(context)

    if (showFailuresSheet && state.updateRunState.failures.isNotEmpty()) {
        UpdatesFailuresSheet(
            failures = state.updateRunState.failures,
            onDismissRequest = { showFailuresSheet = false },
            onClearAll = {
                showFailuresSheet = false
                onClearFailures()
            },
            onRetryFailure = { failure ->
                showFailuresSheet = false
                onRetryFailure(failure)
            },
            onOpenManga = { mangaId ->
                showFailuresSheet = false
                onOpenManga(mangaId)
            },
        )
    }

    Scaffold(
        topBar = { scrollBehavior ->
            UpdatesAppBar(
                onCalendarClicked = onCalendarClicked,
                onUpdateLibrary = { scope.launch { onUpdateLibrary() } },
                onFilterClicked = onFilterClicked,
                hasFilters = hasActiveFilters,
                showRefreshAction = onSelectHistorySegment == null,
                onSelectHistorySegment = onSelectHistorySegment,
                actionModeCounter = state.selected.size,
                onSelectAll = { onSelectAll(true) },
                onInvertSelection = onInvertSelection,
                onCancelActionMode = { onSelectAll(false) },
                scrollBehavior = scrollBehavior,
            )
        },
        bottomBar = {
            UpdatesBottomBar(
                selected = state.selected,
                onDownloadChapter = onDownloadChapter,
                onMultiBookmarkClicked = onMultiBookmarkClicked,
                onMultiMarkAsReadClicked = onMultiMarkAsReadClicked,
                onMultiDeleteClicked = onMultiDeleteClicked,
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { contentPadding ->
        when {
            state.isLoading -> LoadingScreen(Modifier.padding(contentPadding))
            else -> {
                var isRefreshing by remember { mutableStateOf(false) }

                PullRefresh(
                    refreshing = isRefreshing,
                    onRefresh = {
                        scope.launch {
                            if (!onUpdateLibrary()) return@launch
                            // Fake refresh status but hide it after a second as it's a long running task
                            isRefreshing = true
                            delay(1.seconds)
                            isRefreshing = false
                        }
                    },
                    enabled = !state.selectionMode,
                    indicatorPadding = contentPadding,
                ) {
                    if (state.items.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .padding(contentPadding)
                                .fillMaxSize(),
                        ) {
                            AutoUpdaterControlBar(
                                selectedScope = state.selectedScope,
                                updateRunState = state.updateRunState,
                                lastUpdated = effectiveLastUpdated,
                                showBatteryPrompt = shouldShowBatteryPrompt.first,
                                onDismissBatteryPrompt = shouldShowBatteryPrompt.second,
                                onAllowBatteryExemption = { requestIgnoreBatteryOptimizations(context) },
                                onSelectScope = onSelectScope,
                                onCheckUpdates = { scope.launch { onUpdateLibrary() } },
                                onOpenFailures = { showFailuresSheet = true },
                            )
                            EmptyScreen(
                                stringRes = if (hasActiveFilters) {
                                    MR.strings.error_no_match
                                } else {
                                    MR.strings.information_no_recent
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        val uiModels = remember(state.items) { state.getUiModel() }
                        val listState = rememberLazyListState()
                        val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }
                        val dateJumpEntries = remember(uiModels) {
                            buildList {
                                uiModels.forEachIndexed { index, model ->
                                    if (model is UpdatesUiModel.Header) {
                                        // +2 for autoUpdaterControlBarItem and updatesDateJumpStripItem
                                        add(UpdatesDateJumpEntry(header = model, lazyListIndex = index + 2))
                                    }
                                }
                            }
                        }
                        val activeHeaderIndex by remember(dateJumpEntries, listState) {
                            derivedStateOf {
                                val firstVisible = listState.firstVisibleItemIndex
                                dateJumpEntries.indexOfLast { it.lazyListIndex <= firstVisible }.coerceAtLeast(0)
                            }
                        }

                        FastScrollLazyColumn(
                            state = listState,
                            contentPadding = contentPadding,
                        ) {
                            autoUpdaterControlBarItem(
                                selectedScope = state.selectedScope,
                                updateRunState = state.updateRunState,
                                lastUpdated = effectiveLastUpdated,
                                showBatteryPrompt = shouldShowBatteryPrompt.first,
                                onDismissBatteryPrompt = shouldShowBatteryPrompt.second,
                                onAllowBatteryExemption = { requestIgnoreBatteryOptimizations(context) },
                                onSelectScope = onSelectScope,
                                onCheckUpdates = { scope.launch { onUpdateLibrary() } },
                                onOpenFailures = { showFailuresSheet = true },
                            )

                            updatesDateJumpStripItem(
                                entries = dateJumpEntries,
                                activeIndex = activeHeaderIndex,
                                onJumpToDate = { targetIndex ->
                                    scope.launch {
                                        listState.animateScrollToItem(targetIndex)
                                    }
                                },
                            )

                            updatesUiItems(
                                uiModels = uiModels,
                                selectionMode = state.selectionMode,
                                expandedGroups = expandedGroups,
                                onUpdateSelected = onUpdateSelected,
                                onClickCover = onClickCover,
                                onClickUpdate = onOpenChapter,
                                onDownloadChapter = onDownloadChapter,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun UpdatesHistorySegmentedToggle(
    selectedHistory: Boolean,
    onSelectUpdates: () -> Unit,
    onSelectHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SegmentedTogglePill(
                label = androidStringResource(R.string.meowmi_updates_segment_updates),
                selected = !selectedHistory,
                onClick = onSelectUpdates,
            )
            SegmentedTogglePill(
                label = androidStringResource(R.string.meowmi_updates_segment_history),
                selected = selectedHistory,
                onClick = onSelectHistory,
            )
        }
    }
}

@Composable
private fun SegmentedTogglePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0f)
        },
        animationSpec = tween(durationMillis = 160),
        label = "segmentContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(durationMillis = 160),
        label = "segmentContent",
    )

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(28.dp))
            .background(containerColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun LazyListScope.autoUpdaterControlBarItem(
    selectedScope: UpdateScope,
    updateRunState: UpdateRunState,
    lastUpdated: Long,
    showBatteryPrompt: Boolean,
    onDismissBatteryPrompt: () -> Unit,
    onAllowBatteryExemption: () -> Unit,
    onSelectScope: (UpdateScope) -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenFailures: () -> Unit,
) {
    item(key = "meowmi-updates-control-bar") {
        AutoUpdaterControlBar(
            selectedScope = selectedScope,
            updateRunState = updateRunState,
            lastUpdated = lastUpdated,
            showBatteryPrompt = showBatteryPrompt,
            onDismissBatteryPrompt = onDismissBatteryPrompt,
            onAllowBatteryExemption = onAllowBatteryExemption,
            onSelectScope = onSelectScope,
            onCheckUpdates = onCheckUpdates,
            onOpenFailures = onOpenFailures,
            modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null),
        )
    }
}

@Composable
private fun AutoUpdaterControlBar(
    selectedScope: UpdateScope,
    updateRunState: UpdateRunState,
    lastUpdated: Long,
    showBatteryPrompt: Boolean,
    onDismissBatteryPrompt: () -> Unit,
    onAllowBatteryExemption: () -> Unit,
    onSelectScope: (UpdateScope) -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenFailures: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabularStyle = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UpdateScope.entries.forEach { scopeOption ->
                val isSelected = selectedScope == scopeOption
                val label = when (scopeOption) {
                    UpdateScope.READING -> androidStringResource(R.string.meowmi_updates_scope_reading)
                    UpdateScope.ALL_ACTIVE -> androidStringResource(R.string.meowmi_updates_scope_all_active)
                    UpdateScope.EVERYTHING -> androidStringResource(R.string.meowmi_updates_scope_everything)
                }
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    },
                    border = if (isSelected) {
                        null
                    } else {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(28.dp))
                        .clickable { onSelectScope(scopeOption) },
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                onClick = onCheckUpdates,
                enabled = !updateRunState.isRunning,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                if (updateRunState.isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = androidStringResource(
                        if (updateRunState.isRunning) {
                            R.string.meowmi_updates_checking
                        } else {
                            R.string.meowmi_updates_check_now
                        },
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Text(
                text = androidStringResource(
                    R.string.meowmi_updates_last_checked,
                    relativeTimeSpanString(lastUpdated),
                ),
                style = tabularStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        AnimatedVisibility(
            visible = updateRunState.isRunning,
            enter = fadeIn(tween(160)) + expandVertically(tween(240)),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(240)),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val progressText = if (updateRunState.total > 0) {
                        androidStringResource(
                            R.string.meowmi_updates_progress_line,
                            updateRunState.completed,
                            updateRunState.total,
                            updateRunState.newChaptersFound,
                        )
                    } else {
                        androidStringResource(
                            R.string.meowmi_updates_progress_indeterminate,
                            updateRunState.completed,
                            updateRunState.newChaptersFound,
                        )
                    }
                    Text(
                        text = progressText,
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (updateRunState.total > 0) {
                        val fraction = (updateRunState.completed.toFloat() / updateRunState.total.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            strokeCap = StrokeCap.Round,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            strokeCap = StrokeCap.Round,
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = updateRunState.failures.isNotEmpty(),
            enter = fadeIn(tween(160)) + expandVertically(tween(240)),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(240)),
        ) {
            val hasCloudflare = updateRunState.failures.any { it.isCloudflare }
            val badgeColor = if (hasCloudflare) {
                MeowmiHealthColors.warning()
            } else {
                MeowmiHealthColors.dead()
            }
            val containerColor = if (hasCloudflare) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
            } else {
                MaterialTheme.colorScheme.errorContainer
            }
            val contentColor = if (hasCloudflare) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onErrorContainer
            }

            Surface(
                shape = RoundedCornerShape(28.dp),
                color = containerColor,
                border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(28.dp))
                    .clickable(onClick = onOpenFailures),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(badgeColor),
                    )
                    Icon(
                        imageVector = if (hasCloudflare) {
                            MaterialSymbols.RoundedFilled.Warning
                        } else {
                            MaterialSymbols.Rounded.Error
                        },
                        contentDescription = null,
                        tint = badgeColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = androidStringResource(
                            R.string.meowmi_updates_failures_chip,
                            updateRunState.failures.size,
                        ),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = showBatteryPrompt,
            enter = fadeIn(tween(160)) + expandVertically(tween(240)),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(240)),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = androidStringResource(R.string.meowmi_updates_battery_prompt),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onAllowBatteryExemption,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = androidStringResource(R.string.meowmi_updates_battery_allow),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }
                    IconButton(
                        onClick = onDismissBatteryPrompt,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Close,
                            contentDescription = androidStringResource(R.string.meowmi_updates_failures_dismiss),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdatesFailuresSheet(
    failures: List<UpdateRunFailure>,
    onDismissRequest: () -> Unit,
    onClearAll: () -> Unit,
    onRetryFailure: (UpdateRunFailure) -> Unit,
    onOpenManga: (Long) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = androidStringResource(R.string.meowmi_updates_failures_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = onClearAll) {
                    Text(
                        text = androidStringResource(R.string.meowmi_updates_failures_dismiss),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(top = 4.dp),
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                items(
                    items = failures,
                    key = { "${it.mangaId}-${it.sourceId}-${it.reason.hashCode()}" },
                ) { failure ->
                    FailureRow(
                        failure = failure,
                        onRetry = { onRetryFailure(failure) },
                        onOpenManga = { onOpenManga(failure.mangaId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun FailureRow(
    failure: UpdateRunFailure,
    onRetry: () -> Unit,
    onOpenManga: () -> Unit,
) {
    val accentColor = if (failure.isCloudflare) {
        MeowmiHealthColors.warning()
    } else {
        MeowmiHealthColors.dead()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenManga)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(accentColor),
            )
            Text(
                text = failure.mangaTitle,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (failure.isCloudflare) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = androidStringResource(R.string.meowmi_updates_failures_cloudflare_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }

        Text(
            text = "${failure.sourceName} · ${failure.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = onRetry,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(
                    imageVector = if (failure.isCloudflare) {
                        MaterialSymbols.Rounded.Public
                    } else {
                        MaterialSymbols.Rounded.Refresh
                    },
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = androidStringResource(
                        if (failure.isCloudflare) {
                            R.string.meowmi_updates_failures_open_webview
                        } else {
                            R.string.meowmi_updates_failures_retry
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }

            TextButton(
                onClick = onOpenManga,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(
                    imageVector = MaterialSymbols.AutoMirroredRounded.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = androidStringResource(R.string.meowmi_updates_failures_open_manga),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun rememberBatteryPromptVisible(context: Context): Pair<Boolean, () -> Unit> {
    val prefs = remember(context) { context.getSharedPreferences(PREFS_UPDATES_UI, Context.MODE_PRIVATE) }
    var dismissed by remember(prefs) { mutableStateOf(prefs.getBoolean(KEY_BATTERY_PROMPT_DISMISSED, false)) }
    var isIgnoring by remember(context) { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoring = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val onDismiss: () -> Unit = {
        dismissed = true
        prefs.edit { putBoolean(KEY_BATTERY_PROMPT_DISMISSED, true) }
    }

    return (!dismissed && !isIgnoring) to onDismiss
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestIgnoreBatteryOptimizations(context: Context) {
    val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = "package:${context.packageName}".toUri()
    }
    try {
        context.startActivity(directIntent)
    } catch (_: Exception) {
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
            // Device exposes no battery optimization settings activity.
        }
    }
}

@Composable
private fun UpdatesAppBar(
    onCalendarClicked: () -> Unit,
    onUpdateLibrary: () -> Unit,
    onFilterClicked: () -> Unit,
    hasFilters: Boolean,
    showRefreshAction: Boolean,
    onSelectHistorySegment: (() -> Unit)?,
    // For action mode
    actionModeCounter: Int,
    onSelectAll: () -> Unit,
    onInvertSelection: () -> Unit,
    onCancelActionMode: () -> Unit,
    scrollBehavior: TopAppBarScrollBehavior,
    modifier: Modifier = Modifier,
) {
    val isActionMode = actionModeCounter > 0
    AppBar(
        modifier = modifier,
        titleContent = {
            when {
                isActionMode -> AppBarTitle(actionModeCounter.toString())
                onSelectHistorySegment != null -> UpdatesHistorySegmentedToggle(
                    selectedHistory = false,
                    onSelectUpdates = {},
                    onSelectHistory = onSelectHistorySegment,
                )
                else -> AppBarTitle(stringResource(MR.strings.label_recent_updates))
            }
        },
        actions = {
            if (isActionMode) {
                AppBarActions(
                    listOf(
                        AppBar.Action(
                            title = stringResource(MR.strings.action_select_all),
                            icon = MaterialSymbols.Rounded.SelectAll,
                            onClick = onSelectAll,
                        ),
                        AppBar.Action(
                            title = stringResource(MR.strings.action_select_inverse),
                            icon = MaterialSymbols.Rounded.FlipToBack,
                            onClick = onInvertSelection,
                        ),
                    ),
                )
            } else {
                AppBarActions(
                    buildList {
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_filter),
                                icon = MaterialSymbols.Rounded.FilterList,
                                iconTint = if (hasFilters) {
                                    MaterialTheme.colorScheme.active
                                } else {
                                    LocalContentColor.current
                                },
                                onClick = onFilterClicked,
                            ),
                        )
                        add(
                            AppBar.Action(
                                title = stringResource(MR.strings.action_view_upcoming),
                                icon = MaterialSymbols.Rounded.CalendarMonth,
                                onClick = onCalendarClicked,
                            ),
                        )
                        if (showRefreshAction) {
                            add(
                                AppBar.Action(
                                    title = stringResource(MR.strings.action_update_library),
                                    icon = MaterialSymbols.Rounded.Refresh,
                                    onClick = onUpdateLibrary,
                                ),
                            )
                        }
                    },
                )
            }
        },
        isActionMode = isActionMode,
        onCancelActionMode = onCancelActionMode,
        scrollBehavior = scrollBehavior,
    )
}

@Composable
private fun UpdatesBottomBar(
    selected: List<UpdatesItem>,
    onDownloadChapter: (List<UpdatesItem>, ChapterDownloadAction) -> Unit,
    onMultiBookmarkClicked: (List<UpdatesItem>, bookmark: Boolean) -> Unit,
    onMultiMarkAsReadClicked: (List<UpdatesItem>, read: Boolean) -> Unit,
    onMultiDeleteClicked: (List<UpdatesItem>) -> Unit,
) {
    MangaBottomActionMenu(
        visible = selected.isNotEmpty(),
        modifier = Modifier.fillMaxWidth(),
        onBookmarkClicked = {
            onMultiBookmarkClicked.invoke(selected, true)
        }.takeIf { selected.fastAny { !it.update.bookmark } },
        onRemoveBookmarkClicked = {
            onMultiBookmarkClicked.invoke(selected, false)
        }.takeIf { selected.fastAll { it.update.bookmark } },
        onMarkAsReadClicked = {
            onMultiMarkAsReadClicked(selected, true)
        }.takeIf { selected.fastAny { !it.update.read } },
        onMarkAsUnreadClicked = {
            onMultiMarkAsReadClicked(selected, false)
        }.takeIf { selected.fastAny { it.update.read || it.update.lastPageRead > 0 } },
        onDownloadClicked = {
            onDownloadChapter(selected, ChapterDownloadAction.START)
        }.takeIf {
            selected.fastAny { it.downloadStateProvider() != Download.State.DOWNLOADED }
        },
        onDeleteClicked = {
            onMultiDeleteClicked(selected)
        }.takeIf { selected.fastAny { it.downloadStateProvider() == Download.State.DOWNLOADED } },
    )
}

sealed interface UpdatesUiModel {
    data class Header(
        val date: LocalDate,
        val itemCount: Int,
    ) : UpdatesUiModel

    data class MangaGroup(
        val date: LocalDate,
        val mangaId: Long,
        val mangaTitle: String,
        val coverData: MangaCover,
        val items: List<UpdatesItem>,
    ) : UpdatesUiModel
}
