package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.online.HttpSource
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

/**
 * Pure download planner mapping each target `mangaId` to the `(sourceId, Chapter)` pairs to enqueue.
 *
 * - [DownloadMode.WATERFALL_FAILOVER] picks the highest-priority variant whose source is neither
 *   [SourceHealthStatus.DEAD] nor [SourceHealthStatus.THROTTLED], falling back to the best non-DEAD
 *   variant (and finally highest-priority available) if all sources are degraded.
 * - [DownloadMode.SPREAD_ANTI_THROTTLE] balances chapters evenly across available non-DEAD linked
 *   sources (preferring healthy sources) so bulk queues avoid hammering a single extension.
 */
fun planDownloadAssignments(
    chapters: List<UnifiedChapter>,
    healthMap: Map<Long, SourceHealthRecord>,
    mode: DownloadMode,
): Map<Long, List<Pair<Long, Chapter>>> {
    val assignments = LinkedHashMap<Long, MutableList<Pair<Long, Chapter>>>()
    val assignedCounts = mutableMapOf<Long, Int>()

    for (unified in chapters) {
        if (unified.isDownloadedAnywhere) continue
        val sortedVariants = unified.variants.sortedBy { it.priority }
        if (sortedVariants.isEmpty()) continue

        val chosen = when (mode) {
            DownloadMode.WATERFALL_FAILOVER -> selectWaterfallVariant(sortedVariants, healthMap)
            DownloadMode.SPREAD_ANTI_THROTTLE -> selectSpreadVariant(sortedVariants, healthMap, assignedCounts)
        }

        assignments.getOrPut(chosen.mangaId) { mutableListOf() }
            .add(chosen.sourceId to chosen.chapter)
        assignedCounts[chosen.sourceId] = (assignedCounts[chosen.sourceId] ?: 0) + 1
    }

    return assignments
}

private fun selectWaterfallVariant(
    sortedVariants: List<ChapterVariant>,
    healthMap: Map<Long, SourceHealthRecord>,
): ChapterVariant {
    return sortedVariants.firstOrNull { variant ->
        val status = healthMap[variant.sourceId]?.status
        status != SourceHealthStatus.DEAD && status != SourceHealthStatus.THROTTLED
    } ?: sortedVariants.firstOrNull { variant ->
        healthMap[variant.sourceId]?.status != SourceHealthStatus.DEAD
    } ?: sortedVariants.first()
}

private fun selectSpreadVariant(
    sortedVariants: List<ChapterVariant>,
    healthMap: Map<Long, SourceHealthRecord>,
    assignedCounts: Map<Long, Int>,
): ChapterVariant {
    val healthyPool = sortedVariants.filter { variant ->
        val status = healthMap[variant.sourceId]?.status
        status == null || status == SourceHealthStatus.HEALTHY
    }
    val nonThrottledPool = sortedVariants.filter { variant ->
        val status = healthMap[variant.sourceId]?.status
        status != SourceHealthStatus.DEAD && status != SourceHealthStatus.THROTTLED
    }
    val nonDeadPool = sortedVariants.filter { variant ->
        healthMap[variant.sourceId]?.status != SourceHealthStatus.DEAD
    }
    val candidatePool = when {
        healthyPool.isNotEmpty() -> healthyPool
        nonThrottledPool.isNotEmpty() -> nonThrottledPool
        nonDeadPool.isNotEmpty() -> nonDeadPool
        else -> sortedVariants
    }

    // Break ties by priority order (already sorted ascending) for deterministic round-robin spread.
    return candidatePool.minBy { variant -> assignedCounts[variant.sourceId] ?: 0 }
}

private data class FailoverKey(
    val workId: Long,
    val chapterNumber: Double,
)

@Inject
@SingleIn(AppScope::class)
class MeowmiDownloadOrchestrator(
    private val multiSourceRepository: MeowmiMultiSourceRepository,
    private val sourceHealthTracker: MeowmiSourceHealthTracker,
    private val downloadManager: DownloadManager,
    private val getManga: GetManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val sourceManager: SourceManager,
) {

    private val failoverLock = Any()
    private val attemptedFailoverSources = object : LinkedHashMap<FailoverKey, MutableSet<Long>>(
        64,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FailoverKey, MutableSet<Long>>?): Boolean {
            return size > MAX_FAILOVER_HISTORY_ENTRIES
        }
    }

    suspend fun downloadUnifiedChapters(
        primaryManga: Manga,
        chapters: List<UnifiedChapter>,
        mode: DownloadMode,
    ) {
        val plan = planDownloadAssignments(
            chapters = chapters,
            healthMap = sourceHealthTracker.healthFlow.value,
            mode = mode,
        )
        for ((targetMangaId, pairs) in plan) {
            val targetManga = if (targetMangaId == primaryManga.id) {
                primaryManga
            } else {
                getManga.await(targetMangaId) ?: continue
            }
            downloadManager.downloadChapters(targetManga, pairs.map { it.second })
        }
    }

    suspend fun tryEnqueueFailover(failedDownload: Download): Boolean {
        val chapterNumber = failedDownload.chapter.chapterNumber
        if (!failedDownload.chapter.isRecognizedNumber) return false

        val work = multiSourceRepository.getWorkForManga(failedDownload.manga.id) ?: return false
        val key = FailoverKey(workId = work.workId, chapterNumber = chapterNumber)

        val alreadyAttempted = synchronized(failoverLock) {
            attemptedFailoverSources.getOrPut(key) { mutableSetOf() }.apply {
                add(failedDownload.source.id)
            }.toSet()
        }

        val candidates = work.sources
            .sortedBy { it.priority }
            .filter { link ->
                link.sourceId != failedDownload.source.id &&
                    link.sourceId !in alreadyAttempted &&
                    sourceHealthTracker.getHealth(link.sourceId)?.status != SourceHealthStatus.DEAD
            }

        for (link in candidates) {
            if (sourceManager.get(link.sourceId) !is HttpSource) continue
            val backupManga = getManga.await(link.mangaId) ?: continue
            val backupChapter = getChaptersByMangaId.await(link.mangaId)
                .firstOrNull { it.isRecognizedNumber && it.chapterNumber == chapterNumber }
                ?: continue

            val alreadyDownloaded = downloadManager.isChapterDownloaded(
                chapterName = backupChapter.name,
                chapterScanlator = backupChapter.scanlator,
                chapterUrl = backupChapter.url,
                mangaTitle = backupManga.title,
                sourceId = backupManga.source,
            )
            if (alreadyDownloaded) return false

            synchronized(failoverLock) {
                attemptedFailoverSources.getOrPut(key) { mutableSetOf() }.add(link.sourceId)
            }
            downloadManager.downloadChapters(backupManga, listOf(backupChapter), autoStart = true)
            return true
        }

        return false
    }

    fun markDownloadSucceeded(mangaId: Long, chapterNumber: Double) {
        if (chapterNumber < 0.0) return
        val work = multiSourceRepository.getWorkForManga(mangaId) ?: return
        val key = FailoverKey(workId = work.workId, chapterNumber = chapterNumber)
        synchronized(failoverLock) {
            attemptedFailoverSources.remove(key)
        }
    }

    private companion object {
        const val MAX_FAILOVER_HISTORY_ENTRIES = 512
    }
}
