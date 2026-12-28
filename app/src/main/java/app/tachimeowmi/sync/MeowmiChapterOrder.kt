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
}
