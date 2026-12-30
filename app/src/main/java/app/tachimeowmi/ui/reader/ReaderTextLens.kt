package app.tachimeowmi.ui.reader

import android.content.ClipData
import android.graphics.Bitmap
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import eu.kanade.presentation.components.meowmiFilterChipColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.concurrent.atomic.AtomicBoolean

// The native Task, not the waiting composition, owns this permit. A cancelled waiter
// leaves the queue immediately, but an already submitted bitmap stays bounded until done.
internal class LensTaskGate {
    private val permit = Semaphore(1)

    suspend fun read(start: (complete: (String?) -> Unit) -> Unit): String? {
        permit.acquire()
        return suspendCancellableCoroutine { continuation ->
            val completed = AtomicBoolean(false)
            fun finish(result: Result<String?>) {
                if (completed.compareAndSet(false, true)) {
                    permit.release()
                    if (continuation.isActive) continuation.resumeWith(result)
                }
            }
            if (!continuation.isActive) {
                finish(Result.success(null))
                return@suspendCancellableCoroutine
            }
            try {
                start { finish(Result.success(it)) }
            } catch (e: Exception) {
                finish(Result.failure(e))
            }
        }
    }
}

private val lensGate = LensTaskGate()

private suspend fun recognize(bitmap: Bitmap, japanese: Boolean): String? = withContext(Dispatchers.Default) {
    try {
        lensGate.read { complete ->
            val image = InputImage.fromBitmap(bitmap, 0)
            val client = if (japanese) {
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            } else {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }
            try {
                client.process(image).addOnCompleteListener { task ->
                    try {
                        client.close()
                    } finally {
                        complete(if (task.isSuccessful) task.result.text.trim() else null)
                    }
                }
            } catch (e: Exception) {
                client.close()
                throw e
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

@Composable
internal fun ReaderTextLens(
    bitmap: Bitmap,
    japanese: Boolean,
    onScriptChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    key(bitmap, japanese) {
        var text by remember { mutableStateOf<String?>(null) }
        var pending by remember { mutableStateOf(true) }
        var copied by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            // Rapid panel steps should not enqueue doomed native recognition jobs.
            delay(180)
            text = recognize(bitmap, japanese)
            pending = false
        }
        val result = text
        Column(modifier) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(false, true).forEach { script ->
                        val label = if (script) MR.strings.meowmi_vision_japanese else MR.strings.meowmi_vision_latin
                        FilterChip(
                            selected = japanese == script,
                            onClick = { onScriptChange(script) },
                            label = { Text(stringResource(label)) },
                            colors = meowmiFilterChipColors(),
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
                if (!result.isNullOrEmpty()) {
                    val label = stringResource(MR.strings.meowmi_vision_lens)
                    TextButton(
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText(label, result).toClipEntry())
                                copied = true
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            stringResource(
                                if (copied) MR.strings.meowmi_vision_copied else MR.strings.meowmi_vision_copy,
                            ),
                        )
                    }
                }
            }
            if (pending) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp)) {
                    if (result.isNullOrEmpty()) {
                        Text(
                            text = stringResource(
                                if (result == null) MR.strings.meowmi_vision_error else MR.strings.meowmi_vision_empty,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        SelectionContainer {
                            Text(text = result, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
}
