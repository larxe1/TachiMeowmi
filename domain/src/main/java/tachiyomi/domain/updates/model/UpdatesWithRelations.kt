package tachiyomi.domain.updates.model

import tachiyomi.domain.manga.model.MangaCover
import kotlin.time.Instant

data class UpdatesWithRelations(
    val mangaId: Long,
    val mangaTitle: String,
    val chapterId: Long,
    val chapterName: String,
    val scanlator: String?,
    val chapterUrl: String,
    val read: Boolean,
    val bookmark: Boolean,
    val lastPageRead: Int,
    val sourceId: Long,
    val dateFetch: Instant,
    val coverData: MangaCover,
    val dateUpload: Instant? = null,
    val chapterNumber: Double = -1.0,
) {
    val effectiveDate: Instant
        get() = dateUpload?.takeIf { it.toEpochMilliseconds() > 0L } ?: dateFetch
}
