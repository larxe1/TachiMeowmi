package app.tachimeowmi.chapters

import kotlin.math.abs
import kotlin.math.roundToInt

object DecimalChapterFilter {
    private val DECIMAL_CHAPTER_NAME_REGEX =
        Regex("""\b(?:ch(?:apter|\.)?|ep(?:isode|\.)?)\s*\d+\.\d+\b""", RegexOption.IGNORE_CASE)

    fun isDecimalChapter(chapterNumber: Double, chapterName: String? = null): Boolean {
        if (chapterNumber.isFinite() && chapterNumber >= 0.0) {
            return abs(chapterNumber - chapterNumber.roundToInt()) > 1e-6
        }
        val name = chapterName?.trim().orEmpty()
        return name.isNotEmpty() && DECIMAL_CHAPTER_NAME_REGEX.containsMatchIn(name)
    }
}
