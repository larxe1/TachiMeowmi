package app.tachimeowmi.ui.reader

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiReadCompletionTest {

    @Test
    fun `returns false when pageCount is zero or negative`() {
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 0, pageCount = 0) shouldBe false
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 1, pageCount = 0, advancingToNext = true) shouldBe false
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 0, pageCount = -5) shouldBe false
    }

    @Test
    fun `single page chapter counts as read at page zero or greater`() {
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = -1, pageCount = 1) shouldBe false
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 0, pageCount = 1) shouldBe true
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 0, pageCount = 1, advancingToNext = true) shouldBe true
    }

    @Test
    fun `multi page chapter counts as read starting at page two`() {
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = -1, pageCount = 10) shouldBe false
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 0, pageCount = 10) shouldBe false
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 1, pageCount = 10) shouldBe true
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 9, pageCount = 10) shouldBe true
    }

    @Test
    fun `advancing to next chapter counts page one as read for multi page chapter`() {
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = -1, pageCount = 10, advancingToNext = true) shouldBe false
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 0, pageCount = 10, advancingToNext = true) shouldBe true
        MeowmiReadCompletion.shouldCountAsRead(pageIndex = 4, pageCount = 10, advancingToNext = true) shouldBe true
    }

    @Test
    fun `resolveResumePage restores partially read page and restarts finished chapters at zero`() {
        MeowmiReadCompletion.resolveResumePage(requestedPage = 0, lastPageRead = 4, pageCount = 20) shouldBe 4
        MeowmiReadCompletion.resolveResumePage(requestedPage = 0, lastPageRead = 18, pageCount = 20) shouldBe 18
        MeowmiReadCompletion.resolveResumePage(requestedPage = 0, lastPageRead = 19, pageCount = 20) shouldBe 0
        MeowmiReadCompletion.resolveResumePage(requestedPage = 0, lastPageRead = 1, pageCount = 2) shouldBe 0
        MeowmiReadCompletion.resolveResumePage(requestedPage = 0, lastPageRead = 0, pageCount = 20) shouldBe 0
        MeowmiReadCompletion.resolveResumePage(requestedPage = 7, lastPageRead = 4, pageCount = 20) shouldBe 7
    }
}
