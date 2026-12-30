package app.tachimeowmi.ui.bookmarks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.components.meowmiFilterChipColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Edit
import mihon.icons.materialsymbols.rounded.EditNote
import mihon.icons.materialsymbols.rounded.Folder
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun NotebookVisibility.access(): NotebookAccess {
    val isUnlocked by unlocked.collectAsState()
    val hiddenIds by hidden.collectAsState()
    return NotebookAccess(isUnlocked, hiddenIds)
}

@Composable
fun ChapterNoteButton(
    mangaId: Long,
    chapterId: Long,
    sourceId: Long,
    mangaUrl: String,
    chapterUrl: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val visibility = remember(context) { NotebookVisibility(context) }
    val notebook = remember(context) { ReaderNotebook.local(context) }
    val chapter = ChapterKey(mangaId, chapterId, sourceId, mangaUrl, chapterUrl)
    val access = visibility.access()
    key(access, chapter, enabled) {
        val scope = rememberCoroutineScope()
        var available by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            if (enabled && chapter.valid) {
                visibility.changes(access, mangaId).collect {
                    available = visibility.visible(mangaId, access)
                    if (!available) editing = null
                }
            }
        }
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clickable(enabled = available, role = Role.Button) {
                    scope.launch {
                        if (!visibility.visible(mangaId, access)) return@launch
                        val text = withContext(Dispatchers.IO) { notebook.note(chapter) }
                        if (available && visibility.visible(mangaId, access)) editing = text.orEmpty()
                    }
                }
                .heightIn(min = 52.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(MaterialSymbols.Rounded.EditNote, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(
                text = stringResource(MR.strings.meowmi_notebook_chapter),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (available) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = MaterialSymbols.Rounded.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
        editing?.let { saved ->
            NotebookEditor(
                title = MR.strings.meowmi_notebook_chapter,
                label = MR.strings.meowmi_notebook_private,
                initial = saved,
                onChange = { note ->
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            if (visibility.visible(mangaId, access)) notebook.saveNote(chapter, note)
                        }
                        editing = null
                    }
                },
                onDismiss = { editing = null },
            )
        }
    }
}

@Composable
internal fun CollectionButton(collection: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = MaterialSymbols.Rounded.Folder,
            contentDescription = collection?.let { stringResource(MR.strings.meowmi_notebook_collection) },
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = collection ?: stringResource(MR.strings.meowmi_notebook_add),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun CollectionFilters(
    names: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
    onEdit: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        LazyRow(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(listOf(null) + names) { name ->
                FilterChip(
                    selected = name == selected,
                    onClick = { onSelect(name) },
                    colors = meowmiFilterChipColors(),
                    label = {
                        Text(
                            text = name ?: stringResource(MR.strings.meowmi_notebook_all),
                            modifier = Modifier.widthIn(max = 200.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
        if (selected != null) {
            IconButton(onClick = onEdit) {
                Icon(MaterialSymbols.Rounded.Edit, stringResource(MR.strings.meowmi_notebook_rename))
            }
        }
    }
}

@Composable
internal fun CollectionPicker(
    collections: BookmarkCollections,
    target: String,
    onAssign: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val current = collections.labels[target]
    NotebookEditor(
        title = MR.strings.meowmi_notebook_collection,
        label = MR.strings.meowmi_notebook_new,
        initial = "",
        collections = collections,
        onChange = onAssign,
        onDismiss = onDismiss,
    ) {
        if (current != null) {
            TextButton(onClick = { onAssign(null) }) {
                Text(stringResource(MR.strings.meowmi_notebook_remove))
            }
        }
        collections.names.forEach { name ->
            TextButton(onClick = { onAssign(name) }, enabled = name != current, modifier = Modifier.fillMaxWidth()) {
                Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun RenameCollection(
    collections: BookmarkCollections,
    selected: String,
    onChange: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    NotebookEditor(
        title = MR.strings.meowmi_notebook_rename,
        label = MR.strings.meowmi_notebook_name,
        initial = selected,
        collections = collections,
        onChange = onChange,
        onDismiss = onDismiss,
    )
}

@Composable
private fun NotebookEditor(
    title: StringResource,
    label: StringResource,
    initial: String,
    collections: BookmarkCollections? = null,
    onChange: (String?) -> Unit,
    onDismiss: () -> Unit,
    choices: @Composable () -> Unit = {},
) {
    val note = collections == null
    val limit = if (note) NOTE_LIMIT else COLLECTION_LIMIT
    var draft by remember(initial) { mutableStateOf(initial) }
    var deleting by remember(initial) { mutableStateOf(false) }
    val duplicate = draft.isNotBlank() && collections?.accepts(draft, initial) == false
    val deleteTitle = if (note) {
        MR.strings.meowmi_notebook_delete_note
    } else {
        MR.strings.meowmi_notebook_delete_collection
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (deleting) deleteTitle else title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (deleting) {
                    if (!note) Text(stringResource(MR.strings.meowmi_notebook_keep))
                } else {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { if (it.length <= limit) draft = it },
                        label = { Text(stringResource(label)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = !note,
                        minLines = if (note) 3 else 1,
                        maxLines = if (note) 8 else 1,
                        isError = duplicate,
                        supportingText = {
                            if (duplicate) {
                                Text(stringResource(MR.strings.meowmi_notebook_duplicate))
                            } else {
                                Text(stringResource(MR.strings.meowmi_notebook_limit, draft.length, limit))
                            }
                        },
                    )
                    if (note) {
                        Text(
                            text = stringResource(MR.strings.meowmi_notebook_scope),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    choices()
                    if (initial.isNotEmpty()) {
                        TextButton(onClick = { deleting = true }) {
                            Text(stringResource(MR.strings.action_delete), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (deleting) {
                TextButton(onClick = { onChange(null) }) {
                    Text(stringResource(MR.strings.action_delete), color = MaterialTheme.colorScheme.error)
                }
            } else {
                TextButton(
                    onClick = { onChange(draft.trim()) },
                    enabled = draft.isNotBlank() && draft.trim() != initial && !duplicate,
                ) {
                    Text(stringResource(MR.strings.action_save))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (deleting) deleting = false else onDismiss() }) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}
