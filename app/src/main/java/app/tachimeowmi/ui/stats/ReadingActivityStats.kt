package app.tachimeowmi.ui.stats

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

data class ReadingTotals(val activeMs: Long = 0, val completed: Int = 0) {
    operator fun plus(other: ReadingTotals) = ReadingTotals(activeMs + other.activeMs, completed + other.completed)

    val chaptersPerHour: Double?
        get() = if (activeMs > 0 && completed > 0) completed * 3_600_000.0 / activeMs else null
}

/**
 * Reader callbacks and chapter switches run on different dispatchers. Drain each interval exactly once,
 * before any history writes suspend. Wall time locates the day; only elapsed time measures duration.
 */
internal class ReadingSession(private val zone: ZoneId = ZoneId.systemDefault()) {
    private val pending = mutableMapOf<LocalDate, ReadingTotals>()
    private var resumed = false
    private var pageVisible = false
    private var awaitingFirstPage = true
    private var start = 0L
    private var deadline = 0L
    private var wallStart = 0L

    @Synchronized
    fun resume(elapsed: Long, wallMs: Long) {
        if (resumed) return
        resumed = true
        interaction(elapsed, wallMs)
    }

    // The first readable page after resume or real input gets a fresh window. Page changes from
    // auto-scroll, preloading, retries and chapter switches cannot renew the deadline themselves.
    @Synchronized
    fun interaction(elapsed: Long, wallMs: Long) {
        if (!resumed) return
        if (pageVisible) accrue(elapsed)
        awaitingFirstPage = !pageVisible
        if (pageVisible) {
            start = elapsed
            wallStart = wallMs
            deadline = elapsed + 120_000L
        }
    }

    @Synchronized
    fun page(elapsed: Long, wallMs: Long, ready: Boolean, completed: Boolean = false): LocalDate? {
        if (resumed && pageVisible) accrue(elapsed)
        pageVisible = ready
        if (!resumed || !ready) return null
        start = elapsed
        wallStart = wallMs
        if (awaitingFirstPage) {
            deadline = elapsed + 120_000L
            awaitingFirstPage = false
        }
        // The activity writer verifies the chapter persisted before crediting a completion.
        if (!completed || elapsed >= deadline) return null
        return Instant.ofEpochMilli(wallMs).atZone(zone).toLocalDate()
    }

    private fun accrue(elapsed: Long) {
        var remaining = minOf(elapsed, deadline) - start
        while (remaining > 0) {
            val date = Instant.ofEpochMilli(wallStart).atZone(zone).toLocalDate()
            val midnight = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val delta = minOf(midnight - wallStart, remaining)
            pending[date] = pending.getOrDefault(date, ReadingTotals()) + ReadingTotals(activeMs = delta)
            wallStart += delta
            start += delta
            remaining -= delta
        }
    }

    @Synchronized
    fun drain(elapsed: Long, pause: Boolean): Map<LocalDate, ReadingTotals> {
        if (resumed && pageVisible) accrue(elapsed)
        if (pause) resumed = false
        return pending.toMap().also { pending.clear() }
    }
}

data class ReadingYear(
    val total: ReadingTotals = ReadingTotals(),
    val activeDays: Int = 0,
    val bestStreak: Int = 0,
    val series: List<Pair<String, Long>> = emptyList(),
    val genres: List<Pair<String, Long>> = emptyList(),
)

/** Only actual, dated activity goes into this view, never cumulative chapter history. */
class ReadingActivityStats private constructor(
    val today: LocalDate,
    val days: Map<LocalDate, ReadingTotals>,
    val years: Map<Int, ReadingYear>,
    val currentStreak: Int,
) {
    val firstMonth: YearMonth = YearMonth.from(days.keys.firstOrNull() ?: today)

    fun week(date: LocalDate): ReadingTotals {
        val monday = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return (0L..6L).fold(ReadingTotals()) { sum, offset ->
            sum + days.getOrDefault(monday.plusDays(offset), ReadingTotals())
        }
    }

    fun month(month: YearMonth): ReadingTotals {
        return (1..month.lengthOfMonth()).fold(ReadingTotals()) { sum, day ->
            sum + days.getOrDefault(month.atDay(day), ReadingTotals())
        }
    }

    data class Entry(val date: LocalDate, val title: String, val genres: List<String>, val totals: ReadingTotals)

    companion object {
        const val DEFAULT_GOAL = 20
        const val MAX_GOAL = 180
        const val GOAL_STEP = 5

        fun from(entries: List<Entry>, today: LocalDate): ReadingActivityStats {
            val valid = entries.filter {
                it.date <= today && it.totals.activeMs >= 0 && it.totals.completed >= 0 &&
                    (it.totals.activeMs > 0 || it.totals.completed > 0)
            }
            val days = valid.groupingBy { it.date }
                .fold(ReadingTotals()) { sum, entry -> sum + entry.totals }
                .toSortedMap()
            val years = valid.groupBy { it.date.year }.mapValues { (_, rows) ->
                val dates = rows.map { it.date }.toSortedSet()
                var run = 0
                var best = 0
                for (date in dates) {
                    run = if (date.minusDays(1) in dates) run + 1 else 1
                    best = maxOf(best, run)
                }
                ReadingYear(
                    total = rows.fold(ReadingTotals()) { sum, row -> sum + row.totals },
                    activeDays = dates.size,
                    bestStreak = best,
                    series = rank(rows) { listOf(it.title) },
                    genres = rank(rows) { it.genres },
                )
            }
            var day = if (today in days) today else today.minusDays(1)
            var streak = 0
            while (day in days) {
                streak++
                day = day.minusDays(1)
            }
            return ReadingActivityStats(today, days, years, streak)
        }

        private fun rank(rows: List<Entry>, labels: (Entry) -> List<String>): List<Pair<String, Long>> {
            val names = mutableMapOf<String, String>()
            val times = mutableMapOf<String, Long>()
            for (row in rows) {
                if (row.totals.activeMs == 0L) continue
                labels(row).map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.forEach {
                    val key = it.lowercase()
                    names.putIfAbsent(key, it)
                    times[key] = times.getOrDefault(key, 0L) + row.totals.activeMs
                }
            }
            return times.toList()
                .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
                .take(5)
                .map { (key, time) -> names.getValue(key) to time }
        }
    }
}
