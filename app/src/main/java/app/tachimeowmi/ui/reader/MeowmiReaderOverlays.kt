package app.tachimeowmi.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tachimeowmi.ui.bookmarks.ChapterNoteButton
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.DropdownMenu
import eu.kanade.presentation.components.MeowmiRowDivider
import eu.kanade.presentation.components.RadioMenuItem
import eu.kanade.presentation.components.meowmiFilterChipColors
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Bookmark
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Image
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import mihon.icons.materialsymbols.rounded.Schedule
import mihon.icons.materialsymbols.rounded.Settings
import mihon.icons.materialsymbols.roundedfilled.Bookmark
import mihon.icons.materialsymbols.roundedfilled.Pause
import mihon.icons.materialsymbols.roundedfilled.PlayArrow
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Slider
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.foundation.Image as ComposeImage
import tachiyomi.presentation.core.i18n.stringResource as mokoStringResource

@Composable
private fun SleepTimerMenu(minutes: Int, remaining: Int, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val title = mokoStringResource(MR.strings.meowmi_reader_tools_sleep)
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(48.dp)) {
            if (remaining == 0) {
                Icon(MaterialSymbols.Rounded.Schedule, contentDescription = title, modifier = Modifier.size(20.dp))
            } else {
                val description = mokoStringResource(MR.strings.meowmi_reader_tools_timer_set, remaining)
                Text(
                    text = mokoStringResource(MR.strings.meowmi_reader_tools_minutes, remaining),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clearAndSetSemantics { contentDescription = description },
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            MeowmiReaderTools.sleepMinutes.forEach { value ->
                RadioMenuItem(
                    text = {
                        Text(
                            if (value == 0) {
                                mokoStringResource(MR.strings.off)
                            } else {
                                mokoStringResource(MR.strings.meowmi_reader_tools_minutes, value)
                            },
                        )
                    },
                    isChecked = minutes == value,
                    onClick = {
                        expanded = false
                        onSelect(value)
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MeowmiPagePicker(
    pages: List<ReaderPage>,
    currentIndex: Int,
    returnIndex: Int?,
    onJump: (Int, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = currentIndex.coerceIn(pages.indices))
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = mokoStringResource(MR.strings.meowmi_reader_tools_pages),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (returnIndex != null && returnIndex in pages.indices) {
                    TextButton(
                        onClick = { onJump(returnIndex, true) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = mokoStringResource(MR.strings.meowmi_reader_tools_return, returnIndex + 1),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(
                        MaterialSymbols.Rounded.Close,
                        contentDescription = stringResource(R.string.meowmi_reader_close),
                    )
                }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(76.dp),
                state = grid,
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(count = pages.size) { index ->
                    PagePreview(pages[index], index + 1, index == currentIndex) { onJump(index, false) }
                }
            }
        }
    }
}

@Composable
private fun PagePreview(page: ReaderPage, number: Int, active: Boolean, onClick: () -> Unit) {
    val status by page.statusFlow.collectAsState()
    val bitmap by produceState<ImageBitmap?>(null, page, status) {
        value = if (status == Page.State.Ready) page.localPreview()?.asImageBitmap() else null
    }
    val colors = MaterialTheme.colorScheme
    val label = mokoStringResource(MR.strings.meowmi_reader_tools_page, number)
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (active) colors.primaryContainer else colors.surfaceContainer,
        border = if (active) BorderStroke(2.dp, colors.primary) else null,
        modifier = Modifier.semantics {
            selected = active
            contentDescription = label
        },
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier.fillMaxWidth().height(96.dp).background(colors.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                val image = bitmap
                if (image != null) {
                    ComposeImage(
                        bitmap = image,
                        contentDescription = null,
                        alignment = Alignment.TopCenter,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(MaterialSymbols.Rounded.Image, contentDescription = null, tint = colors.onSurfaceVariant)
                }
            }
            Text(
                text = number.toString(),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = if (active) colors.onPrimaryContainer else colors.onSurface,
                modifier = Modifier.padding(vertical = 4.dp).clearAndSetSemantics {},
                maxLines = 1,
            )
        }
    }
}

@Composable
fun MeowmiAutoScrollBar(
    isPaused: Boolean,
    speedMultiplier: Float,
    sleepMinutes: Int,
    sleepRemaining: Int,
    onSleepChange: (Int) -> Unit,
    onTogglePause: () -> Unit,
    onSpeedChange: (Float) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clampedSpeed = speedMultiplier.coerceIn(0.5f, 4.0f)

    Surface(
        modifier = modifier
            .padding(horizontal = 14.dp)
            .widthIn(max = 392.dp)
            .fillMaxWidth(),
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Surface(
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                color = if (!isPaused) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                onClick = onTogglePause,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isPaused) {
                            MaterialSymbols.RoundedFilled.PlayArrow
                        } else {
                            MaterialSymbols.RoundedFilled.Pause
                        },
                        contentDescription = stringResource(
                            if (isPaused) {
                                R.string.meowmi_reader_auto_scroll_play
                            } else {
                                R.string.meowmi_reader_auto_scroll_pause
                            },
                        ),
                        tint = if (!isPaused) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Half-step speeds from 0.5x to 4.0x map onto whole slider positions 1..8
            Slider(
                value = (clampedSpeed * 2f).roundToInt(),
                onValueChange = { onSpeedChange((it / 2f).coerceIn(0.5f, 4.0f)) },
                valueRange = 1..8,
                modifier = Modifier.weight(1f),
            )

            Text(
                text = String.format(Locale.US, "%.1fx", clampedSpeed),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFeatureSettings = "tnum",
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier.widthIn(min = 34.dp),
            )

            SleepTimerMenu(sleepMinutes, sleepRemaining, onSleepChange)

            IconButton(
                onClick = onClose,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Close,
                    contentDescription = stringResource(R.string.meowmi_reader_auto_scroll_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
fun MeowmiChapterDrawer(
    visible: Boolean,
    chapters: List<ReaderChapter>,
    currentChapterId: Long?,
    onSelectChapter: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val listState = rememberLazyListState()

    LaunchedEffect(visible, currentChapterId, chapters.size) {
        if (visible && currentChapterId != null) {
            val activeIndex = chapters.indexOfFirst { it.chapter.id == currentChapterId }
            if (activeIndex >= 0) {
                listState.scrollToItem((activeIndex - 3).coerceAtLeast(0))
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(animationSpec = tween(200)),
            exit = fadeOut(animationSpec = tween(180)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.52f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
        }

        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(animationSpec = tween(220)) { it } +
                fadeIn(animationSpec = tween(180)),
            exit = slideOutHorizontally(animationSpec = tween(200)) { it } +
                fadeOut(animationSpec = tween(160)),
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .widthIn(max = 300.dp)
                    .fillMaxHeight(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 12.dp,
            ) {
                Row(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(WindowInsets.systemBars),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.meowmi_reader_chapters),
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = chapters.size.toString(),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFeatureSettings = "tnum",
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 4.dp),
                            )
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = MaterialSymbols.Rounded.Close,
                                    contentDescription = stringResource(R.string.meowmi_reader_close),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }

                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                        )

                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(
                                items = chapters,
                                key = { it.chapter.id },
                            ) { readerChapter ->
                                val chapter = readerChapter.chapter
                                val isCurrent = chapter.id == currentChapterId
                                val titleColor = when {
                                    isCurrent -> MaterialTheme.colorScheme.onPrimaryContainer
                                    chapter.read -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                val subtitleColor = when {
                                    isCurrent -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                        alpha = if (chapter.read) 0.55f else 0.85f,
                                    )
                                }

                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isCurrent) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        Color.Transparent
                                    },
                                    onClick = { onSelectChapter(chapter.id) },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (isCurrent) {
                                            Box(
                                                modifier = Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.primary),
                                            )
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = chapter.name,
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontFeatureSettings = "tnum",
                                                    fontWeight = if (isCurrent) {
                                                        FontWeight.SemiBold
                                                    } else {
                                                        FontWeight.Normal
                                                    },
                                                ),
                                                color = titleColor,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            val scanlator = chapter.scanlator
                                            if (!scanlator.isNullOrBlank()) {
                                                Text(
                                                    text = scanlator,
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        fontFeatureSettings = "tnum",
                                                    ),
                                                    color = subtitleColor,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        if (chapter.bookmark) {
                                            Icon(
                                                imageVector = MaterialSymbols.RoundedFilled.Bookmark,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReaderBoundaryButton(
    skip: BoundarySkip?,
    origin: ReaderPosition?,
    onJump: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = when {
        origin != null -> mokoStringResource(MR.strings.meowmi_vision_return, origin.page + 1)
        skip == null -> return
        skip.recap -> mokoStringResource(MR.strings.meowmi_vision_recap)
        else -> mokoStringResource(MR.strings.meowmi_vision_repeat)
    }
    FilledTonalButton(onClick = onJump, modifier = modifier.heightIn(min = 48.dp)) {
        Text(label)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun MeowmiQuickControlsSheet(
    brightnessValue: Int,
    onBrightnessChange: (Int) -> Unit,
    nightPaperTint: Int,
    onNightPaperTintChange: (Int) -> Unit,
    readingMode: ReadingMode,
    onSelectReadingMode: (ReadingMode) -> Unit,
    dualPageSplit: Boolean,
    onDualPageSplitChange: (Boolean) -> Unit,
    drawUnderCutout: Boolean,
    showCutoutToggle: Boolean,
    onDrawUnderCutoutChange: (Boolean) -> Unit,
    navigationMode: Int,
    onNavigationModeChange: (Int) -> Unit,
    manga: Manga?,
    chapter: Chapter?,
    incognito: Boolean,
    page: ReaderPage?,
    vision: ReaderVision,
    webtoon: Boolean,
    rtl: Boolean,
    onOpenAdvancedSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clampedBrightness = brightnessValue.coerceIn(-75, 100)
    val clampedTint = nightPaperTint.coerceIn(0, 55)
    var tool by remember(page) { mutableStateOf<VisionTool?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.meowmi_reader_quick_controls),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Close,
                        contentDescription = stringResource(R.string.meowmi_reader_close),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column {
                Row(Modifier.fillMaxWidth()) {
                    VisionTool.entries.forEach { entry ->
                        TextButton(
                            onClick = { tool = entry },
                            enabled = page != null,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            val label = when (entry) {
                                VisionTool.Guided -> MR.strings.meowmi_vision_guided
                                VisionTool.Lens -> MR.strings.meowmi_vision_lens
                            }
                            Text(mokoStringResource(label))
                        }
                    }
                }
                MeowmiRowDivider()
                ChapterNoteButton(
                    mangaId = manga?.id ?: -1L,
                    chapterId = chapter?.id ?: -1L,
                    sourceId = manga?.source ?: 0L,
                    mangaUrl = manga?.url.orEmpty(),
                    chapterUrl = chapter?.url.orEmpty(),
                    enabled = !incognito && manga != null && chapter?.mangaId == manga.id,
                )
                if (webtoon) {
                    MeowmiRowDivider()
                    QuickToggleRow(
                        label = mokoStringResource(MR.strings.meowmi_vision_adaptive),
                        checked = vision.adaptive,
                        onCheckedChange = { vision.adaptive = it },
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QuickControlsLabel(text = stringResource(R.string.meowmi_reader_reading_mode))
                val modes = listOf(
                    ReadingMode.LEFT_TO_RIGHT to R.string.meowmi_reader_mode_ltr,
                    ReadingMode.RIGHT_TO_LEFT to R.string.meowmi_reader_mode_rtl,
                    ReadingMode.WEBTOON to R.string.meowmi_reader_mode_webtoon,
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        modes.forEach { (mode, labelRes) ->
                            val selected = mode == readingMode ||
                                (mode == ReadingMode.WEBTOON && readingMode == ReadingMode.CONTINUOUS_VERTICAL)
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 40.dp),
                                shape = RoundedCornerShape(9.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    Color.Transparent
                                },
                                onClick = { onSelectReadingMode(mode) },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = stringResource(labelRes),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Column {
                QuickControlsLabel(text = stringResource(R.string.meowmi_reader_tap_zones))
                val presets = listOf(
                    0 to R.string.meowmi_reader_tap_default,
                    1 to R.string.meowmi_reader_tap_l_shaped,
                    2 to R.string.meowmi_reader_tap_kindle,
                    3 to R.string.meowmi_reader_tap_edge,
                    4 to R.string.meowmi_reader_tap_right_left,
                    5 to R.string.meowmi_reader_tap_off,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    presets.forEach { (zoneIndex, labelRes) ->
                        FilterChip(
                            selected = navigationMode == zoneIndex,
                            onClick = { onNavigationModeChange(zoneIndex) },
                            label = {
                                Text(
                                    text = stringResource(labelRes),
                                    maxLines = 1,
                                )
                            },
                            colors = meowmiFilterChipColors(),
                        )
                    }
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    QuickSliderRow(
                        label = stringResource(R.string.meowmi_reader_brightness),
                        valueText = if (clampedBrightness == 0) {
                            stringResource(R.string.meowmi_reader_brightness_auto)
                        } else {
                            stringResource(R.string.meowmi_reader_brightness_percent, clampedBrightness)
                        },
                        value = clampedBrightness,
                        valueRange = -75..100,
                        onValueChange = { onBrightnessChange(it.coerceIn(-75, 100)) },
                    )
                    MeowmiRowDivider()
                    QuickSliderRow(
                        label = stringResource(R.string.meowmi_reader_night_paper_tint),
                        valueText = stringResource(R.string.meowmi_reader_percent, clampedTint),
                        value = clampedTint,
                        valueRange = 0..55,
                        onValueChange = { onNightPaperTintChange(it.coerceIn(0, 55)) },
                    )
                    MeowmiRowDivider()
                    QuickToggleRow(
                        label = stringResource(R.string.meowmi_reader_double_page_spread),
                        checked = dualPageSplit,
                        onCheckedChange = onDualPageSplitChange,
                    )
                    if (showCutoutToggle) {
                        MeowmiRowDivider()
                        QuickToggleRow(
                            label = stringResource(R.string.meowmi_reader_draw_under_cutout),
                            checked = drawUnderCutout,
                            onCheckedChange = onDrawUnderCutoutChange,
                        )
                    }
                    MeowmiRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenAdvancedSettings)
                            .heightIn(min = 52.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Settings,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = stringResource(R.string.meowmi_reader_advanced_settings),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = MaterialSymbols.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
    val selected = tool
    if (page != null && selected != null) {
        ReaderVisionSheet(page, selected, rtl, onDismiss = { tool = null })
    }
}

@Composable
private fun QuickControlsLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 4.dp),
    )
}

@Composable
private fun QuickSliderRow(
    label: String,
    valueText: String,
    value: Int,
    valueRange: IntProgression,
    onValueChange: (Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        // Continuous: no stops, so the track stays one clean line
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = 0,
        )
    }
}

@Composable
private fun QuickToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = null,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeowmiPanelBookmarksSheet(
    bookmarks: List<app.tachimeowmi.data.PanelBookmarkRecord>,
    onSaveCurrent: () -> Unit,
    onSelectBookmark: (app.tachimeowmi.data.PanelBookmarkRecord) -> Unit,
    onDeleteBookmark: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_reader_panel_bookmarks),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primary,
                    onClick = onSaveCurrent,
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_reader_save_panel),
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = MaterialTheme.colorScheme.onPrimary,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
            }

            if (bookmarks.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Bookmark,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(32.dp),
                    )
                    Text(
                        text = stringResource(R.string.meowmi_reader_panel_bookmarks_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(
                        items = bookmarks,
                        key = { it.bookmarkId },
                    ) { record ->
                        PanelBookmarkCard(
                            record = record,
                            onSelect = { onSelectBookmark(record) },
                            onDelete = { onDeleteBookmark(record.bookmarkId) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelBookmarkCard(
    record: app.tachimeowmi.data.PanelBookmarkRecord,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    val snapshotFile = remember(record.snapshotPath) {
        record.snapshotPath?.takeIf { it.isNotBlank() }?.let(::File)
    }
    var imageFailed by remember(record.snapshotPath) { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        onClick = onSelect,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(92.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.size(28.dp),
                )
                if (snapshotFile != null && !imageFailed) {
                    AsyncImage(
                        model = snapshotFile,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        onError = { imageFailed = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val chapterLabel = record.chapterTitle?.takeIf { it.isNotBlank() }
                Text(
                    text = if (chapterLabel != null) {
                        stringResource(R.string.meowmi_reader_panel_meta, chapterLabel, record.pageIndex + 1)
                    } else {
                        stringResource(R.string.meowmi_reader_panel_meta_fallback, record.pageIndex + 1)
                    },
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum",
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Delete,
                        contentDescription = stringResource(R.string.meowmi_reader_delete_panel),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}
