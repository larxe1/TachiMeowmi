package app.tachimeowmi.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import app.tachimeowmi.data.MangaReviewScores
import app.tachimeowmi.data.MeowmiReviewScoreFetcher
import app.tachimeowmi.data.ShelfKind
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.authenticate
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.isAuthenticationSupported
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowBack
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.CheckBoxOutlineBlank
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Favorite
import mihon.icons.materialsymbols.rounded.Folder
import mihon.icons.materialsymbols.rounded.Security
import mihon.icons.materialsymbols.roundedfilled.CheckBox
import mihon.icons.materialsymbols.roundedfilled.PlayArrow
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.MeowmiSeal
import java.text.DateFormat
import java.text.DecimalFormat
import java.util.Date
import tachiyomi.domain.manga.model.MangaCover as MangaCoverModel
import tachiyomi.presentation.core.i18n.stringResource as mokoStringResource

object MeowmiVaultNavigator {
    val openVaultRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    fun requestOpenVault() {
        openVaultRequests.tryEmit(Unit)
    }
}

@Immutable
data class ContinueReadingItem(
    val mangaId: Long,
    val chapterId: Long,
    val title: String,
    val chapterNumber: Double,
    val progressPercent: Int,
    val isDownloaded: Boolean,
    val coverData: MangaCoverModel,
)

@Immutable
data class ShelfFilterItem(
    val categoryId: Long,
    val name: String,
    val shelfKind: ShelfKind,
    val count: Int,
    val pageIndex: Int,
    /** True for a category the Vault hides. Such a category is only listed while the Vault is unlocked. */
    val isVault: Boolean = false,
)

@Immutable
data class VaultCategoryItem(
    val categoryId: Long,
    val name: String,
    val isHiddenVault: Boolean,
    val count: Int,
)

@Immutable
data class QuickPreviewData(
    val mangaId: Long,
    val title: String,
    val coverData: MangaCoverModel,
    val status: Long,
    val author: String?,
    val synopsis: String?,
    val latestChapterNumber: Double?,
    val latestUploadEpochMs: Long?,
    val totalChapters: Long,
    val unreadCount: Long,
    val reviewScores: MangaReviewScores? = null,
    val isLoadingScores: Boolean = false,
)

private const val HOVER_PREVIEW_DELAY_MS = 280L

private val ChapterNumberFormat = DecimalFormat("0.##")

@Composable
fun MeowmiSmartHomeHeader(
    continueReading: List<ContinueReadingItem>,
    statusShelves: List<ShelfFilterItem>,
    customCollections: List<ShelfFilterItem>,
    activeCategoryId: Long?,
    onClickContinueManga: (Long) -> Unit,
    onClickResumeChapter: (ContinueReadingItem) -> Unit,
    onSelectCategoryPage: (Int) -> Unit,
    hasSampleManga: Boolean = false,
    onClearSamples: () -> Unit = {},
    enableHoverPreview: Boolean = false,
    onHoverPreview: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (hasSampleManga) {
            MeowmiSamplePreviewBanner(
                onClearSamples = onClearSamples,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        if (continueReading.isNotEmpty()) {
            MeowmiContinueReadingStrip(
                items = continueReading,
                onClickManga = onClickContinueManga,
                onClickResume = onClickResumeChapter,
                enableHoverPreview = enableHoverPreview,
                onHoverPreview = onHoverPreview,
            )
        }

        if (statusShelves.isNotEmpty()) {
            MeowmiFilterPillSection(
                label = stringResource(R.string.meowmi_home_shelves),
                items = statusShelves,
                activeCategoryId = activeCategoryId,
                onSelectPage = onSelectCategoryPage,
            )
        }

        if (customCollections.isNotEmpty()) {
            MeowmiFilterPillSection(
                label = stringResource(R.string.meowmi_home_collections),
                items = customCollections,
                activeCategoryId = activeCategoryId,
                onSelectPage = onSelectCategoryPage,
            )
        }
    }
}

@Composable
private fun MeowmiSamplePreviewBanner(
    onClearSamples: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
                Text(
                    text = stringResource(R.string.meowmi_home_sample_banner),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Text(
                text = stringResource(R.string.meowmi_home_sample_clear),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onClearSamples)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
fun MeowmiEmptyLibraryContent(
    onBrowseSources: () -> Unit,
    onImportFromMihon: () -> Unit,
    onLoadSamples: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MeowmiVaultMark(modifier = Modifier.size(72.dp))

        Text(
            text = stringResource(R.string.meowmi_home_empty_title),
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(4.dp))

        Column(
            modifier = Modifier.widthIn(max = 260.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Button(
                onClick = onBrowseSources,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_home_empty_browse),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            OutlinedButton(
                onClick = onImportFromMihon,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_home_empty_import),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (onLoadSamples != null) {
                TextButton(
                    onClick = onLoadSamples,
                    modifier = Modifier.heightIn(min = 40.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_home_empty_load_samples),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun MeowmiContinueReadingStrip(
    items: List<ContinueReadingItem>,
    onClickManga: (Long) -> Unit,
    onClickResume: (ContinueReadingItem) -> Unit,
    enableHoverPreview: Boolean = false,
    onHoverPreview: ((Long) -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.meowmi_home_continue_reading),
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.Bold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 16.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(
                items = items,
                key = { it.mangaId },
            ) { item ->
                ContinueReadingCard(
                    item = item,
                    onClickManga = { onClickManga(item.mangaId) },
                    onClickResume = { onClickResume(item) },
                    enableHoverPreview = enableHoverPreview,
                    onHoverPreview = onHoverPreview,
                )
            }
        }
    }
}

@Composable
private fun ContinueReadingCard(
    item: ContinueReadingItem,
    onClickManga: () -> Unit,
    onClickResume: () -> Unit,
    enableHoverPreview: Boolean = false,
    onHoverPreview: ((Long) -> Unit)? = null,
) {
    var isHovered by remember { mutableStateOf(false) }
    LaunchedEffect(isHovered, enableHoverPreview, item.mangaId) {
        if (isHovered && enableHoverPreview && onHoverPreview != null) {
            delay(HOVER_PREVIEW_DELAY_MS)
            onHoverPreview(item.mangaId)
        }
    }
    val hoverModifier = if (enableHoverPreview && onHoverPreview != null) {
        Modifier.pointerInput(item.mangaId) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    when (event.type) {
                        PointerEventType.Enter -> isHovered = true
                        PointerEventType.Exit,
                        PointerEventType.Press,
                        -> isHovered = false
                    }
                }
            }
        }
    } else {
        Modifier
    }
    val progressText = if (item.chapterNumber >= 0.0) {
        stringResource(
            R.string.meowmi_home_chapter_progress,
            ChapterNumberFormat.format(item.chapterNumber),
            item.progressPercent,
        )
    } else {
        "${item.progressPercent}%"
    }
    val progressFraction = (item.progressPercent / 100f).coerceIn(0f, 1f)
    val coverShape = RoundedCornerShape(8.dp)

    Surface(
        modifier = Modifier
            .width(264.dp)
            .clip(RoundedCornerShape(14.dp))
            .then(hoverModifier)
            .clickable(onClick = onClickManga),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MangaCover.Book(
                data = item.coverData,
                contentDescription = item.title,
                shape = coverShape,
                modifier = Modifier
                    .width(54.dp)
                    .height(80.dp)
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                        shape = coverShape,
                    ),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Text(
                    text = progressText,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                ) {
                    if (progressFraction > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(progressFraction)
                                .clip(RoundedCornerShape(999.dp))
                                .background(MaterialTheme.colorScheme.primary),
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onClickResume)
                            .padding(vertical = 2.dp, horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.RoundedFilled.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = stringResource(R.string.meowmi_home_resume),
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }

                    if (item.isDownloaded) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Check,
                                contentDescription = stringResource(R.string.meowmi_home_downloaded_desc),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MeowmiFilterPillSection(
    label: String,
    items: List<ShelfFilterItem>,
    activeCategoryId: Long?,
    onSelectPage: (Int) -> Unit,
) {
    val pillShape = RoundedCornerShape(999.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.Bold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 16.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(
                items = items,
                key = { it.categoryId },
            ) { item ->
                val selected = item.categoryId == activeCategoryId
                Surface(
                    onClick = {
                        if (item.pageIndex >= 0) {
                            onSelectPage(item.pageIndex)
                        }
                    },
                    shape = pillShape,
                    color = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    contentColor = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    border = if (selected) {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                    } else {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (item.isVault) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Security,
                                contentDescription = stringResource(R.string.meowmi_home_vault_mark_desc),
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = item.count.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFeatureSettings = "tnum",
                            ),
                            color = if (selected) {
                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                            },
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeowmiVaultSheet(
    isUnlocked: Boolean,
    vaultCategories: List<VaultCategoryItem>,
    onUnlock: () -> Unit,
    onUnlocked: () -> Unit,
    onLock: () -> Unit,
    onSetViewingVaultSurface: (Boolean) -> Unit,
    onToggleCategoryHidden: (categoryId: Long, hidden: Boolean) -> Unit,
    onOpenNhentaiFavorites: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showNoLockscreenConfirm by remember { mutableStateOf(false) }

    // Set once the unlock has gone through, so the sheet keeps its locked look while it slides away
    // instead of flashing the menu for a moment.
    var closingAfterUnlock by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onSetViewingVaultSurface(true)
        onDispose {
            onSetViewingVaultSurface(false)
        }
    }

    val authTitle = stringResource(R.string.meowmi_home_vault_auth_title)
    val authSubtitle = stringResource(R.string.meowmi_home_vault_auth_subtitle)

    // Unlocking is all the locked sheet is for: once it succeeds the sheet closes by itself and the
    // Vault categories appear on Home next to the normal ones.
    val finishUnlock: () -> Unit = {
        closingAfterUnlock = true
        onUnlock()
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            onUnlocked()
        }
    }

    val triggerUnlock: () -> Unit = {
        val activity = context as? FragmentActivity
        if (activity != null && activity.isAuthenticationSupported()) {
            scope.launch {
                val ok = activity.authenticate(
                    title = authTitle,
                    subtitle = authSubtitle,
                )
                if (ok) {
                    finishUnlock()
                }
            }
        } else {
            showNoLockscreenConfirm = true
        }
    }

    var hasAutoPrompted by remember { mutableStateOf(false) }
    LaunchedEffect(isUnlocked) {
        if (!isUnlocked && !hasAutoPrompted) {
            hasAutoPrompted = true
            triggerUnlock()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        if (!isUnlocked || closingAfterUnlock) {
            VaultLockedContent(
                onClickUnlock = triggerUnlock,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 20.dp),
            )
        } else {
            VaultUnlockedContent(
                vaultCategories = vaultCategories,
                onLock = {
                    onLock()
                    onDismiss()
                },
                onToggleCategoryHidden = onToggleCategoryHidden,
                onOpenNhentaiFavorites = {
                    onDismiss()
                    onOpenNhentaiFavorites()
                },
                onClose = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
            )
        }
    }

    if (showNoLockscreenConfirm) {
        AlertDialog(
            onDismissRequest = { showNoLockscreenConfirm = false },
            title = {
                Text(text = stringResource(R.string.meowmi_home_vault_no_lockscreen_title))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNoLockscreenConfirm = false
                        finishUnlock()
                    },
                ) {
                    Text(text = stringResource(R.string.meowmi_home_vault_no_lockscreen_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNoLockscreenConfirm = false }) {
                    Text(text = stringResource(R.string.meowmi_home_vault_no_lockscreen_cancel))
                }
            },
        )
    }
}

@Composable
private fun VaultLockedContent(
    onClickUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        VaultFlagSecureBadge()

        MeowmiVaultMark(modifier = Modifier.size(56.dp))

        Text(
            text = stringResource(R.string.meowmi_home_vault),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(4.dp))

        Button(
            onClick = onClickUnlock,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Security,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.meowmi_home_vault_unlock),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/**
 * What the shield button opens while the Vault is unlocked: a short menu. The hidden titles themselves
 * are on Home, inside their own categories, so they are not listed here.
 */
@Composable
private fun VaultUnlockedContent(
    vaultCategories: List<VaultCategoryItem>,
    onLock: () -> Unit,
    onToggleCategoryHidden: (Long, Boolean) -> Unit,
    onOpenNhentaiFavorites: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showCategoryPicker by remember { mutableStateOf(false) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showCategoryPicker) {
                IconButton(onClick = { showCategoryPicker = false }) {
                    Icon(
                        imageVector = MaterialSymbols.AutoMirroredRounded.ArrowBack,
                        contentDescription = stringResource(R.string.meowmi_home_vault_back_to_menu),
                    )
                }
            }
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(
                        if (showCategoryPicker) {
                            R.string.meowmi_home_vault_manage_categories
                        } else {
                            R.string.meowmi_home_vault
                        },
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!showCategoryPicker) {
                    VaultFlagSecureBadge()
                }
            }
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Close,
                    contentDescription = stringResource(R.string.meowmi_home_vault_close_menu),
                )
            }
        }

        if (showCategoryPicker) {
            VaultCategoryPicker(
                vaultCategories = vaultCategories,
                onToggleCategoryHidden = onToggleCategoryHidden,
            )
        } else {
            val hiddenCount = vaultCategories.count { it.isHiddenVault }
            VaultMenuRow(
                icon = MaterialSymbols.Rounded.Security,
                title = stringResource(R.string.meowmi_home_vault_lock),
                subtitle = stringResource(R.string.meowmi_home_vault_lock_summary),
                onClick = onLock,
            )
            VaultMenuRow(
                icon = MaterialSymbols.Rounded.Folder,
                title = stringResource(R.string.meowmi_home_vault_manage_categories),
                subtitle = stringResource(R.string.meowmi_home_vault_manage_categories_summary, hiddenCount),
                onClick = { showCategoryPicker = true },
            )
            VaultMenuRow(
                icon = MaterialSymbols.Rounded.Favorite,
                title = stringResource(R.string.meowmi_nhentai_favorites_title),
                subtitle = stringResource(R.string.meowmi_nhentai_favorites_vault_row_subtitle),
                onClick = onOpenNhentaiFavorites,
            )
        }
    }
}

@Composable
private fun VaultCategoryPicker(
    vaultCategories: List<VaultCategoryItem>,
    onToggleCategoryHidden: (Long, Boolean) -> Unit,
) {
    if (vaultCategories.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.meowmi_home_vault_categories_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    VaultCategoryList(vaultCategories = vaultCategories, onToggleCategoryHidden = onToggleCategoryHidden)
}

@Composable
private fun VaultCategoryList(
    vaultCategories: List<VaultCategoryItem>,
    onToggleCategoryHidden: (Long, Boolean) -> Unit,
) {
    Text(
        text = stringResource(R.string.meowmi_home_vault_categories_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(
            items = vaultCategories,
            key = { it.categoryId },
        ) { cat ->
            Surface(
                onClick = { onToggleCategoryHidden(cat.categoryId, !cat.isHiddenVault) },
                shape = RoundedCornerShape(12.dp),
                color = if (cat.isHiddenVault) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                },
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = if (cat.isHiddenVault) {
                            MaterialSymbols.RoundedFilled.CheckBox
                        } else {
                            MaterialSymbols.Rounded.CheckBoxOutlineBlank
                        },
                        contentDescription = null,
                        tint = if (cat.isHiddenVault) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Text(
                        text = cat.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = cat.count.toString(),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * One line of the unlocked Vault menu.
 */
@Composable
private fun VaultMenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun VaultFlagSecureBadge() {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Security,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = stringResource(R.string.meowmi_home_vault_flag_secure),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MeowmiVaultMark(modifier: Modifier = Modifier) {
    MeowmiSeal(modifier = modifier)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeowmiQuickPreviewDialog(
    data: QuickPreviewData,
    onOpenDetails: () -> Unit,
    onRead: () -> Unit,
    onDismiss: () -> Unit,
) {
    val statusText = when (data.status.toInt()) {
        SManga.ONGOING -> mokoStringResource(MR.strings.ongoing)
        SManga.COMPLETED -> mokoStringResource(MR.strings.completed)
        SManga.ON_HIATUS -> mokoStringResource(MR.strings.on_hiatus)
        SManga.CANCELLED -> mokoStringResource(MR.strings.cancelled)
        SManga.PUBLISHING_FINISHED -> mokoStringResource(MR.strings.publishing_finished)
        SManga.LICENSED -> mokoStringResource(MR.strings.licensed)
        else -> mokoStringResource(MR.strings.unknown_status)
    }
    val latestDateText = remember(data.latestUploadEpochMs) {
        data.latestUploadEpochMs?.takeIf { it > 0L }?.let { ms ->
            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms))
        }
    }
    val latestChapterText = remember(data.latestChapterNumber) {
        data.latestChapterNumber?.takeIf { it >= 0.0 }?.let { ChapterNumberFormat.format(it) }
    }
    val coverShape = RoundedCornerShape(10.dp)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                MangaCover.Book(
                    data = data.coverData,
                    contentDescription = data.title,
                    shape = coverShape,
                    modifier = Modifier.width(68.dp).height(100.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = data.title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildList {
                        data.author?.takeIf { it.isNotBlank() }?.let(::add)
                        add(statusText)
                    }.joinToString(" · ")
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (latestChapterText != null || latestDateText != null) {
                        val line = buildList {
                            latestChapterText?.let {
                                add(mokoStringResource(MR.strings.meowmi_quick_preview_latest_chapter, it))
                            }
                            latestDateText?.let(::add)
                        }.joinToString(" · ")
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val scores = data.reviewScores
                when {
                    scores != null && (
                        scores.averageScore != null ||
                            scores.mangadex != null ||
                            scores.anilist != null ||
                            scores.mal != null ||
                            scores.mangaUpdates != null
                        ) -> {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            scores.averageScore?.let { avg ->
                                ScoreBadge(
                                    label = mokoStringResource(
                                        MR.strings.meowmi_quick_preview_avg,
                                        MeowmiReviewScoreFetcher.formatScore(avg),
                                    ),
                                    highlighted = true,
                                )
                            }
                            scores.mangadex?.let { site ->
                                ScoreBadge(
                                    label = mokoStringResource(
                                        MR.strings.meowmi_quick_preview_mangadex,
                                        MeowmiReviewScoreFetcher.formatScore(site.score),
                                    ),
                                )
                            }
                            scores.anilist?.let { site ->
                                ScoreBadge(
                                    label = mokoStringResource(
                                        MR.strings.meowmi_quick_preview_anilist,
                                        MeowmiReviewScoreFetcher.formatScore(site.score),
                                    ),
                                )
                            }
                            scores.mal?.let { site ->
                                ScoreBadge(
                                    label = mokoStringResource(
                                        MR.strings.meowmi_quick_preview_mal,
                                        MeowmiReviewScoreFetcher.formatScore(site.score),
                                    ),
                                )
                            }
                            scores.mangaUpdates?.let { site ->
                                ScoreBadge(
                                    label = mokoStringResource(
                                        MR.strings.meowmi_quick_preview_mu,
                                        MeowmiReviewScoreFetcher.formatScore(site.score),
                                    ),
                                )
                            }
                        }
                    }
                    data.isLoadingScores -> {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(
                                text = mokoStringResource(MR.strings.meowmi_quick_preview_loading),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    else -> {
                        Text(
                            text = mokoStringResource(MR.strings.meowmi_quick_preview_no_scores),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val review = scores?.review
                if (review != null && review.summary.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "\"${review.summary}\"",
                                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val attribution = buildList {
                                add(review.source)
                                review.rating?.let { add("$it/100") }
                                review.author?.let { add(it) }
                            }.joinToString(" · ")
                            Text(
                                text = attribution,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Text(
                    text = data.synopsis?.takeIf { it.isNotBlank() }
                        ?: mokoStringResource(MR.strings.meowmi_quick_preview_no_synopsis),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(mokoStringResource(MR.strings.meowmi_quick_preview_close))
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenDetails) {
                    Text(mokoStringResource(MR.strings.meowmi_quick_preview_open))
                }
                Button(onClick = onRead) {
                    Text(mokoStringResource(MR.strings.meowmi_quick_preview_read))
                }
            }
        },
    )
}

@Composable
private fun ScoreBadge(label: String, highlighted: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        contentColor = if (highlighted) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            maxLines = 1,
        )
    }
}
