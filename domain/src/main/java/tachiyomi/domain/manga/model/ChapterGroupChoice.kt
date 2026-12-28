package tachiyomi.domain.manga.model

/**
 * TachiMeowmi: which translation group's uploads an entry shows when several groups upload the same
 * chapter, and when that was chosen. The values of [choice] are defined by the app's MeowmiChapterGroups
 * rules: empty lets the app pick, `__all__` lists every upload, anything else names the preferred group.
 */
data class ChapterGroupChoice(
    val choice: String,
    val updatedAt: Long,
)
