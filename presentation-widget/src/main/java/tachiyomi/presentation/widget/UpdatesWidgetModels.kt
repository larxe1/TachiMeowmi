package tachiyomi.presentation.widget

import android.graphics.Bitmap
import tachiyomi.domain.updates.model.UpdatesWithRelations

data class UpdatesWidgetEntry(
    val mangaId: Long,
    val mangaTitle: String,
    val chapterNames: List<String>,
    val totalUpdatedChapters: Int,
    val latestFetchEpochMs: Long,
    val cover: Bitmap? = null,
)

private class MutableWidgetEntry(
    val mangaId: Long,
    val mangaTitle: String,
    var latestFetchEpochMs: Long,
) {
    val seenChapterIds = mutableSetOf<Long>()
    val seenChapterNames = mutableSetOf<String>()
    val chapterNames = mutableListOf<String>()
}

fun groupUpdatesForWidget(
    updates: List<UpdatesWithRelations>,
    maxSeries: Int = 20,
    maxChaptersPerSeries: Int = 4,
): List<UpdatesWidgetEntry> {
    if (updates.isEmpty() || maxSeries <= 0) {
        return emptyList()
    }

    val chapterLimit = maxChaptersPerSeries.coerceAtLeast(0)
    val grouped = LinkedHashMap<Long, MutableWidgetEntry>()

    for (entry in updates) {
        val existing = grouped[entry.mangaId]
        val fetchEpochMs = entry.dateFetch.toEpochMilliseconds()
        val target = if (existing != null) {
            if (fetchEpochMs > existing.latestFetchEpochMs) {
                existing.latestFetchEpochMs = fetchEpochMs
            }
            existing
        } else {
            if (grouped.size >= maxSeries) {
                continue
            }
            MutableWidgetEntry(
                mangaId = entry.mangaId,
                mangaTitle = entry.mangaTitle,
                latestFetchEpochMs = fetchEpochMs,
            ).also { grouped[entry.mangaId] = it }
        }

        if (target.seenChapterIds.add(entry.chapterId)) {
            val normalizedName = entry.chapterName.trim()
            if (
                normalizedName.isNotEmpty() &&
                target.chapterNames.size < chapterLimit &&
                target.seenChapterNames.add(normalizedName)
            ) {
                target.chapterNames.add(normalizedName)
            }
        }
    }

    return grouped.values.map { item ->
        UpdatesWidgetEntry(
            mangaId = item.mangaId,
            mangaTitle = item.mangaTitle,
            chapterNames = item.chapterNames.toList(),
            totalUpdatedChapters = item.seenChapterIds.size,
            latestFetchEpochMs = item.latestFetchEpochMs,
        )
    }
}

fun formatChapterCountLabel(count: Int): String {
    return if (count == 1) "1 new chapter" else "$count new chapters"
}
