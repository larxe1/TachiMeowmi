package tachiyomi.presentation.widget.components

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.CircularProgressIndicator
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.widget.R
import tachiyomi.presentation.widget.UpdatesWidgetDisplayMode
import tachiyomi.presentation.widget.UpdatesWidgetEntry
import tachiyomi.presentation.widget.formatChapterCountLabel
import tachiyomi.presentation.widget.updateAllUpdatesWidgets
import tachiyomi.presentation.widget.util.appWidgetInnerRadius

class RefreshUpdatesWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        updateAllUpdatesWidgets(context)
    }
}

@Composable
fun UpdatesWidget(
    entries: List<UpdatesWidgetEntry>?,
    displayMode: UpdatesWidgetDisplayMode,
    contentColor: ColorProvider,
    modifier: GlanceModifier = GlanceModifier,
) {
    val context = LocalContext.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier,
    ) {
        if (entries == null) {
            CircularProgressIndicator(color = contentColor)
        } else {
            Column(
                modifier = GlanceModifier.fillMaxSize(),
            ) {
                UpdatesWidgetHeader(
                    context = context,
                    contentColor = contentColor,
                )
                if (entries.isEmpty()) {
                    Box(
                        modifier = GlanceModifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = context.stringResource(MR.strings.information_no_recent),
                            style = TextStyle(color = contentColor),
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = GlanceModifier
                            .fillMaxSize()
                            .padding(horizontal = 10.dp),
                    ) {
                        items(
                            items = entries,
                            itemId = { it.mangaId },
                        ) { entry ->
                            UpdatesWidgetRow(
                                context = context,
                                entry = entry,
                                displayMode = displayMode,
                                contentColor = contentColor,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdatesWidgetHeader(
    context: Context,
    contentColor: ColorProvider,
) {
    Row(
        modifier = GlanceModifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = context.stringResource(MR.strings.meowmi_widget_recent_updates),
            modifier = GlanceModifier.defaultWeight(),
            style = TextStyle(
                color = contentColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
        Box(
            modifier = GlanceModifier
                .clickable(actionRunCallback<RefreshUpdatesWidgetAction>())
                .padding(6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                provider = ImageProvider(R.drawable.ic_widget_refresh),
                contentDescription = context.stringResource(MR.strings.meowmi_widget_refresh),
                modifier = GlanceModifier.size(18.dp),
                colorFilter = ColorFilter.tint(contentColor),
            )
        }
    }
}

@Composable
private fun UpdatesWidgetRow(
    context: Context,
    entry: UpdatesWidgetEntry,
    displayMode: UpdatesWidgetDisplayMode,
    contentColor: ColorProvider,
) {
    val verticalAlignment = if (displayMode == UpdatesWidgetDisplayMode.MANGA_ONLY) {
        Alignment.CenterVertically
    } else {
        Alignment.Top
    }

    Column(
        modifier = GlanceModifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
    ) {
        Row(
            modifier = GlanceModifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 4.dp)
                .clickable(actionStartActivity(openMangaIntent(context, entry.mangaId))),
            verticalAlignment = verticalAlignment,
        ) {
            WidgetThumbnail(entry = entry)
            Spacer(modifier = GlanceModifier.width(10.dp))
            Column(
                modifier = GlanceModifier.defaultWeight(),
            ) {
                Text(
                    text = entry.mangaTitle,
                    style = TextStyle(
                        color = contentColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = if (displayMode == UpdatesWidgetDisplayMode.MANGA_ONLY) 2 else 1,
                )
                if (displayMode == UpdatesWidgetDisplayMode.MANGA_ONLY) {
                    Spacer(modifier = GlanceModifier.height(2.dp))
                    Text(
                        text = formatChapterCountLabel(entry.totalUpdatedChapters),
                        style = TextStyle(
                            color = contentColor,
                            fontSize = 11.sp,
                        ),
                        maxLines = 1,
                    )
                } else {
                    Spacer(modifier = GlanceModifier.height(2.dp))
                    if (entry.chapterNames.isEmpty()) {
                        Text(
                            text = formatChapterCountLabel(entry.totalUpdatedChapters),
                            style = TextStyle(
                                color = contentColor,
                                fontSize = 11.sp,
                            ),
                            maxLines = 1,
                        )
                    } else {
                        entry.chapterNames.forEach { chapterName ->
                            Text(
                                text = chapterName,
                                style = TextStyle(
                                    color = contentColor,
                                    fontSize = 11.sp,
                                ),
                                maxLines = 1,
                            )
                        }
                        val remaining = entry.totalUpdatedChapters - entry.chapterNames.size
                        if (remaining > 0) {
                            Text(
                                text = context.stringResource(MR.strings.meowmi_widget_more_chapters, remaining),
                                style = TextStyle(
                                    color = contentColor,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WidgetThumbnail(
    entry: UpdatesWidgetEntry,
) {
    Box(
        modifier = GlanceModifier
            .size(width = WidgetThumbnailWidth, height = WidgetThumbnailHeight)
            .appWidgetInnerRadius(),
    ) {
        if (entry.cover != null) {
            Image(
                provider = ImageProvider(entry.cover),
                contentDescription = null,
                modifier = GlanceModifier
                    .fillMaxSize()
                    .appWidgetInnerRadius(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Image(
                provider = ImageProvider(R.drawable.appwidget_cover_error),
                contentDescription = null,
                modifier = GlanceModifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

private fun openMangaIntent(context: Context, mangaId: Long): Intent {
    return Intent(
        context,
        Class.forName(Constants.MAIN_ACTIVITY),
    ).apply {
        action = Constants.SHORTCUT_MANGA
        putExtra(Constants.MANGA_EXTRA, mangaId)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)

        // https://issuetracker.google.com/issues/238793260
        addCategory(mangaId.toString())
    }
}
