package app.tachimeowmi.ui.bookmarks

import android.content.Context
import app.tachimeowmi.data.PanelBookmarkRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph

internal const val NOTE_LIMIT = 4000
internal const val COLLECTION_LIMIT = 60

internal data class ChapterKey(
    val mangaId: Long,
    val chapterId: Long,
    val sourceId: Long,
    val mangaUrl: String,
    val chapterUrl: String,
) {
    val valid get() = mangaId > 0 && chapterId > 0 && mangaUrl.isNotBlank() && chapterUrl.isNotBlank()

    // Row IDs can change or be recycled on refresh. Preserve exact source URLs and frame the
    // variable-length manga URL so delimiters inside either URL cannot alias another chapter.
    val key get() = "note:v2:$sourceId:${mangaUrl.length}:$mangaUrl$chapterUrl"
}

// Include the timestamp so a reused row ID cannot inherit an old assignment after a restore.
internal val PanelBookmarkRecord.collectionKey get() = "panel:$bookmarkId:$createdAt"

internal data class BookmarkCollections(val labels: Map<String, String>) {
    val names = labels.values.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

    fun changesTo(after: BookmarkCollections) = (labels.keys + after.labels.keys)
        .filter { labels[it] != after.labels[it] }
        .associateWith { after.labels[it] }

    fun accepts(name: String, original: String? = null): Boolean =
        name.trim().length in 1..COLLECTION_LIMIT &&
            names.none { it != original && it.equals(name.trim(), ignoreCase = true) }

    fun assign(key: String, name: String?): BookmarkCollections {
        if (name == null) return BookmarkCollections(labels - key)
        val clean = name.trim()
        if (clean.length !in 1..COLLECTION_LIMIT) return this
        val existing = names.firstOrNull { it.equals(clean, ignoreCase = true) }
        return BookmarkCollections(labels + (key to (existing ?: clean)))
    }

    fun rename(original: String, name: String?): BookmarkCollections {
        if (name != null && !accepts(name, original)) return this
        return BookmarkCollections(
            if (name == null) {
                labels.filterValues { it != original }
            } else {
                labels.mapValues { (_, label) -> if (label == original) name.trim() else label }
            },
        )
    }
}

/** Read only keys belonging to the visible gallery. Never enumerate notes or hidden collections. */
internal class ReaderNotebook(
    private val read: (String) -> String?,
    private val write: (Map<String, String?>) -> Unit,
) {
    fun note(chapter: ChapterKey): String? = if (chapter.valid) read(chapter.key) else null

    fun saveNote(chapter: ChapterKey, text: String?) {
        val clean = text?.trim()
        if (!chapter.valid || (clean != null && clean.length !in 1..NOTE_LIMIT)) return
        write(mapOf(chapter.key to clean))
    }

    fun collections(visibleKeys: List<String>): BookmarkCollections =
        BookmarkCollections(visibleKeys.mapNotNull { key -> read(key)?.let { key to it } }.toMap())

    fun update(before: BookmarkCollections, after: BookmarkCollections) {
        val changes = before.changesTo(after)
        if (changes.isNotEmpty()) write(changes)
    }

    companion object {
        fun local(context: Context): ReaderNotebook {
            val app = context.applicationContext
            val preferences by lazy { app.getSharedPreferences("meowmi_reader_notebook", Context.MODE_PRIVATE) }
            return ReaderNotebook(
                read = { preferences.getString(it, null) },
                write = { changes ->
                    val editor = preferences.edit()
                    changes.forEach { (key, value) ->
                        if (value == null) editor.remove(key) else editor.putString(key, value)
                    }
                    editor.apply()
                },
            )
        }
    }
}

internal data class NotebookAccess(val unlocked: Boolean, val hidden: Set<Long>)

internal class NotebookVisibility(context: Context) {
    private val graph = context.appGraph
    val unlocked = graph.meowmiVaultController.isUnlocked
    val hidden = graph.meowmiShelfRepository.hiddenCategoryIdsFlow

    fun current(access: NotebookAccess) = access.unlocked == unlocked.value && access.hidden == hidden.value

    fun changes(access: NotebookAccess, mangaId: Long): Flow<Unit> {
        if (access.unlocked || access.hidden.isEmpty()) return flowOf(Unit)
        // SQLDelight invalidates this join on every manga_category or category mutation, even
        // when this particular row is unchanged. One observer covers the whole gallery; do not
        // distinctUntilChanged the query result before checking the source and primary manga.
        return combine(
            graph.getCategories.subscribe(mangaId),
            graph.meowmiMultiSourceRepository.worksFlow,
        ) { _, _ -> Unit }.flowOn(Dispatchers.IO)
    }

    suspend fun visible(mangaId: Long, access: NotebookAccess): Boolean {
        if (!current(access)) return false
        if (access.unlocked || access.hidden.isEmpty()) return true
        return withContext(Dispatchers.IO) {
            val primaryId = graph.meowmiMultiSourceRepository.getWorkForManga(mangaId)?.primaryMangaId ?: mangaId
            graph.getCategories.await(primaryId).none { it.id in access.hidden } &&
                (primaryId == mangaId || graph.getCategories.await(mangaId).none { it.id in access.hidden }) &&
                current(access)
        }
    }
}
