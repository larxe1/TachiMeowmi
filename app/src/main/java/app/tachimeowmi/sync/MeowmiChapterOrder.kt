package app.tachimeowmi.sync

/**
 * Rules for a chapter's position in a title's list.
 *
 * The phone numbers chapters from the latest one (0 = newest), taken from the source's own list. The
 * desktop engine numbers them from the first one (1 = oldest). A position is therefore only meaningful
 * on the device that made it, and a title holding a mix of both is listed out of order with false
 * "Missing chapters" gaps.
 */
object MeowmiChapterOrder {

    /**
     * The position to store for a chapter this phone already has when sync delivers [syncedOrder].
     * The phone's own position always wins: it came from the source, and the synced one may be in the
     * other device's numbering.
     */
    @Suppress("UNUSED_PARAMETER")
    fun orderForExistingChapter(ownOrder: Long, syncedOrder: Long): Long = ownOrder

    /**
     * True when two chapters of one title share a position. A list read from the source never has
     * that, so it marks a title whose positions were mixed by an earlier sync and needs its chapter
     * list read from the source again.
     */
    fun isScrambled(sourceOrders: Collection<Long>): Boolean {
        return sourceOrders.size > 1 && sourceOrders.toSet().size != sourceOrders.size
    }

    /**
     * True when a title's positions are not what a list read from the source always is: every number
     * from 0 up to one less than the chapter count, each used once.
     *
     * Besides two chapters sharing a position ([isScrambled]), this catches a title that carries the
     * desktop's numbering throughout (1 = first chapter, so no chapter sits at 0 and the list runs
     * backwards) and chapters added by sync beyond the end of the phone's own list. Reading the chapter
     * list from the source again rewrites every position.
     */
    fun needsRepair(sourceOrders: Collection<Long>): Boolean {
        if (sourceOrders.isEmpty()) return false
        val distinct = sourceOrders.toSet()
        return distinct.size != sourceOrders.size ||
            distinct.min() != 0L ||
            distinct.max() != sourceOrders.size - 1L
    }
}
