package app.tachimeowmi.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import app.tachimeowmi.data.ShelfKind
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.authenticate
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.isAuthenticationSupported
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import mihon.icons.materialsymbols.rounded.CheckBoxOutlineBlank
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Security
import mihon.icons.materialsymbols.roundedfilled.CheckBox
import mihon.icons.materialsymbols.roundedfilled.PlayArrow
import java.text.DecimalFormat
import tachiyomi.domain.manga.model.MangaCover as MangaCoverModel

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
)

@Immutable
data class VaultMangaItem(
    val mangaId: Long,
    val title: String,
    val coverData: MangaCoverModel,
)

@Immutable
data class VaultCategoryItem(
    val categoryId: Long,
    val name: String,
    val isHiddenVault: Boolean,
    val count: Int,
)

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
) {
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
                                .background(MaterialTheme.colorScheme.tertiaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Check,
                                contentDescription = stringResource(R.string.meowmi_home_downloaded_desc),
                                tint = MaterialTheme.colorScheme.tertiary,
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
    vaultItems: List<VaultMangaItem>,
    vaultCategories: List<VaultCategoryItem>,
    onUnlock: () -> Unit,
    onLock: () -> Unit,
    onSetViewingVaultSurface: (Boolean) -> Unit,
    onToggleCategoryHidden: (categoryId: Long, hidden: Boolean) -> Unit,
    onClickManga: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showNoLockscreenConfirm by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onSetViewingVaultSurface(true)
        onDispose {
            onSetViewingVaultSurface(false)
        }
    }

    val authTitle = stringResource(R.string.meowmi_home_vault_auth_title)
    val authSubtitle = stringResource(R.string.meowmi_home_vault_auth_subtitle)

    val triggerUnlock: () -> Unit = {
        val activity = context as? FragmentActivity
        if (activity != null && activity.isAuthenticationSupported()) {
            scope.launch {
                val ok = activity.authenticate(
                    title = authTitle,
                    subtitle = authSubtitle,
                )
                if (ok) {
                    onUnlock()
                    onSetViewingVaultSurface(true)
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
        if (!isUnlocked) {
            VaultLockedContent(
                onClickUnlock = triggerUnlock,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 20.dp),
            )
        } else {
            VaultUnlockedContent(
                vaultItems = vaultItems,
                vaultCategories = vaultCategories,
                onLock = {
                    onLock()
                    onDismiss()
                },
                onToggleCategoryHidden = onToggleCategoryHidden,
                onClickManga = { mangaId ->
                    onDismiss()
                    onClickManga(mangaId)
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
                        onUnlock()
                        onSetViewingVaultSurface(true)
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

@Composable
private fun VaultUnlockedContent(
    vaultItems: List<VaultMangaItem>,
    vaultCategories: List<VaultCategoryItem>,
    onLock: () -> Unit,
    onToggleCategoryHidden: (Long, Boolean) -> Unit,
    onClickManga: (Long) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTab by remember { mutableIntStateOf(0) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.meowmi_home_vault),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                VaultFlagSecureBadge()
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = onLock,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.meowmi_home_vault_lock),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                IconButton(onClick = onClose) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Close,
                        contentDescription = null,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VaultSegmentPill(
                label = stringResource(R.string.meowmi_home_vault_titles),
                count = vaultItems.size,
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                modifier = Modifier.weight(1f),
            )
            VaultSegmentPill(
                label = stringResource(R.string.meowmi_home_vault_manage_categories),
                count = vaultCategories.count { it.isHiddenVault },
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                modifier = Modifier.weight(1f),
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (selectedTab == 0) {
            if (vaultItems.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        MeowmiVaultMark(modifier = Modifier.size(48.dp))
                        Text(
                            text = stringResource(R.string.meowmi_home_vault_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(
                        items = vaultItems,
                        key = { it.mangaId },
                    ) { item ->
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onClickManga(item.mangaId) },
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            MangaCover.Book(
                                data = item.coverData,
                                contentDescription = item.title,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        } else {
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
            } else {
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
        }
    }
}

@Composable
private fun VaultSegmentPill(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        border = if (selected) {
            null
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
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
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MeowmiVaultMark(modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(R.drawable.ic_meowmi_brand_icon),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.clip(RoundedCornerShape(14.dp)),
    )
}
