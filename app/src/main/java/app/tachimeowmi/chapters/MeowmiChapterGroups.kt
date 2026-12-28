package app.tachimeowmi.chapters

import tachiyomi.domain.chapter.model.Chapter

/**
 * Rules for titles where several translation groups upload the same chapter.
 *
 * Some sources list every group's upload as its own entry, so a title with 29 chapters and ten groups
 * arrives as close to 300 entries. These rules fold the uploads of one chapter into a single row and
 * decide which upload that row shows. The desktop app follows the same rules in
 * `desktop-webui/js/chapter-groups.js`; keep the two in step.
 */
object MeowmiChapterGroups {

    /** Per-title choice that turns folding off and lists every upload. */
    const val SHOW_EVERY_UPLOAD = "__all__"

    /** Per-title choice that folds uploads and lets the app pick the group. */
    const val BEST_AVAILABLE = ""

    data class Upload(
        val id: Long,
        val number: Double,
        val group: String?,
        val read: Boolean = false,
        val inProgress: Boolean = false,
        val bookmarked: Boolean = false,
        val downloaded: Boolean = false,
    )

    /** A translation group and how many of the title's chapters it has uploaded. */
    data class GroupInfo(val name: String, val chapters: Int)

    data class Arrangement(
        /** The uploads to list, in the order they were given. */
        val shownIds: List<Long>,
        /** For a row that stands for several uploads: every upload of that chapter, the shown one first. */
        val uploadsByShownId: Map<Long, List<Long>>,
        /** Named groups, the one with the most chapters first. */
        val groups: List<GroupInfo>,
        val uploadCount: Int,
        /** True when at least one chapter is uploaded by more than one group. */
        val hasGroupDuplicates: Boolean,
        /** True when uploads were folded, so [shownIds] is shorter than the input. */
        val folded: Boolean,
    )

    /**
     * Folds [uploads] into one row per chapter.
     *
     * Uploads are folded only when they share a recognized chapter number and every one of them comes
     * from a different group. Two uploads of one number by the same group (or two without a group) may
     * be different chapters, such as a numbering that restarts each season, so they are left alone.
     *
     * The upload shown for a chapter is, in order: [pinnedId] if it is one of them, one already read,
     * one partly read, one from the chosen group, one that is downloaded, one that is bookmarked, then
     * the group with the most chapters.
     *
     * @param choice [BEST_AVAILABLE], [SHOW_EVERY_UPLOAD], or the name of the preferred group.
     */
    fun arrange(uploads: List<Upload>, choice: String, pinnedId: Long? = null): Arrangement {
        val sets = foldableSets(uploads)
        val groups = groupInfo(uploads)
        if (sets.isEmpty() || choice == SHOW_EVERY_UPLOAD) {
            return Arrangement(
                shownIds = uploads.map { it.id },
                uploadsByShownId = emptyMap(),
                groups = groups,
                uploadCount = uploads.size,
                hasGroupDuplicates = sets.isNotEmpty(),
                folded = false,
            )
        }

        val preferred = choice.trim()
        val rankByGroup = groupRanks(uploads)
        val order = compareBy<Upload>(
            { if (it.id == pinnedId) 0 else 1 },
            { if (it.read) 0 else 1 },
            { if (it.inProgress) 0 else 1 },
            { if (preferred.isNotEmpty() && groupKey(it.group) == preferred) 0 else 1 },
            { if (it.downloaded) 0 else 1 },
            { if (it.bookmarked) 0 else 1 },
            { rankByGroup[groupKey(it.group)] ?: Int.MAX_VALUE },
            { it.id },
        )

        val hiddenIds = HashSet<Long>()
        val uploadsByShownId = HashMap<Long, List<Long>>()
        for (set in sets) {
            val sorted = set.sortedWith(order)
            uploadsByShownId[sorted.first().id] = sorted.map { it.id }
            sorted.drop(1).forEach { hiddenIds.add(it.id) }
        }
        return Arrangement(
            shownIds = uploads.mapNotNull { upload -> upload.id.takeIf { it !in hiddenIds } },
            uploadsByShownId = uploadsByShownId,
            groups = groups,
            uploadCount = uploads.size,
            hasGroupDuplicates = true,
            folded = true,
        )
    }

    /** The uploads [arrange] folds away: every upload of a folded chapter except the one shown for it. */
    fun hiddenIds(uploads: List<Upload>, choice: String, pinnedId: Long? = null): Set<Long> {
        val arrangement = arrange(uploads, choice, pinnedId)
        if (!arrangement.folded) return emptySet()
        val shownIds = arrangement.shownIds.toHashSet()
        return uploads.mapNotNullTo(HashSet()) { upload -> upload.id.takeIf { it !in shownIds } }
    }

    /**
     * Of the uploads just added to a title ([addedIds]), the ones that are new chapters to the reader, and
     * so worth announcing and downloading. [uploads] is every upload of the title, the added ones included.
     *
     * An added upload that is not folded with others is always new. Of a folded chapter only the upload
     * shown for it counts, and only when the chapter itself is new: either no upload of it was listed
     * before, or the added upload is from the group chosen for the title, which the reader asked to follow.
     * Another group's later upload of a chapter that was already listed is not a new chapter.
     */
    fun newChapterIds(uploads: List<Upload>, addedIds: Set<Long>, choice: String): Set<Long> {
        if (choice == SHOW_EVERY_UPLOAD) return addedIds
        val arrangement = arrange(uploads, choice)
        if (!arrangement.folded) return addedIds

        val preferred = choice.trim()
        val groupById = uploads.associate { it.id to groupKey(it.group) }
        val newIds = addedIds.toHashSet()
        for ((shownId, idsOfChapter) in arrangement.uploadsByShownId) {
            if (idsOfChapter.none { it in addedIds }) continue
            newIds.removeAll(idsOfChapter.toSet())
            if (shownId !in addedIds) continue
            val chapterIsNew = idsOfChapter.all { it in addedIds }
            val fromChosenGroup = preferred.isNotEmpty() && groupById[shownId] == preferred
            if (chapterIsNew || fromChosenGroup) newIds.add(shownId)
        }
        return newIds
    }

    /**
     * The other uploads of the chapter [id] belongs to, or nothing when that chapter is not folded.
     * Marking a chapter read or unread applies to these too, so a hidden upload never lingers as unread.
     */
    fun otherUploadsOfSameChapter(uploads: List<Upload>, id: Long): List<Long> {
        val set = foldableSets(uploads).firstOrNull { set -> set.any { it.id == id } } ?: return emptyList()
        return set.mapNotNull { upload -> upload.id.takeIf { it != id } }
    }

    /**
     * Unread uploads of chapters that were already read in another group's upload. Marking these read
     * keeps unread counts and "next chapter" from pointing at a chapter the reader has finished.
     */
    fun unreadUploadsOfReadChapters(uploads: List<Upload>): List<Long> {
        return foldableSets(uploads)
            .filter { set -> set.any { it.read } }
            .flatMap { set -> set.filterNot { it.read }.map { it.id } }
    }

    /**
     * True when a newly listed upload is another group's version of a chapter that is already read:
     * [existing] holds a read upload with the same number, and none from the new upload's own group.
     */
    fun isNewUploadOfReadChapter(existing: List<Upload>, number: Double, group: String?): Boolean {
        if (number < 0.0) return false
        val sameNumber = existing.filter { it.number == number }
        if (sameNumber.none { it.read }) return false
        val key = groupKey(group)
        val keys = sameNumber.map { groupKey(it.group) }
        return key !in keys && keys.toSet().size == keys.size
    }

    private fun groupKey(group: String?): String = group?.trim().orEmpty()

    private fun foldableSets(uploads: List<Upload>): List<List<Upload>> {
        return uploads
            .filter { it.number >= 0.0 }
            .groupBy { it.number }
            .values
            .filter { set -> set.size > 1 && set.map { groupKey(it.group) }.toSet().size == set.size }
    }

    private fun coverageByGroup(uploads: List<Upload>): Map<String, Int> {
        return uploads
            .filter { it.number >= 0.0 }
            .groupBy { groupKey(it.group) }
            .mapValues { (_, list) -> list.map { it.number }.toSet().size }
    }

    private fun groupInfo(uploads: List<Upload>): List<GroupInfo> {
        return coverageByGroup(uploads)
            .filterKeys { it.isNotEmpty() }
            .map { (name, chapters) -> GroupInfo(name, chapters) }
            .sortedWith(
                compareByDescending<GroupInfo> { it.chapters }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.name },
            )
    }

    /** Position of each group when the app picks: most chapters first, then by name. */
    private fun groupRanks(uploads: List<Upload>): Map<String, Int> {
        val coverage = coverageByGroup(uploads)
        return uploads
            .map { groupKey(it.group) }
            .distinct()
            .sortedWith(
                compareByDescending<String> { coverage[it] ?: 0 }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it }
                    .thenBy { it },
            )
            .withIndex()
            .associate { (index, key) -> key to index }
    }
}

fun Chapter.toGroupUpload(downloaded: Boolean = false) = MeowmiChapterGroups.Upload(
    id = id,
    number = chapterNumber,
    group = scanlator,
    read = read,
    inProgress = !read && lastPageRead > 0,
    bookmarked = bookmark,
    downloaded = downloaded,
)
