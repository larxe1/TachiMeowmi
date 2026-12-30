package eu.kanade.presentation.reader.appbars

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import mihon.icons.custommaterialsymbols.CustomMaterialSymbols
import mihon.icons.custommaterialsymbols.rounded.CropOff
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.FormatListBulleted
import mihon.icons.materialsymbols.rounded.ArrowDownward
import mihon.icons.materialsymbols.rounded.Bookmark
import mihon.icons.materialsymbols.rounded.Crop
import mihon.icons.materialsymbols.rounded.Photo
import mihon.icons.materialsymbols.rounded.Settings
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import androidx.compose.ui.res.stringResource as androidStringResource

@Composable
fun ReaderBottomBar(
    readingMode: ReadingMode,
    onClickReadingMode: () -> Unit,
    orientation: ReaderOrientation,
    onClickOrientation: () -> Unit,
    cropEnabled: Boolean,
    onClickCropBorder: () -> Unit,
    onClickSettings: () -> Unit,
    modifier: Modifier = Modifier,
    panelCount: Int = 0,
    isAutoScrollActive: Boolean = false,
    onClickOpenChapterDrawer: (() -> Unit)? = null,
    onClickToggleAutoScroll: (() -> Unit)? = null,
    onClickOpenPanels: (() -> Unit)? = null,
    onClickOpenQuickControls: (() -> Unit)? = null,
    onClickOpenPages: (() -> Unit)? = null,
) {
    val useEditorialPills = onClickOpenChapterDrawer != null ||
        onClickOpenPages != null ||
        onClickToggleAutoScroll != null ||
        onClickOpenPanels != null ||
        onClickOpenQuickControls != null

    if (!useEditorialPills) {
        Row(
            modifier = modifier
                .pointerInput(Unit) {},
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClickReadingMode) {
                Icon(
                    imageVector = readingMode.icon,
                    contentDescription = stringResource(MR.strings.viewer),
                )
            }

            IconButton(onClick = onClickOrientation) {
                Icon(
                    imageVector = orientation.icon,
                    contentDescription = stringResource(MR.strings.rotation_type),
                )
            }

            IconButton(onClick = onClickCropBorder) {
                Icon(
                    imageVector = if (cropEnabled) {
                        MaterialSymbols.Rounded.Crop
                    } else {
                        CustomMaterialSymbols.Rounded.CropOff
                    },
                    contentDescription = stringResource(MR.strings.pref_crop_borders),
                )
            }

            IconButton(onClick = onClickSettings) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Settings,
                    contentDescription = stringResource(MR.strings.action_settings),
                )
            }
        }
        return
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(Unit) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onClickOpenChapterDrawer != null) {
            ReaderActionPill(
                label = androidStringResource(R.string.meowmi_reader_chapters),
                icon = MaterialSymbols.AutoMirroredRounded.FormatListBulleted,
                active = false,
                onClick = onClickOpenChapterDrawer,
                modifier = Modifier.weight(1f),
            )
        }
        if (onClickOpenPages != null) {
            ReaderActionPill(
                label = stringResource(MR.strings.meowmi_reader_tools_pages),
                icon = MaterialSymbols.Rounded.Photo,
                active = false,
                onClick = onClickOpenPages,
                modifier = Modifier.weight(1f),
            )
        }
        if (onClickToggleAutoScroll != null) {
            ReaderActionPill(
                label = androidStringResource(R.string.meowmi_reader_auto_scroll),
                icon = MaterialSymbols.Rounded.ArrowDownward,
                active = isAutoScrollActive,
                onClick = onClickToggleAutoScroll,
                modifier = Modifier.weight(1f),
            )
        }
        if (onClickOpenPanels != null) {
            ReaderActionPill(
                label = androidStringResource(R.string.meowmi_reader_panels_count, panelCount),
                icon = MaterialSymbols.Rounded.Bookmark,
                active = false,
                onClick = onClickOpenPanels,
                modifier = Modifier.weight(1f),
            )
        }
        if (onClickOpenQuickControls != null) {
            ReaderActionPill(
                label = androidStringResource(R.string.meowmi_reader_controls),
                icon = MaterialSymbols.Rounded.Settings,
                active = false,
                onClick = onClickOpenQuickControls,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ReaderActionPill(
    label: String,
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (active) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (active) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val border = if (active) {
        null
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }

    Surface(
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = border,
        onClick = onClick,
    ) {
        BoxWithConstraints(contentAlignment = Alignment.Center) {
            if (maxWidth >= 104.dp) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFeatureSettings = "tnum",
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = contentColor,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Column(
                    modifier = Modifier.padding(horizontal = 2.dp, vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum",
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = contentColor,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
