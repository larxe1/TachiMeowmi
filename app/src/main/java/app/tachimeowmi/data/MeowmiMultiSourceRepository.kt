package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.UpsertTrack
import kotlin.time.Clock

@Inject
@SingleIn(AppScope::class)
class MeowmiMultiSourceRepository(
    private val database: MeowmiMetaDatabase,
    private val getManga: GetManga,
    private val updateManga: UpdateManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val updateChapter: UpdateChapter,
    private val getCategories: GetCategories,
    private val setMangaCategories: SetMangaCategories,
    private val getTracks: GetTracks,
    private val upsertTrack: UpsertTrack,
    private val getHistory: GetHistory,
    private val upsertHistory: UpsertHistory,
    private val coverCache: CoverCache,
) {
    private val mutationMutex = Mutex()

    private val _worksFlow = MutableStateFlow(database.getAllWorks())
    val worksFlow: StateFlow<Map<Long, UnifiedWork>> = _worksFlow.asStateFlow()

    fun getWorkForManga(mangaId: Long): UnifiedWork? {
        return _worksFlow.value.values.firstOrNull { work ->
            work.primaryMangaId == mangaId || work.sources.any { it.mangaId == mangaId }
        }
    }

    fun getOrderedLinksForManga(mangaId: Long): List<WorkSourceLink> {
        return getWorkForManga(mangaId)?.sources?.sortedBy { it.priority }.orEmpty()
    }

    suspend fun linkSource(
        primaryMangaId: Long,
        secondaryMangaId: Long,
        secondarySourceId: Long,
    ): UnifiedWork = mutationMutex.withLock {
        val primaryManga = getManga.await(primaryMangaId)
        val existingWork = database.getWorkByMangaId(primaryMangaId)
        val work = existingWork ?: database.createWork(
            primaryMangaId = primaryMangaId,
            primarySourceId = primaryManga?.source ?: 0L,
        )

        if (secondaryMangaId == primaryMangaId) {
            refreshWorks()
            return@withLock database.getWorkById(work.workId) ?: work
        }

        // If secondary was previously attached to a different work, detach it cleanly without deleting downloads.
        val previousSecondaryWork = database.getWorkByMangaId(secondaryMangaId)
        if (previousSecondaryWork != null && previousSecondaryWork.workId != work.workId) {
            unlinkSourceLocked(previousSecondaryWork.workId, secondaryMangaId)
        }

        val currentWork = database.getWorkById(work.workId) ?: work
        val existingLink = currentWork.sources.firstOrNull { it.mangaId == secondaryMangaId }
        if (existingLink == null) {
            val nextPriority = (currentWork.sources.maxOfOrNull { it.priority } ?: -1) + 1
            database.upsertWorkSourceLink(
                WorkSourceLink(
                    workId = currentWork.workId,
                    mangaId = secondaryMangaId,
                    sourceId = secondarySourceId,
                    priority = nextPriority,
                ),
            )
        } else if (existingLink.sourceId != secondarySourceId) {
            database.upsertWorkSourceLink(existingLink.copy(sourceId = secondarySourceId))
        }

        // Secondary manga stays non-favorite so the library never shows duplicate cards; downloads stay untouched.
        if (secondaryMangaId != currentWork.primaryMangaId) {
            val secondaryManga = getManga.await(secondaryMangaId)
            if (secondaryManga?.favorite == true) {
                updateManga.await(
                    MangaUpdate(secondaryMangaId) {
                        favoriteAt = null
                    },
                )
            }
        }

        // Immediately mirror already-read / bookmarked chapter progress between primary and secondary.
        mirrorChapterProgressBidirectionally(
            firstMangaId = currentWork.primaryMangaId,
            secondMangaId = secondaryMangaId,
        )

        refreshWorks()
        database.getWorkById(currentWork.workId) ?: currentWork
    }

    suspend fun unlinkSource(workId: Long, mangaId: Long) = mutationMutex.withLock {
        unlinkSourceLocked(workId, mangaId)
        refreshWorks()
    }

    suspend fun reorderSources(workId: Long, orderedMangaIds: List<Long>): UnifiedWork? = mutationMutex.withLock {
        val work = database.getWorkById(workId) ?: return@withLock null
        val existingIds = work.sources.map { it.mangaId }.toSet()
        val sanitizedOrder = buildList {
            for (id in orderedMangaIds) {
                if (id in existingIds && id !in this) {
                    add(id)
                }
            }
            for (link in work.sources.sortedBy { it.priority }) {
                if (link.mangaId !in this) {
                    add(link.mangaId)
                }
            }
        }
        if (sanitizedOrder.isEmpty()) return@withLock work

        val newPrimaryMangaId = sanitizedOrder.first()
        if (newPrimaryMangaId != work.primaryMangaId) {
            promotePrimaryLosslessly(
                oldPrimaryMangaId = work.primaryMangaId,
                newPrimaryMangaId = newPrimaryMangaId,
            )
        }

        database.updateWorkPrimaryAndPriorities(
            workId = workId,
            primaryMangaId = newPrimaryMangaId,
            orderedMangaIds = sanitizedOrder,
        )
        refreshWorks()
        database.getWorkById(workId)
    }

    suspend fun setDownloadMode(workId: Long, mode: DownloadMode) = mutationMutex.withLock {
        database.updateWorkDownloadMode(workId, mode)
        refreshWorks()
    }

    suspend fun setCheckAllSources(workId: Long, enabled: Boolean) = mutationMutex.withLock {
        database.updateWorkCheckAllSources(workId, enabled)
        refreshWorks()
    }

    suspend fun syncReadProgressAcrossWork(
        sourceMangaId: Long,
        chapterNumber: Double,
        read: Boolean,
        lastPageRead: Long,
        bookmark: Boolean? = null,
    ) {
        if (chapterNumber < 0.0) return
        val work = getWorkForManga(sourceMangaId) ?: return
        val targetLastPage = lastPageRead.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val normalizedTarget = normalizeChapterNumber(chapterNumber)

        for (link in work.sources) {
            if (link.mangaId == sourceMangaId) continue
            val siblingChapters = getChaptersByMangaId.await(link.mangaId)
            val updates = siblingChapters.mapNotNull { sibling ->
                if (!sibling.isRecognizedNumber) return@mapNotNull null
                if (normalizeChapterNumber(sibling.chapterNumber) != normalizedTarget) return@mapNotNull null
                val targetBookmark = bookmark ?: sibling.bookmark
                if (
                    sibling.read == read &&
                    sibling.lastPageRead == targetLastPage &&
                    sibling.bookmark == targetBookmark
                ) {
                    return@mapNotNull null
                }
                ChapterUpdate(sibling.id) {
                    this.read = read
                    this.lastPageRead = targetLastPage
                    if (bookmark != null) {
                        this.bookmark = bookmark
                    }
                }
            }
            if (updates.isNotEmpty()) {
                updateChapter.awaitAll(updates)
            }
        }
    }

    private suspend fun unlinkSourceLocked(workId: Long, mangaId: Long) {
        val work = database.getWorkById(workId) ?: return
        val remaining = work.sources
            .filterNot { it.mangaId == mangaId }
            .sortedBy { it.priority }

        if (remaining.isEmpty()) {
            database.deleteWork(workId)
            return
        }

        if (work.primaryMangaId == mangaId) {
            val nextPrimaryId = remaining.first().mangaId
            promotePrimaryLosslessly(
                oldPrimaryMangaId = mangaId,
                newPrimaryMangaId = nextPrimaryId,
            )
            database.updateWorkPrimaryAndPriorities(
                workId = workId,
                primaryMangaId = nextPrimaryId,
                orderedMangaIds = remaining.map { it.mangaId },
            )
        }

        database.deleteWorkSourceLink(workId, mangaId)

        val updatedPrimary = if (work.primaryMangaId == mangaId) remaining.first().mangaId else work.primaryMangaId
        database.updateWorkPrimaryAndPriorities(
            workId = workId,
            primaryMangaId = updatedPrimary,
            orderedMangaIds = remaining.map { it.mangaId },
        )
    }

    /**
     * Lossless Non-Destructive Promotion: promotes [newPrimaryMangaId] to #1 while keeping
     * [oldPrimaryMangaId] linked as a secondary source (`favorite = false`) with 100% of its
     * downloaded chapters untouched on disk.
     */
    private suspend fun promotePrimaryLosslessly(
        oldPrimaryMangaId: Long,
        newPrimaryMangaId: Long,
    ) {
        val oldPrimary = getManga.await(oldPrimaryMangaId) ?: return
        val newPrimary = getManga.await(newPrimaryMangaId) ?: return

        // 1. Copy categories
        val categoryIds = getCategories.await(oldPrimary.id).map { it.id }
        if (categoryIds.isNotEmpty()) {
            setMangaCategories.await(newPrimary.id, categoryIds)
        }

        // 2. Copy tracks non-destructively (TrackRepository.upsert keys by (mangaId, trackerId))
        val oldTracks = getTracks.await(oldPrimary.id)
        if (oldTracks.isNotEmpty()) {
            val copiedTracks = oldTracks.map { track ->
                track.copy(id = 0L, mangaId = newPrimary.id)
            }
            upsertTrack.awaitAll(copiedTracks)
        }

        // 3. Copy custom cover if present on old primary
        if (coverCache.hasCustomCover(oldPrimary.id) && !coverCache.hasCustomCover(newPrimary.id)) {
            val customCoverFile = coverCache.getCustomCoverFile(oldPrimary.id)
            if (customCoverFile.exists()) {
                customCoverFile.inputStream().use { stream ->
                    coverCache.setCustomCoverToCache(newPrimary, stream)
                }
            }
        }

        // 4. Mirror read, lastPageRead, bookmark across matching chapter numbers
        mirrorChapterProgressBidirectionally(
            firstMangaId = oldPrimary.id,
            secondMangaId = newPrimary.id,
        )

        // 5. Mirror latest HistoryUpdate entries across matching chapter numbers
        val oldChaptersById = getChaptersByMangaId.await(oldPrimary.id).associateBy { it.id }
        val newChaptersByNumber = getChaptersByMangaId.await(newPrimary.id)
            .filter { it.isRecognizedNumber }
            .groupBy { normalizeChapterNumber(it.chapterNumber) }
        val oldHistory = getHistory.await(oldPrimary.id)
        for (history in oldHistory) {
            val readAt = history.readAt ?: continue
            val oldChapter = oldChaptersById[history.chapterId] ?: continue
            if (!oldChapter.isRecognizedNumber) continue
            val matchingNewChapter = newChaptersByNumber[normalizeChapterNumber(oldChapter.chapterNumber)]
                ?.firstOrNull()
                ?: continue
            upsertHistory.await(
                HistoryUpdate(
                    chapterId = matchingNewChapter.id,
                    readAt = readAt,
                    sessionReadDuration = history.readDuration,
                ),
            )
        }

        // 6. Promote new primary (preserving earliest favoriteAt, flags, notes) and demote old primary to favorite=false
        val preservedFavoriteAt = listOfNotNull(oldPrimary.favoriteAt, newPrimary.favoriteAt).minOrNull()
            ?: Clock.System.now()
        val oldPrimaryUpdate = MangaUpdate(oldPrimary.id) {
            favoriteAt = null
        }
        val newPrimaryUpdate = MangaUpdate(newPrimary.id) {
            favoriteAt = preservedFavoriteAt
            viewerFlags = oldPrimary.viewerFlags
            chapterFlags = oldPrimary.chapterFlags
            notes = oldPrimary.notes.ifBlank { newPrimary.notes }
        }
        updateManga.awaitAll(listOf(oldPrimaryUpdate, newPrimaryUpdate))
    }

    private suspend fun mirrorChapterProgressBidirectionally(
        firstMangaId: Long,
        secondMangaId: Long,
    ) {
        val firstChapters = getChaptersByMangaId.await(firstMangaId)
        val secondChapters = getChaptersByMangaId.await(secondMangaId)
        if (firstChapters.isEmpty() || secondChapters.isEmpty()) return

        val firstByNumber = firstChapters
            .filter { it.isRecognizedNumber }
            .groupBy { normalizeChapterNumber(it.chapterNumber) }
        val secondByNumber = secondChapters
            .filter { it.isRecognizedNumber }
            .groupBy { normalizeChapterNumber(it.chapterNumber) }

        val updates = mutableListOf<ChapterUpdate>()
        val commonNumbers = firstByNumber.keys.intersect(secondByNumber.keys)
        for (number in commonNumbers) {
            val firstGroup = firstByNumber[number].orEmpty()
            val secondGroup = secondByNumber[number].orEmpty()
            val all = firstGroup + secondGroup
            val mergedRead = all.any { it.read }
            val mergedBookmark = all.any { it.bookmark }
            val mergedLastPage = all.maxOf { it.lastPageRead }

            for (chapter in all) {
                if (
                    chapter.read != mergedRead ||
                    chapter.bookmark != mergedBookmark ||
                    chapter.lastPageRead != mergedLastPage
                ) {
                    updates.add(
                        ChapterUpdate(chapter.id) {
                            read = mergedRead
                            bookmark = mergedBookmark
                            lastPageRead = mergedLastPage
                        },
                    )
                }
            }
        }
        if (updates.isNotEmpty()) {
            updateChapter.awaitAll(updates)
        }
    }

    private fun refreshWorks() {
        _worksFlow.value = database.getAllWorks()
    }

    companion object {
        /**
         * Pure chapter-merging engine across linked sources.
         *
         * - Recognized chapters (`chapterNumber >= 0.0`) are grouped by exact chapter number (so
         *   `12.0`, `12.1`, `12.2`, and `12.5` stay distinct while matching numbers across sources
         *   merge into one [UnifiedChapter]).
         * - Within each recognized group, any downloaded variant wins (highest-priority downloaded
         *   variant first), otherwise the highest-priority source variant wins.
         * - Unrecognized chapters (`chapterNumber < 0.0`) are preserved as distinct entries tagged
         *   with their sourceId so nothing silently disappears.
         */
        fun mergeChapters(
            orderedLinks: List<WorkSourceLink>,
            chaptersByMangaId: Map<Long, List<Chapter>>,
            downloadedChapterIdsByMangaId: Map<Long, Set<Long>> = emptyMap(),
        ): List<UnifiedChapter> {
            val sortedLinks = orderedLinks.sortedBy { it.priority }
            val recognizedGroups = LinkedHashMap<Double, MutableList<ChapterVariant>>()
            val unrecognizedEntries = mutableListOf<UnifiedChapter>()

            for (link in sortedLinks) {
                val downloadedIds = downloadedChapterIdsByMangaId[link.mangaId].orEmpty()
                val chapters = chaptersByMangaId[link.mangaId].orEmpty()
                for (chapter in chapters) {
                    val variant = ChapterVariant(
                        mangaId = link.mangaId,
                        sourceId = link.sourceId,
                        chapter = chapter,
                        isDownloaded = chapter.id in downloadedIds,
                        priority = link.priority,
                    )
                    if (chapter.chapterNumber >= 0.0) {
                        val canonicalNumber = normalizeChapterNumber(chapter.chapterNumber)
                        recognizedGroups.getOrPut(canonicalNumber) { mutableListOf() }.add(variant)
                    } else {
                        unrecognizedEntries.add(
                            UnifiedChapter(
                                key = "raw:${variant.sourceId}:${variant.mangaId}:${chapter.id}",
                                chapterNumber = chapter.chapterNumber,
                                displayChapter = chapter,
                                activeSourceId = variant.sourceId,
                                activeMangaId = variant.mangaId,
                                isDownloadedAnywhere = variant.isDownloaded,
                                downloadedMangaId = variant.mangaId.takeIf { variant.isDownloaded },
                                downloadedChapterId = chapter.id.takeIf { variant.isDownloaded },
                                downloadedSourceId = variant.sourceId.takeIf { variant.isDownloaded },
                                variants = listOf(variant),
                            ),
                        )
                    }
                }
            }

            val mergedRecognized = recognizedGroups.entries
                .sortedByDescending { it.key }
                .map { (number, variants) ->
                    val sortedVariants = variants.sortedWith(
                        compareBy<ChapterVariant>({ it.priority }, { it.chapter.sourceOrder }, { it.chapter.id }),
                    )
                    val downloadedVariant = sortedVariants.firstOrNull { it.isDownloaded }
                    val chosen = downloadedVariant ?: sortedVariants.first()

                    UnifiedChapter(
                        key = "num:$number",
                        chapterNumber = number,
                        displayChapter = chosen.chapter,
                        activeSourceId = chosen.sourceId,
                        activeMangaId = chosen.mangaId,
                        isDownloadedAnywhere = downloadedVariant != null,
                        downloadedMangaId = downloadedVariant?.mangaId,
                        downloadedChapterId = downloadedVariant?.chapter?.id,
                        downloadedSourceId = downloadedVariant?.sourceId,
                        variants = sortedVariants,
                    )
                }

            val sortedUnrecognized = unrecognizedEntries.sortedWith(
                compareBy<UnifiedChapter>(
                    { it.variants.first().priority },
                    { it.displayChapter.sourceOrder },
                    { it.displayChapter.id },
                ),
            )

            return mergedRecognized + sortedUnrecognized
        }

        private fun normalizeChapterNumber(number: Double): Double {
            return if (number == 0.0) 0.0 else number
        }
    }
}
