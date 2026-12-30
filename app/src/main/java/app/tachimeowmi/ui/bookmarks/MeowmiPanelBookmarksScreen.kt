package app.tachimeowmi.ui.bookmarks

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.tachimeowmi.data.MeowmiPanelBookmarkRepository
import app.tachimeowmi.data.PanelBookmarkRecord
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Image
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.EmptyScreen
import java.io.File

object MeowmiPanelBookmarksScreen : Screen() {

    @Composable
    override fun Content() {
        val viewModel = metroViewModel<MeowmiPanelBookmarksViewModel>()
        val access = viewModel.visibility.access()
        // Drop the previous filter, dialogs and gallery immediately when the Vault changes.
        key(access) {
            Gallery(viewModel, access)
        }
    }

    @Composable
    private fun Gallery(viewModel: MeowmiPanelBookmarksViewModel, access: NotebookAccess) {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val gallery by remember(viewModel, access) { viewModel.gallery(access) }
            .collectAsStateWithLifecycle(initialValue = BookmarkGallery())
        val collections = gallery.collections
        var filter by remember { mutableStateOf<String?>(null) }
        val selected = filter?.takeIf { it in collections.names }
        val items = remember(gallery, selected) { gallery.filtered(selected) }
        var pendingDelete by remember(gallery.items) { mutableStateOf<PanelBookmarkRecord?>(null) }
        var assigning by remember(gallery.items) { mutableStateOf<String?>(null) }
        var renaming by remember(gallery.items) { mutableStateOf(false) }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(R.string.meowmi_bookmarks_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            if (items.isEmpty()) {
                EmptyScreen(
                    message = stringResource(R.string.meowmi_bookmarks_empty),
                    modifier = Modifier.padding(contentPadding),
                )
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = contentPadding.calculateTopPadding() + 12.dp,
                        bottom = contentPadding.calculateBottomPadding() + 24.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (collections.names.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            CollectionFilters(
                                names = collections.names,
                                selected = selected,
                                onSelect = { filter = it },
                                onEdit = { renaming = true },
                            )
                        }
                    }
                    items(
                        items = items,
                        key = { it.bookmark.bookmarkId },
                    ) { item ->
                        PanelBookmarkGridCard(
                            item = item,
                            collection = collections.labels[item.bookmark.collectionKey],
                            onCollect = {
                                scope.launch {
                                    if (viewModel.visibility.visible(item.bookmark.mangaId, access)) {
                                        assigning = item.bookmark.collectionKey
                                    }
                                }
                            },
                            onClick = {
                                scope.launch {
                                    if (!viewModel.visibility.visible(item.bookmark.mangaId, access)) return@launch
                                    val intent = ReaderActivity.newIntent(
                                        context,
                                        item.bookmark.mangaId,
                                        item.bookmark.chapterId,
                                    )
                                    context.startActivity(intent)
                                }
                            },
                            onDeleteClick = { pendingDelete = item.bookmark },
                        )
                    }
                }
            }
        }

        val target = assigning
        if (target != null && gallery.items.any { it.bookmark.collectionKey == target }) {
            CollectionPicker(
                collections = collections,
                target = target,
                onAssign = { name ->
                    viewModel.update(access, collections, collections.assign(target, name))
                    assigning = null
                },
                onDismiss = { assigning = null },
            )
        }
        if (renaming && selected != null) {
            RenameCollection(
                collections = collections,
                selected = selected,
                onChange = { name ->
                    viewModel.update(access, collections, collections.rename(selected, name))
                    filter = name
                    renaming = false
                },
                onDismiss = { renaming = false },
            )
        }
        val targetToDelete = pendingDelete?.takeIf { panel -> items.any { it.bookmark == panel } }
        if (targetToDelete != null) {
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = {
                    Text(text = stringResource(R.string.meowmi_bookmarks_delete_title))
                },
                text = {
                    Text(text = stringResource(R.string.meowmi_bookmarks_delete_message))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            viewModel.deleteBookmark(access, targetToDelete, collections)
                            pendingDelete = null
                        },
                    ) {
                        Text(
                            text = stringResource(R.string.meowmi_bookmarks_delete_confirm),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDelete = null }) {
                        Text(text = stringResource(R.string.meowmi_bookmarks_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun PanelBookmarkGridCard(
    item: PanelBookmarkUiItem,
    collection: String?,
    onCollect: () -> Unit,
    onClick: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    val context = LocalContext.current
    val bookmark = item.bookmark
    val displayTitle = bookmark.mangaTitle?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.meowmi_bookmarks_untitled)
    val pageNumber = bookmark.pageIndex + 1
    val chapterMeta = bookmark.chapterTitle?.takeIf { it.isNotBlank() }?.let { chapterTitle ->
        stringResource(R.string.meowmi_bookmarks_page_meta, chapterTitle, pageNumber)
    } ?: stringResource(R.string.meowmi_bookmarks_page_only, pageNumber)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.75f)
                    .background(MaterialTheme.colorScheme.surfaceContainer),
            ) {
                val localFile = item.snapshotFile
                if (localFile != null) {
                    AsyncImage(
                        model = remember(localFile.path) {
                            ImageRequest.Builder(context)
                                .data(localFile)
                                .crossfade(true)
                                .build()
                        },
                        contentDescription = stringResource(R.string.meowmi_bookmarks_image_cd, displayTitle),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Rounded.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(28.dp),
                        )
                        Text(
                            text = stringResource(R.string.meowmi_bookmarks_missing_image),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                IconButton(
                    onClick = onDeleteClick,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(32.dp)
                        .background(Color.Black.copy(alpha = 0.56f), CircleShape),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.Delete,
                        contentDescription = stringResource(R.string.meowmi_bookmarks_delete_cd),
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = chapterMeta,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!bookmark.note.isNullOrBlank()) {
                    Text(
                        text = bookmark.note,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                CollectionButton(collection, onCollect)
            }
        }
    }
}

@Immutable
data class PanelBookmarkUiItem(
    val bookmark: PanelBookmarkRecord,
    val snapshotFile: File?,
)

internal data class BookmarkGallery(
    val items: List<PanelBookmarkUiItem> = emptyList(),
    val collections: BookmarkCollections = BookmarkCollections(emptyMap()),
) {
    fun filtered(name: String?) = if (name == null || name !in collections.names) {
        items
    } else {
        items.filter { collections.labels[it.bookmark.collectionKey] == name }
    }
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class MeowmiPanelBookmarksViewModel(
    private val panelBookmarkRepository: MeowmiPanelBookmarkRepository,
    context: Context,
) : ViewModel() {

    internal val visibility = NotebookVisibility(context)
    private val notebook = ReaderNotebook.local(context)
    private val revision = MutableStateFlow(0)

    internal fun gallery(access: NotebookAccess) = combine(
        panelBookmarkRepository.bookmarksFlow,
        revision,
        visibility.changes(access, panelBookmarkRepository.bookmarksFlow.value.firstOrNull()?.mangaId ?: 0L),
    ) { bookmarks, _, _ ->
        val visible = HashMap<Long, Boolean>()
        val items = bookmarks.mapNotNull { record ->
            if (!visible.getOrPut(record.mangaId) { visibility.visible(record.mangaId, access) }) {
                return@mapNotNull null
            }
            val file = record.snapshotPath
                ?.takeIf { it.isNotBlank() }
                ?.let(::File)
                ?.takeIf { it.exists() && it.isFile }
            PanelBookmarkUiItem(
                bookmark = record,
                snapshotFile = file,
            )
        }
        val collections = notebook.collections(items.map { it.bookmark.collectionKey })
        if (visibility.current(access)) BookmarkGallery(items, collections) else BookmarkGallery()
    }.flowOn(Dispatchers.IO)

    internal fun update(access: NotebookAccess, before: BookmarkCollections, after: BookmarkCollections) {
        viewModelScope.launch(Dispatchers.IO) {
            val changed = before.changesTo(after)
            val targets = panelBookmarkRepository.bookmarksFlow.value.filter { it.collectionKey in changed }
            if (targets.size != changed.size) return@launch
            if (targets.distinctBy { it.mangaId }.any { !visibility.visible(it.mangaId, access) }) return@launch
            if (!visibility.current(access)) return@launch
            notebook.update(before, after)
            revision.update { it + 1 }
        }
    }

    internal fun deleteBookmark(
        access: NotebookAccess,
        bookmark: PanelBookmarkRecord,
        collections: BookmarkCollections,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!visibility.visible(bookmark.mangaId, access)) return@launch
            panelBookmarkRepository.deleteBookmark(bookmark.bookmarkId)
            notebook.update(collections, collections.assign(bookmark.collectionKey, null))
        }
    }
}
