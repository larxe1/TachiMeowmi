package app.tachimeowmi.ui.manga

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tachimeowmi.chapters.MeowmiChapterGroups
import eu.kanade.presentation.components.relativeDateText
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.manga.ChapterList

/** The label for a per-title group choice, as shown on the chapter list header and in the picker. */
@Composable
fun chapterGroupChoiceLabel(choice: String): String {
    return when (choice) {
        MeowmiChapterGroups.BEST_AVAILABLE -> stringResource(R.string.meowmi_manga_group_best)
        MeowmiChapterGroups.SHOW_EVERY_UPLOAD -> stringResource(R.string.meowmi_manga_group_every_upload)
        else -> choice
    }
}

/** How many uploads and groups were folded into the chapter list, shown under the chapter count. */
@Composable
fun chapterGroupSummary(uploadCount: Int, groupCount: Int): String {
    return stringResource(R.string.meowmi_manga_group_summary, uploadCount, groupCount)
}

/** The badge on a row that stands for several groups' uploads of one chapter. */
@Composable
fun chapterGroupMoreUploadsLabel(otherUploads: Int): String {
    return stringResource(R.string.meowmi_manga_group_more_uploads, otherUploads)
}

/**
 * Picks which translation group a title shows when several groups upload the same chapter.
 */
@Composable
fun MeowmiChapterGroupDialog(
    groups: List<MeowmiChapterGroups.GroupInfo>,
    choice: String,
    onDismissRequest: () -> Unit,
    onChoose: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = stringResource(R.string.meowmi_manga_group_title)) },
        text = {
            Box {
                val listState = rememberLazyListState()
                LazyColumn(state = listState) {
                    item(key = "best") {
                        GroupChoiceRow(
                            title = stringResource(R.string.meowmi_manga_group_best),
                            summary = stringResource(R.string.meowmi_manga_group_best_summary),
                            selected = choice == MeowmiChapterGroups.BEST_AVAILABLE,
                            onClick = { onChoose(MeowmiChapterGroups.BEST_AVAILABLE) },
                        )
                    }
                    items(items = groups, key = { "group:${it.name}" }) { group ->
                        GroupChoiceRow(
                            title = group.name,
                            summary = stringResource(R.string.meowmi_manga_group_named_summary, group.chapters),
                            selected = choice == group.name,
                            onClick = { onChoose(group.name) },
                        )
                    }
                    item(key = "all") {
                        GroupChoiceRow(
                            title = stringResource(R.string.meowmi_manga_group_every_upload),
                            summary = stringResource(R.string.meowmi_manga_group_every_upload_summary),
                            selected = choice == MeowmiChapterGroups.SHOW_EVERY_UPLOAD,
                            onClick = { onChoose(MeowmiChapterGroups.SHOW_EVERY_UPLOAD) },
                        )
                    }
                }
                if (listState.canScrollBackward) HorizontalDivider(modifier = Modifier.align(Alignment.TopCenter))
                if (listState.canScrollForward) HorizontalDivider(modifier = Modifier.align(Alignment.BottomCenter))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(R.string.meowmi_manga_source_sheet_close))
            }
        },
    )
}

@Composable
private fun GroupChoiceRow(
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .minimumInteractiveComponentSize()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Lists every group's upload of one chapter so a different one can be opened.
 */
@Composable
fun MeowmiChapterUploadsDialog(
    uploads: List<ChapterList.Item>,
    onDismissRequest: () -> Unit,
    onOpen: (ChapterList.Item) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Column {
                Text(text = stringResource(R.string.meowmi_manga_group_uploads_title))
                uploads.firstOrNull()?.let { first ->
                    Text(
                        text = first.chapter.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            Box {
                val listState = rememberLazyListState()
                LazyColumn(state = listState) {
                    items(items = uploads, key = { it.id }) { upload ->
                        val details = listOfNotNull(
                            relativeDateText(upload.chapter.dateUpload).takeIf { it.isNotBlank() },
                            stringResource(R.string.meowmi_manga_group_read_tag).takeIf { upload.chapter.read },
                            stringResource(R.string.meowmi_manga_downloaded_tag).takeIf { upload.isDownloaded },
                        ).joinToString(" · ")
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .clickable(role = Role.Button, onClick = { onOpen(upload) })
                                .minimumInteractiveComponentSize()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = upload.chapter.scanlator?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.meowmi_manga_group_unknown),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (details.isNotEmpty()) {
                                Text(
                                    text = details,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (listState.canScrollBackward) HorizontalDivider(modifier = Modifier.align(Alignment.TopCenter))
                if (listState.canScrollForward) HorizontalDivider(modifier = Modifier.align(Alignment.BottomCenter))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(R.string.meowmi_manga_source_sheet_close))
            }
        },
    )
}
