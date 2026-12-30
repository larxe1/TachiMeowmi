package app.tachimeowmi.ui.reader

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.KeyboardArrowLeft
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.roundToInt

private val fullPage = PanelRect(0f, 0f, 1f, 1f)

// The drag is relative to the fitted image, not its letterbox. Resolve nested selections
// back to the original page so repeated zooms never resample an already cropped bitmap.
internal fun PanelRect.select(x1: Float, y1: Float, x2: Float, y2: Float): PanelRect? {
    val x = minOf(x1, x2).coerceIn(0f, 1f)
    val y = minOf(y1, y2).coerceIn(0f, 1f)
    val endX = maxOf(x1, x2).coerceIn(0f, 1f)
    val endY = maxOf(y1, y2).coerceIn(0f, 1f)
    if (endX - x !in 0.02f..1f || endY - y !in 0.02f..1f) return null
    return PanelRect(
        left + (right - left) * x,
        top + (bottom - top) * y,
        left + (right - left) * endX,
        top + (bottom - top) * endY,
    )
}

private fun Bitmap.crop(rect: PanelRect): Bitmap {
    if (rect == fullPage) return this
    val x = (rect.left * width).roundToInt().coerceIn(0, width - 1)
    val y = (rect.top * height).roundToInt().coerceIn(0, height - 1)
    val endX = (rect.right * width).roundToInt().coerceIn(x + 1, width)
    val endY = (rect.bottom * height).roundToInt().coerceIn(y + 1, height)
    return Bitmap.createBitmap(this, x, y, endX - x, endY - y)
}

@Composable
internal fun ReaderVisionSheet(page: ReaderPage, initial: VisionTool, rtl: Boolean, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            val status by page.statusFlow.collectAsState()
            var loading by remember(page, status, rtl) { mutableStateOf(true) }
            var content by remember(page, status, rtl) { mutableStateOf<Pair<Bitmap, PageProfile>?>(null) }
            var tool by remember(page) { mutableStateOf(initial) }
            LaunchedEffect(page, status, rtl) {
                if (status == Page.State.Ready) {
                    val bitmap = page.visionBitmap()
                    if (bitmap != null) {
                        content = withContext(Dispatchers.Default) { bitmap to bitmap.profile(rtl) }
                    }
                }
                loading = false
            }
            Column(Modifier.systemBarsPadding().padding(horizontal = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val lens = tool == VisionTool.Lens
                    val title = MR.strings.meowmi_vision_guided
                    val textLens = MR.strings.meowmi_vision_lens
                    Text(
                        text = stringResource(if (lens) textLens else title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = { tool = if (lens) VisionTool.Guided else VisionTool.Lens },
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = content != null,
                    ) {
                        Text(stringResource(if (lens) title else textLens))
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                        Icon(MaterialSymbols.Rounded.Close, stringResource(MR.strings.meowmi_vision_close))
                    }
                }
                val ready = content
                if (ready == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (loading) {
                            CircularProgressIndicator()
                        } else {
                            Text(stringResource(MR.strings.meowmi_vision_unavailable))
                        }
                    }
                } else {
                    key(ready) {
                        PanelBrowser(ready.first, ready.second.panels, initial, tool, rtl)
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelBrowser(
    source: Bitmap,
    panels: List<PanelRect>,
    initial: VisionTool,
    tool: VisionTool,
    rtl: Boolean,
) {
    val guided = panels.size > 1
    var index by remember { mutableIntStateOf(if (guided && initial == VisionTool.Guided) 0 else -1) }
    var selection by remember { mutableStateOf<PanelRect?>(null) }
    var japanese by remember { mutableStateOf(false) }
    val area = selection ?: panels.getOrNull(index) ?: fullPage
    val label = when {
        selection != null -> stringResource(MR.strings.meowmi_vision_area)
        index < 0 -> stringResource(MR.strings.meowmi_vision_page)
        else -> stringResource(MR.strings.meowmi_vision_panel, index + 1, panels.size)
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            key(area) {
                var crop by remember { mutableStateOf<Bitmap?>(null) }
                LaunchedEffect(Unit) {
                    crop = withContext(Dispatchers.Default) { source.crop(area) }
                }
                val shown = crop
                if (shown == null) {
                    CircularProgressIndicator()
                } else if (tool == VisionTool.Guided) {
                    PanelImage(shown, area, label, Modifier.fillMaxSize()) { selection = it }
                } else if (maxWidth > maxHeight) {
                    Row(Modifier.fillMaxSize()) {
                        PanelImage(shown, area, label, Modifier.weight(1f)) { selection = it }
                        ReaderTextLens(shown, japanese, { japanese = it }, Modifier.weight(1f))
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        PanelImage(shown, area, label, Modifier.weight(1.5f).fillMaxWidth()) { selection = it }
                        ReaderTextLens(shown, japanese, { japanese = it }, Modifier.weight(1f))
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            @Composable
            fun Step(left: Boolean) {
                val next = left == rtl
                val target = if (next) index + 1 else index - 1
                IconButton(
                    enabled = guided && target in panels.indices,
                    modifier = Modifier.size(48.dp),
                    onClick = {
                        index = target
                        selection = null
                    },
                ) {
                    Icon(
                        imageVector = if (left) {
                            MaterialSymbols.Rounded.KeyboardArrowLeft
                        } else {
                            MaterialSymbols.Rounded.KeyboardArrowRight
                        },
                        contentDescription = stringResource(
                            if (next) MR.strings.meowmi_vision_next else MR.strings.meowmi_vision_previous,
                        ),
                    )
                }
            }
            if (guided) Step(left = true)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                if (area != fullPage) {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            index = -1
                            selection = null
                        },
                    ) {
                        Text(stringResource(MR.strings.meowmi_vision_page))
                    }
                } else {
                    Text(
                        stringResource(MR.strings.meowmi_vision_select),
                        modifier = Modifier.padding(vertical = 16.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (guided) Step(left = false)
        }
    }
}

@Composable
private fun PanelImage(
    bitmap: Bitmap,
    area: PanelRect,
    label: String,
    modifier: Modifier,
    onSelect: (PanelRect) -> Unit,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        var drag by remember { mutableStateOf<Rect?>(null) }
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = label,
            modifier = Modifier
                .aspectRatio(bitmap.width.toFloat() / bitmap.height)
                .pointerInput(bitmap) {
                    var start = Offset.Zero
                    detectDragGestures(
                        onDragStart = { start = it },
                        onDragCancel = { drag = null },
                        onDragEnd = {
                            drag?.let {
                                area.select(
                                    it.left / size.width,
                                    it.top / size.height,
                                    it.right / size.width,
                                    it.bottom / size.height,
                                )?.let(onSelect)
                            }
                            drag = null
                        },
                    ) { change, _ ->
                        change.consume()
                        val end = change.position
                        drag = Rect(
                            minOf(start.x, end.x).coerceIn(0f, size.width.toFloat()),
                            minOf(start.y, end.y).coerceIn(0f, size.height.toFloat()),
                            maxOf(start.x, end.x).coerceIn(0f, size.width.toFloat()),
                            maxOf(start.y, end.y).coerceIn(0f, size.height.toFloat()),
                        )
                    }
                }
                .drawWithContent {
                    drawContent()
                    drag?.let {
                        drawRect(Color.Black, it.topLeft, it.size, style = Stroke(4.dp.toPx()))
                        drawRect(Color.White, it.topLeft, it.size, style = Stroke(2.dp.toPx()))
                    }
                },
        )
    }
}
