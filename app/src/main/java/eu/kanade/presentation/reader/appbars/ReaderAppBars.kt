package eu.kanade.presentation.reader.appbars

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.reader.components.ChapterNavigator
import eu.kanade.presentation.reader.components.ChapterNavigatorType
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import tachiyomi.presentation.core.components.material.MeowmiSliderThumb
import tachiyomi.presentation.core.components.material.MeowmiSliderTrack
import tachiyomi.presentation.core.components.material.meowmiSliderColors
import tachiyomi.presentation.core.components.material.padding
import kotlin.math.roundToInt

private val readerBarsSlideAnimationSpec = tween<IntOffset>(200)
private val readerBarsFadeAnimationSpec = tween<Float>(150)

@Composable
fun ReaderAppBars(
    visible: Boolean,

    mangaTitle: String?,
    chapterTitle: String?,
    navigateUp: () -> Unit,
    onClickTopAppBar: () -> Unit,
    bookmarked: Boolean,
    onToggleBookmarked: () -> Unit,
    onOpenInWebView: (() -> Unit)?,
    onOpenInBrowser: (() -> Unit)?,
    onShare: (() -> Unit)?,

    chapterNavigatorType: ChapterNavigatorType,
    verticalNavigatorHeight: Float,
    onNextChapter: () -> Unit,
    enabledNext: Boolean,
    onPreviousChapter: () -> Unit,
    enabledPrevious: Boolean,
    currentPage: Int,
    totalPages: Int,
    onPageIndexChange: (Int) -> Unit,
    onPageIndexChangeFinished: () -> Unit,

    readingMode: ReadingMode,
    onClickReadingMode: () -> Unit,
    orientation: ReaderOrientation,
    onClickOrientation: () -> Unit,
    cropEnabled: Boolean,
    onClickCropBorder: () -> Unit,
    onClickSettings: () -> Unit,

    sourceName: String = "",
    panelCount: Int = 0,
    isAutoScrollActive: Boolean = false,
    onClickSnapshotPanel: (() -> Unit)? = null,
    onClickOpenChapterDrawer: (() -> Unit)? = null,
    onClickToggleAutoScroll: (() -> Unit)? = null,
    onClickOpenPanels: (() -> Unit)? = null,
    onClickOpenQuickControls: (() -> Unit)? = null,
    onClickOpenPages: (() -> Unit)? = null,
) {
    val baseBackground = MaterialTheme.colorScheme.background
    val backgroundColor = baseBackground.copy(
        alpha = when {
            baseBackground.luminance() >= 0.5f -> 0.92f
            baseBackground == Color.Black -> 0.90f
            else -> 0.88f
        },
    )
    val hairlineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val useEditorialBottom = onClickOpenPages != null ||
        onClickToggleAutoScroll != null ||
        onClickOpenPanels != null ||
        onClickOpenQuickControls != null

    Column(modifier = Modifier.fillMaxHeight()) {
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(readerBarsSlideAnimationSpec) { -it } + fadeIn(readerBarsFadeAnimationSpec),
            exit = slideOutVertically(readerBarsSlideAnimationSpec) { -it } + fadeOut(readerBarsFadeAnimationSpec),
        ) {
            ReaderTopBar(
                modifier = Modifier
                    .background(backgroundColor)
                    .clickable(onClick = onClickTopAppBar),
                mangaTitle = mangaTitle,
                chapterTitle = chapterTitle,
                navigateUp = navigateUp,
                bookmarked = bookmarked,
                onToggleBookmarked = onToggleBookmarked,
                onOpenInWebView = onOpenInWebView,
                onOpenInBrowser = onOpenInBrowser,
                onShare = onShare,
                sourceName = sourceName,
                onClickSnapshotPanel = onClickSnapshotPanel,
                onClickOpenChapterDrawer = onClickOpenChapterDrawer,
            )
        }

        if (!chapterNavigatorType.isHorizontal()) {
            val sliderOnLeft = chapterNavigatorType == ChapterNavigatorType.VERTICAL_LEFT
            CompositionLocalProvider(
                LocalLayoutDirection provides if (sliderOnLeft) LayoutDirection.Ltr else LayoutDirection.Rtl,
            ) {
                Row(modifier = Modifier.weight(1f)) {
                    AnimatedVisibility(
                        visible = visible,
                        enter = slideInHorizontally(readerBarsSlideAnimationSpec) { if (sliderOnLeft) -it else it } +
                            fadeIn(readerBarsFadeAnimationSpec),
                        exit = slideOutHorizontally(readerBarsSlideAnimationSpec) { if (sliderOnLeft) -it else it } +
                            fadeOut(readerBarsFadeAnimationSpec),
                    ) {
                        Row {
                            Spacer(modifier = Modifier.width(MaterialTheme.padding.small))
                            Box(
                                modifier = Modifier.fillMaxHeight(),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                ChapterNavigator(
                                    modifier = Modifier.fillMaxHeight(verticalNavigatorHeight),
                                    type = chapterNavigatorType,
                                    onNextChapter = onNextChapter,
                                    enabledNext = enabledNext,
                                    onPreviousChapter = onPreviousChapter,
                                    enabledPrevious = enabledPrevious,
                                    currentPage = currentPage,
                                    totalPages = totalPages,
                                    onPageIndexChange = onPageIndexChange,
                                    onPageIndexChangeFinished = onPageIndexChangeFinished,
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }

        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(readerBarsSlideAnimationSpec) { it } + fadeIn(readerBarsFadeAnimationSpec),
            exit = slideOutVertically(readerBarsSlideAnimationSpec) { it } + fadeOut(readerBarsFadeAnimationSpec),
        ) {
            if (useEditorialBottom) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(backgroundColor)
                        .pointerInput(Unit) {}
                        .windowInsetsPadding(WindowInsets.navigationBars),
                ) {
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = hairlineColor,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (chapterNavigatorType.isHorizontal()) {
                            EditorialScrubberRow(
                                isRtl = chapterNavigatorType == ChapterNavigatorType.HORIZONTAL_RTL,
                                currentPage = currentPage,
                                totalPages = totalPages,
                                onPageIndexChange = onPageIndexChange,
                                onPageIndexChangeFinished = onPageIndexChangeFinished,
                            )
                        }
                        ReaderBottomBar(
                            modifier = Modifier.fillMaxWidth(),
                            readingMode = readingMode,
                            onClickReadingMode = onClickReadingMode,
                            orientation = orientation,
                            onClickOrientation = onClickOrientation,
                            cropEnabled = cropEnabled,
                            onClickCropBorder = onClickCropBorder,
                            onClickSettings = onClickSettings,
                            panelCount = panelCount,
                            isAutoScrollActive = isAutoScrollActive,
                            onClickToggleAutoScroll = onClickToggleAutoScroll,
                            onClickOpenPanels = onClickOpenPanels,
                            onClickOpenQuickControls = onClickOpenQuickControls,
                            onClickOpenPages = onClickOpenPages,
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
                    if (chapterNavigatorType.isHorizontal()) {
                        ChapterNavigator(
                            type = chapterNavigatorType,
                            onNextChapter = onNextChapter,
                            enabledNext = enabledNext,
                            onPreviousChapter = onPreviousChapter,
                            enabledPrevious = enabledPrevious,
                            currentPage = currentPage,
                            totalPages = totalPages,
                            onPageIndexChange = onPageIndexChange,
                            onPageIndexChangeFinished = onPageIndexChangeFinished,
                        )
                    }
                    ReaderBottomBar(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(backgroundColor)
                            .padding(horizontal = MaterialTheme.padding.small)
                            .windowInsetsPadding(WindowInsets.navigationBars),
                        readingMode = readingMode,
                        onClickReadingMode = onClickReadingMode,
                        orientation = orientation,
                        onClickOrientation = onClickOrientation,
                        cropEnabled = cropEnabled,
                        onClickCropBorder = onClickCropBorder,
                        onClickSettings = onClickSettings,
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorialScrubberRow(
    isRtl: Boolean,
    currentPage: Int,
    totalPages: Int,
    onPageIndexChange: (Int) -> Unit,
    onPageIndexChangeFinished: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val safeTotal = totalPages.coerceAtLeast(1)
    val safeCurrent = currentPage.coerceIn(1, safeTotal)
    val pageStyle = MaterialTheme.typography.labelMedium.copy(
        fontFeatureSettings = "tnum",
        fontWeight = FontWeight.SemiBold,
    )
    val layoutDirection = if (isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr

    if (totalPages <= 1) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = safeCurrent.toString(),
                style = pageStyle,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = totalPages.coerceAtLeast(0).toString(),
                style = pageStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val state = key(totalPages) {
        rememberSliderState(
            value = safeCurrent.toFloat(),
            steps = totalPages - 2,
            trackRange = 1f..totalPages.toFloat(),
        )
    }.also {
        it.value = safeCurrent.toFloat()
    }

    val sliderColors = meowmiSliderColors()
    val interactionSource = remember { MutableInteractionSource() }
    val sliderDragged by interactionSource.collectIsDraggedAsState()
    LaunchedEffect(safeCurrent) {
        if (sliderDragged) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(contentAlignment = Alignment.CenterEnd) {
                Text(
                    text = safeCurrent.toString(),
                    style = pageStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = totalPages.toString(),
                    style = pageStyle,
                    color = Color.Transparent,
                )
            }

            Slider(
                state = state,
                modifier = Modifier.weight(1f),
                onValueChange = { onPageIndexChange((it.roundToInt() - 1).coerceIn(0, totalPages - 1)) },
                onValueChangeFinished = onPageIndexChangeFinished,
                interactionSource = interactionSource,
                colors = sliderColors,
                thumb = { MeowmiSliderThumb(interactionSource = interactionSource, colors = sliderColors) },
                track = { MeowmiSliderTrack(sliderState = it, colors = sliderColors) },
            )

            Text(
                text = totalPages.toString(),
                style = pageStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
