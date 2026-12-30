package app.tachimeowmi.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.meowmiFilterChipColors
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun MeowmiShelfBar(shelf: SmartShelf, onOpen: () -> Unit, onClear: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onOpen, modifier = Modifier.weight(1f)) {
            Text(shelf.query, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = onClear) {
            Text(stringResource(MR.strings.meowmi_shelf_tools_clear))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun MeowmiShelfTools(
    settings: SmartShelfSettings,
    searchQuery: String,
    activeShelf: SmartShelf?,
    onChange: (SmartShelfSettings) -> Unit,
    onApply: (SmartShelf?) -> Unit,
    onDismiss: () -> Unit,
) {
    var editing by remember { mutableStateOf<SmartShelf?>(null) }
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    fun apply(shelf: SmartShelf?) {
        onApply(shelf)
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        val draft = editing
        if (draft != null) {
            ShelfEditor(
                draft = draft,
                settings = settings,
                onCancel = { editing = null },
                onSave = { newShelf ->
                    onChange(settings.replace(draft.takeIf { it.name.isNotEmpty() }, newShelf))
                    if (newShelf == null) editing = null else apply(newShelf)
                },
            )
            return@ModalBottomSheet
        }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(MR.strings.meowmi_shelf_tools_title), style = MaterialTheme.typography.titleLarge)
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = settings.autoOrganize,
                    role = Role.Switch,
                    onValueChange = { onChange(settings.copy(autoOrganize = it)) },
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(MR.strings.meowmi_shelf_tools_auto), modifier = Modifier.weight(1f))
                Switch(checked = settings.autoOrganize, onCheckedChange = null)
            }
            if (settings.autoOrganize) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        MR.strings.meowmi_shelf_tools_planned to "planned",
                        MR.strings.meowmi_shelf_tools_reading to "reading",
                        MR.strings.meowmi_shelf_tools_caughtup to "caughtup",
                        MR.strings.meowmi_shelf_tools_completed to "completed",
                    ).forEach { (label, progress) ->
                        val shelf = SmartShelf(stringResource(label), "progress:$progress", automatic = true)
                        FilterChip(
                            selected = activeShelf == shelf,
                            onClick = { apply(shelf.takeUnless { it == activeShelf }) },
                            label = { Text(shelf.name) },
                            colors = meowmiFilterChipColors(),
                        )
                    }
                }
            }
            settings.saved.forEach { shelf ->
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        modifier = Modifier.weight(1f).clickable(role = Role.Button) { apply(shelf) }
                            .heightIn(min = 48.dp).padding(vertical = 4.dp),
                    ) {
                        Text(
                            shelf.name,
                            color = if (shelf == activeShelf) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            shelf.query,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { editing = shelf }) { Text(stringResource(MR.strings.action_edit)) }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { editing = SmartShelf("", searchQuery) }) {
                    Text(stringResource(MR.strings.meowmi_shelf_tools_new))
                }
                if (activeShelf != null) {
                    TextButton(onClick = { apply(null) }) {
                        Text(stringResource(MR.strings.meowmi_shelf_tools_clear))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShelfEditor(
    draft: SmartShelf,
    settings: SmartShelfSettings,
    onCancel: () -> Unit,
    onSave: (SmartShelf?) -> Unit,
) {
    var name by remember { mutableStateOf(draft.name) }
    var query by remember { mutableStateOf(draft.query) }
    var confirmDelete by remember { mutableStateOf(false) }
    val duplicate = settings.saved.any { it != draft && it.name.equals(name.trim(), ignoreCase = true) }
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val title = if (draft.name.isEmpty()) MR.strings.meowmi_shelf_tools_new else MR.strings.meowmi_shelf_tools_edit
        Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            singleLine = true,
            label = { Text(stringResource(MR.strings.meowmi_shelf_tools_name)) },
            isError = duplicate,
            supportingText = if (duplicate) {
                { Text(stringResource(MR.strings.meowmi_shelf_tools_duplicate)) }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(MR.strings.meowmi_shelf_tools_query)) },
            placeholder = { Text(stringResource(MR.strings.meowmi_shelf_tools_example)) },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("unread:>=10", "added:7d", "status:ongoing", "downloaded:true", "bookmarked:true").forEach { rule ->
                AssistChip(
                    onClick = { query = "${query.trim()} $rule".trim() },
                    label = { Text(rule) },
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = name.isNotBlank() && query.isNotBlank() && !duplicate,
                onClick = { onSave(SmartShelf(name.trim(), query.trim())) },
            ) {
                Text(stringResource(MR.strings.meowmi_shelf_tools_save))
            }
            TextButton(onClick = onCancel) { Text(stringResource(MR.strings.action_cancel)) }
            if (draft.name.isNotEmpty()) {
                TextButton(onClick = { confirmDelete = true }) {
                    Text(stringResource(MR.strings.action_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(MR.strings.meowmi_shelf_tools_delete)) },
            text = { Text(draft.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(onClick = { onSave(null) }) { Text(stringResource(MR.strings.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(MR.strings.action_cancel)) }
            },
        )
    }
}
