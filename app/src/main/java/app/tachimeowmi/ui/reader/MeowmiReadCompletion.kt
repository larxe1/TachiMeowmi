package app.tachimeowmi.ui.reader

object MeowmiReadCompletion {
    fun shouldCountAsRead(
        pageIndex: Int,
        pageCount: Int,
        advancingToNext: Boolean = false,
    ): Boolean {
        if (pageCount <= 0) return false
        if (pageCount == 1) return pageIndex >= 0
        if (advancingToNext) return pageIndex >= 0
        return pageIndex >= 1
    }

    fun resolveResumePage(
        requestedPage: Int,
        lastPageRead: Int,
        pageCount: Int,
    ): Int {
        if (requestedPage == 0 && lastPageRead in 1 until (pageCount - 1)) {
            return lastPageRead
        }
        return requestedPage
    }
}
