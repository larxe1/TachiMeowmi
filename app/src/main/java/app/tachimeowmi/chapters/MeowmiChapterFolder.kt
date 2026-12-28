package app.tachimeowmi.chapters

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadManager
import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository

/**
 * Applies the [MeowmiChapterGroups] rules outside the manga screen, so that the Updates list, "continue
 * reading", library downloads and the check for new chapters all see one row per chapter, and the same
 * upload of it that the manga screen shows.
 *
 * The library's unread count follows the same rule inside the database, in `libraryView.sq`.
 */
@Inject
class MeowmiChapterFolder(
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val downloadManager: DownloadManager,
) {

    /** What is needed of a title to tell which of its chapters are downloaded. */
    data class Title(val mangaId: Long, val title: String, val sourceId: Long)

    /** The group chosen for a title: empty to let the app pick, `__all__` for every upload, or a group's name. */
    suspend fun choice(mangaId: Long): String = mangaRepository.getChapterGroupChoice(mangaId)

    fun choiceAsFlow(mangaId: Long): Flow<String> = mangaRepository.getChapterGroupChoiceAsFlow(mangaId)

    /** Stores the choice with the current time, which settles whose choice wins when devices sync. */
    suspend fun setChoice(mangaId: Long, choice: String) {
        mangaRepository.setChapterGroupChoice(mangaId, choice, System.currentTimeMillis())
    }

    /** Ids of the uploads that are folded away on the given titles. */
    suspend fun hiddenUploadIds(titles: Collection<Title>): Set<Long> {
        val titleById = titles.associateBy { it.mangaId }
        if (titleById.isEmpty()) return emptySet()
        // Most titles list each chapter once, and those are settled without reading their chapters
        val mangaIds = mangaRepository.getMangaIdsWithRepeatedChapterNumbers(titleById.keys.toList()).toList()
        if (mangaIds.isEmpty()) return emptySet()

        val choices = mangaRepository.getChapterGroupChoicesByMangaIds(mangaIds)
        val excludedGroups = mangaRepository.getExcludedScanlatorsByMangaIds(mangaIds)
        val chapters = chapterRepository.getChaptersByMangaIds(mangaIds)
        val hiddenIds = HashSet<Long>()
        for (mangaId in mangaIds) {
            val choice = choices[mangaId]?.choice.orEmpty()
            if (choice == MeowmiChapterGroups.SHOW_EVERY_UPLOAD) continue
            val excluded = excludedGroups[mangaId].orEmpty().toHashSet()
            val listed = chapters[mangaId].orEmpty().filterNot { it.scanlator in excluded }
            hiddenIds += MeowmiChapterGroups.hiddenIds(listed.toUploads(titleById.getValue(mangaId)), choice)
        }
        return hiddenIds
    }

    /**
     * Of [chapters], which all belong to [manga], the ones that are not folded away.
     *
     * [current] is the chapter being read or resumed. It always stays, and with no group chosen for the
     * title its group is followed where that group has the chapter, as the reader does.
     */
    suspend fun shown(manga: Manga, chapters: List<Chapter>, current: Chapter? = null): List<Chapter> {
        if (chapters.isEmpty()) return chapters
        val choice = mangaRepository.getChapterGroupChoice(manga.id)
        if (choice == MeowmiChapterGroups.SHOW_EVERY_UPLOAD) return chapters
        val listed = chapterRepository.getChapterByMangaId(manga.id, applyScanlatorFilter = true)
            // A chapter opened from History or Updates may be from a group the reader excluded
            .let { listed -> if (current == null || listed.any { it.id == current.id }) listed else listed + current }
        val hiddenIds = MeowmiChapterGroups.hiddenIds(
            uploads = listed.toUploads(manga.toTitle()),
            choice = choice.ifEmpty { current?.scanlator?.trim().orEmpty() },
            pinnedId = current?.id,
        )
        return if (hiddenIds.isEmpty()) chapters else chapters.filterNot { it.id in hiddenIds }
    }

    /**
     * The chapters to continue a title with, as `GetNextChapters` lists them, without the uploads that are
     * folded away. [fromChapterId] is the chapter last read, where that is known.
     */
    suspend fun shownNext(chapters: List<Chapter>, fromChapterId: Long? = null): List<Chapter> {
        val mangaId = chapters.firstOrNull()?.mangaId ?: return chapters
        val manga = mangaRepository.getMangaById(mangaId)
        val current = fromChapterId?.let { chapterRepository.getChapterById(it) }
        return shown(manga, chapters, current)
    }

    /**
     * Of the chapters a refresh just [added] to [manga], the ones that are new chapters to the reader:
     * several groups' uploads of one chapter are one new chapter, and another group's upload of a chapter
     * that was already listed is none.
     */
    suspend fun newChapters(manga: Manga, added: List<Chapter>): List<Chapter> {
        if (added.isEmpty()) return added
        val listed = chapterRepository.getChapterByMangaId(manga.id, applyScanlatorFilter = true)
        val newIds = MeowmiChapterGroups.newChapterIds(
            uploads = listed.toUploads(manga.toTitle()),
            addedIds = added.mapTo(HashSet()) { it.id },
            choice = mangaRepository.getChapterGroupChoice(manga.id),
        )
        return added.filter { it.id in newIds }
    }

    /**
     * The other translation groups' uploads of [chapters], which all belong to the title [mangaId]. Marking
     * a chapter read or unread applies to these as well.
     */
    suspend fun otherUploads(mangaId: Long, chapters: List<Chapter>): List<Chapter> {
        if (chapters.isEmpty()) return emptyList()
        val choice = mangaRepository.getChapterGroupChoice(mangaId)
        if (choice == MeowmiChapterGroups.SHOW_EVERY_UPLOAD) return emptyList()
        val listed = chapterRepository.getChapterByMangaId(mangaId, applyScanlatorFilter = true)
        val uploads = listed.map { it.toGroupUpload() }
        val givenIds = chapters.mapTo(HashSet()) { it.id }
        val otherIds = givenIds
            .flatMapTo(HashSet()) { MeowmiChapterGroups.otherUploadsOfSameChapter(uploads, it) }
            .minus(givenIds)
        return listed.filter { it.id in otherIds }
    }

    /** Which uploads are downloaded only matters where a chapter number is listed more than once. */
    private fun List<Chapter>.toUploads(title: Title): List<MeowmiChapterGroups.Upload> {
        val repeatedNumbers = groupingBy { it.chapterNumber }.eachCount().filterValues { it > 1 }.keys
        return map { chapter ->
            chapter.toGroupUpload(
                downloaded = chapter.chapterNumber in repeatedNumbers &&
                    downloadManager.isChapterDownloaded(
                        chapter.name,
                        chapter.scanlator,
                        chapter.url,
                        title.title,
                        title.sourceId,
                    ),
            )
        }
    }

    private fun Manga.toTitle() = Title(mangaId = id, title = title, sourceId = source)
}
