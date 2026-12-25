package app.tachimeowmi.data

import tachiyomi.domain.chapter.model.Chapter

enum class ShelfKind { READING, PLAN_TO_READ, COMPLETED, ON_HOLD, COLLECTION }
enum class DownloadMode { WATERFALL_FAILOVER, SPREAD_ANTI_THROTTLE }
enum class SourceHealthStatus { HEALTHY, CLOUDFLARE, THROTTLED, DEAD }
enum class UpdateScope { READING, ALL_ACTIVE, EVERYTHING }

data class ShelfCategoryMeta(
    val categoryId: Long,
    val shelfKind: ShelfKind,
    val isHiddenVault: Boolean,
)

data class WorkSourceLink(
    val workId: Long,
    val mangaId: Long,
    val sourceId: Long,
    val priority: Int,
)

data class UnifiedWork(
    val workId: Long,
    val primaryMangaId: Long,
    val downloadMode: DownloadMode,
    val checkAllSources: Boolean,
    val sources: List<WorkSourceLink>,
)

data class ChapterVariant(
    val mangaId: Long,
    val sourceId: Long,
    val chapter: Chapter,
    val isDownloaded: Boolean,
    val priority: Int,
)

data class UnifiedChapter(
    val key: String,
    val chapterNumber: Double,
    val displayChapter: Chapter,
    val activeSourceId: Long,
    val activeMangaId: Long,
    val isDownloadedAnywhere: Boolean,
    val downloadedMangaId: Long?,
    val downloadedChapterId: Long?,
    val downloadedSourceId: Long?,
    val variants: List<ChapterVariant>,
)

data class SourceHealthRecord(
    val sourceId: Long,
    val status: SourceHealthStatus,
    val consecutiveFailures: Int = 0,
    val lastError: String? = null,
    val avgSpeedKbps: Int = 0,
    val lastCheckedAt: Long = 0L,
    val lastSuccessAt: Long = 0L,
)

data class UpdateRunFailure(
    val mangaId: Long,
    val mangaTitle: String,
    val sourceId: Long,
    val sourceName: String,
    val reason: String,
    val isCloudflare: Boolean,
)

data class UpdateRunState(
    val isRunning: Boolean = false,
    val scope: UpdateScope = UpdateScope.READING,
    val completed: Int = 0,
    val total: Int = 0,
    val newChaptersFound: Int = 0,
    val skippedCount: Int = 0,
    val lastCompletedAt: Long = 0L,
    val failures: List<UpdateRunFailure> = emptyList(),
)
