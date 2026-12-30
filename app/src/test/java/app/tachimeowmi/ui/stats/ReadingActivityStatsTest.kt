package app.tachimeowmi.ui.stats

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class ReadingActivityStatsTest {
    private val zone = ZoneId.of("Asia/Manila")
    private val today = LocalDate.of(2027, 1, 1)
    private val midnight = today.atStartOfDay(zone).toInstant().toEpochMilli()

    @Test
    fun `pausing while loading or pausing twice creates no incidental activity`() {
        val session = ReadingSession(zone)
        session.resume(0, midnight)
        assertTrue(session.drain(30_000, pause = true).isEmpty())
        session.page(35_000, midnight + 35_000, ready = true)
        assertTrue(session.drain(50_000, pause = true).isEmpty())
        session.resume(80_000, midnight + 80_000)
        assertEquals(mapOf(today to ReadingTotals(4_000)), session.drain(84_000, pause = true))
        assertTrue(session.drain(90_000, pause = true).isEmpty())
    }

    @Test
    fun `drains do not overlap or extend the deadline and real input starts a new interval`() {
        val session = ReadingSession(zone)
        session.resume(0, midnight)
        session.page(5_000, midnight + 5_000, ready = true)
        assertEquals(ReadingTotals(30_000), session.drain(35_000, pause = false)[today])
        assertEquals(ReadingTotals(90_000), session.drain(600_000, pause = false)[today])
        session.interaction(750_000, midnight + 750_000)
        assertEquals(today, session.page(750_000, midnight + 750_000, ready = true, completed = true))
        session.page(752_000, midnight + 752_000, ready = true)
        assertEquals(ReadingTotals(6_000), session.drain(756_000, pause = true)[today])
    }

    @Test
    fun `downloading and errors stop timing until the visible page is ready`() {
        val session = ReadingSession(zone)
        session.resume(0, midnight)
        assertNull(session.page(0, midnight, ready = false, completed = true))
        session.page(150_000, midnight + 150_000, ready = false)
        assertTrue(session.drain(200_000, pause = false).isEmpty())
        session.page(210_000, midnight + 210_000, ready = true)
        assertNull(session.page(220_000, midnight + 220_000, ready = false, completed = true))
        assertEquals(today, session.page(245_000, midnight + 245_000, ready = true, completed = true))
        assertEquals(ReadingTotals(15_000), session.drain(250_000, pause = true)[today])
    }

    @Test
    fun `unattended auto scroll and retries never rearm the foreground idle window`() {
        val session = ReadingSession(zone)
        session.resume(0, midnight)
        for (page in 0L..12L) {
            val elapsed = page * 20_000L
            assertNull(session.page(elapsed, midnight + elapsed, ready = true, completed = page == 12L))
        }
        session.page(250_000, midnight + 250_000, ready = false)
        session.page(260_000, midnight + 260_000, ready = true)
        assertEquals(ReadingTotals(120_000), session.drain(280_000, pause = false)[today])
        session.interaction(300_000, midnight + 300_000)
        assertEquals(ReadingTotals(10_000), session.drain(310_000, pause = true)[today])
    }

    @Test
    fun `local midnight splits time but completion belongs to the selected day only`() {
        val session = ReadingSession(zone)
        session.resume(0, midnight - 15_000)
        session.page(0, midnight - 15_000, ready = true)
        assertEquals(today, session.page(25_000, midnight + 10_000, ready = true, completed = true))
        val activity = session.drain(26_000, pause = true)
        assertEquals(ReadingTotals(15_000), activity[today.minusDays(1)])
        // Time saves cannot credit a completion before the chapter writer confirms it.
        assertEquals(ReadingTotals(11_000), activity[today])
    }

    @Test
    fun `monday week crosses years without moving activity into the wrong year`() {
        val stats = ReadingActivityStats.from(
            listOf(
                entry("2026-12-27", 300_000),
                entry("2026-12-28", 180_000),
                entry("2026-12-30", 10_000),
                entry("2026-12-31", 25_000),
                entry("2027-01-01", 15_000, 1),
                entry("2027-01-02", 80_000, 2),
            ),
            today,
        )
        assertEquals(ReadingTotals(230_000, 1), stats.week(today))
        assertEquals(ReadingTotals(15_000, 1), stats.month(YearMonth.from(today)))
        assertEquals(3, stats.currentStreak)
        assertEquals(2, stats.years.getValue(2026).bestStreak)
        assertEquals(1, stats.years.getValue(2027).activeDays)
        assertEquals(1, stats.years.getValue(2027).bestStreak)
    }

    @Test
    fun `year ranks by time and counts a shared reading day once`() {
        val stats = ReadingActivityStats.from(
            listOf(
                entry("2026-12-31", 1_800_000, 2, "North", listOf("Action", "action", " Travel ")),
                entry("2026-12-31", 900_000, 1, "South", listOf("Action")),
                entry("2026-12-30", 0, 1),
                entry("2027-01-01", 0),
            ),
            today,
        )
        val year = stats.years.getValue(2026)
        assertEquals(listOf("North" to 1_800_000L, "South" to 900_000L), year.series)
        assertEquals(listOf("Action" to 2_700_000L, "Travel" to 1_800_000L), year.genres)
        assertEquals(ReadingTotals(2_700_000, 3), stats.days[today.minusDays(1)])
        assertEquals(2, year.activeDays)
        assertEquals(2, stats.currentStreak)
        assertEquals(4.0, stats.days.getValue(today.minusDays(1)).chaptersPerHour)
        assertNull(stats.days.getValue(today.minusDays(2)).chaptersPerHour)
        assertTrue(today !in stats.days)
    }

    @Test
    fun `no legacy history fallback or stale streak across a blank day`() {
        val empty = ReadingActivityStats.from(emptyList(), today)
        assertTrue(empty.days.isEmpty())
        assertTrue(empty.years.isEmpty())
        assertEquals(YearMonth.from(today), empty.firstMonth)
        val stale = ReadingActivityStats.from(listOf(entry("2026-12-30", 50_000)), today)
        assertEquals(0, stale.currentStreak)
        assertNull(stale.years.getValue(2026).total.chaptersPerHour)
    }

    private fun entry(
        date: String,
        ms: Long,
        completed: Int = 0,
        title: String = "Series",
        genres: List<String> = emptyList(),
    ) = ReadingActivityStats.Entry(LocalDate.parse(date), title, genres, ReadingTotals(ms, completed))
}
