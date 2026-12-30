package app.tachimeowmi.ui.stats

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.MeowmiRowDivider
import eu.kanade.presentation.components.MeowmiSectionGroup
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.KeyboardArrowLeft
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

@Composable
internal fun ReadingActivityScreen(stats: ReadingActivityStats, goalMinutes: Int, onGoalChange: (Int) -> Unit) {
    var selectedDay by rememberSaveable(stats.today) { mutableLongStateOf(stats.today.toEpochDay()) }
    val date = LocalDate.ofEpochDay(selectedDay).coerceIn(stats.firstMonth.atDay(1), stats.today)
    val today = stats.days.getOrDefault(stats.today, ReadingTotals())
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 600.dp).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MeowmiSectionGroup(stringResource(MR.strings.meowmi_activity_title)) {
                ActivityLine(stringResource(MR.strings.meowmi_activity_today), duration(today.activeMs))
                DailyGoal(today.activeMs, goalMinutes, onGoalChange)
                ActivityLine(stringResource(MR.strings.meowmi_activity_streak), dayCount(stats.currentStreak))
                MeowmiRowDivider()
                ActivityCalendar(stats, date) { selectedDay = it.toEpochDay() }
                if (stats.days.isEmpty()) {
                    Text(
                        stringResource(MR.strings.meowmi_activity_empty),
                        Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (stats.days.isNotEmpty()) {
                YearReview(date.year, stats.years[date.year] ?: ReadingYear())
            }
        }
    }
}

@Composable
private fun DailyGoal(activeMs: Long, goal: Int, onChange: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(MR.strings.meowmi_activity_goal),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        GoalButton(increase = false, enabled = goal > 0) { onChange(goal - ReadingActivityStats.GOAL_STEP) }
        Text(
            if (goal == 0) {
                stringResource(MR.strings.meowmi_activity_off)
            } else {
                stringResource(MR.strings.meowmi_activity_minutes, goal)
            },
            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
        )
        GoalButton(increase = true, enabled = goal < ReadingActivityStats.MAX_GOAL) {
            onChange(goal + ReadingActivityStats.GOAL_STEP)
        }
    }
    if (goal > 0) {
        val fraction = (activeMs / (goal * 60_000f)).coerceIn(0f, 1f)
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(4.dp)
                .clip(MaterialTheme.shapes.extraSmall)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .progressSemantics(fraction),
        ) {
            Spacer(Modifier.fillMaxWidth(fraction).height(4.dp).background(MaterialTheme.colorScheme.primary))
        }
    }
}

@Composable
private fun GoalButton(increase: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(
        if (increase) MR.strings.meowmi_activity_goal_more else MR.strings.meowmi_activity_goal_less,
    )
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        val ink = LocalContentColor.current
        Canvas(Modifier.size(16.dp).semantics { contentDescription = description }) {
            drawLine(ink, Offset(0f, center.y), Offset(size.width, center.y), 2.dp.toPx())
            if (increase) drawLine(ink, Offset(center.x, 0f), Offset(center.x, size.height), 2.dp.toPx())
        }
    }
}

@Composable
private fun ActivityCalendar(stats: ReadingActivityStats, date: LocalDate, select: (LocalDate) -> Unit) {
    val month = YearMonth.from(date)
    val locale = Locale.getDefault()
    val totals = stats.days.getOrDefault(date, ReadingTotals())
    DateStepper(
        label = month.format(DateTimeFormatter.ofPattern("MMMM uuuu", locale)),
        canGoBack = month > stats.firstMonth,
        canGoForward = month < YearMonth.from(stats.today),
        months = true,
        onStep = { select(minOf(date.plusMonths(it), stats.today)) },
    )
    Row(Modifier.fillMaxWidth()) {
        DayOfWeek.values().forEach { day ->
            Text(
                day.getDisplayName(TextStyle.NARROW_STANDALONE, locale),
                Modifier.weight(1f),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
    // Below seven 48dp targets, leave day selection to the stepper rather than shrinking touch areas.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val touch = maxWidth >= 336.dp
        val offset = month.atDay(1).dayOfWeek.value - 1
        val rows = (offset + month.lengthOfMonth() + 6) / 7
        Column {
            repeat(rows) { row ->
                Row(Modifier.fillMaxWidth()) {
                    repeat(7) { column ->
                        val number = row * 7 + column - offset + 1
                        if (number in 1..month.lengthOfMonth()) {
                            val day = month.atDay(number)
                            DayCell(
                                modifier = Modifier.weight(1f),
                                day = day,
                                totals = stats.days[day],
                                chosen = day == date,
                                onClick = if (touch && day <= stats.today) ({ select(day) }) else null,
                                touch = touch,
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
    DateStepper(
        label = dayInfo(date.format(DateTimeFormatter.ofPattern("d MMM", locale)), totals),
        canGoBack = date > stats.firstMonth.atDay(1),
        canGoForward = date < stats.today,
        months = false,
        onStep = { select(date.plusDays(it)) },
    )
    MeowmiRowDivider()
    ActivityLine(stringResource(MR.strings.meowmi_activity_week), duration(stats.week(date).activeMs))
    ActivityLine(stringResource(MR.strings.meowmi_activity_month), duration(stats.month(month).activeMs))
    if (date != stats.today) {
        TextButton(onClick = { select(stats.today) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(MR.strings.meowmi_activity_today))
        }
    }
}

@Composable
private fun DayCell(
    modifier: Modifier,
    day: LocalDate,
    totals: ReadingTotals?,
    chosen: Boolean,
    onClick: (() -> Unit)?,
    touch: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val description = dayInfo(day.format(DateTimeFormatter.ofPattern("d MMMM uuuu")), totals ?: ReadingTotals())
    val fill = when {
        totals == null -> Color.Transparent
        totals.activeMs >= 30 * 60_000L -> colors.primary
        else -> colors.primaryContainer
    }
    val ink = when (fill) {
        colors.primary -> colors.onPrimary
        colors.primaryContainer -> colors.onPrimaryContainer
        else -> colors.onSurfaceVariant
    }
    val shape = MaterialTheme.shapes.small
    Box(
        modifier.heightIn(min = if (touch) 48.dp else 36.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics {
                contentDescription = description
                selected = chosen
            }
            .padding(4.dp)
            .then(if (chosen) Modifier.border(2.dp, colors.primary, shape) else Modifier)
            .padding(3.dp)
            .background(fill, shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            day.dayOfMonth.toString(),
            Modifier.clearAndSetSemantics {},
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = if (totals == null) FontWeight.Normal else FontWeight.Bold,
            color = ink,
        )
    }
}

@Suppress("DEPRECATION")
@Composable
private fun DateStepper(
    label: String,
    canGoBack: Boolean,
    canGoForward: Boolean,
    months: Boolean,
    onStep: (Long) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onStep(-1L) }, enabled = canGoBack, modifier = Modifier.size(48.dp)) {
            Icon(
                MaterialSymbols.Rounded.KeyboardArrowLeft,
                stringResource(
                    if (months) MR.strings.upcoming_calendar_prev else MR.strings.meowmi_activity_previous_day,
                ),
            )
        }
        Text(
            label,
            Modifier.weight(1f),
            textAlign = TextAlign.Center,
            style = if (months) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
        )
        IconButton(onClick = { onStep(1L) }, enabled = canGoForward, modifier = Modifier.size(48.dp)) {
            Icon(
                MaterialSymbols.Rounded.KeyboardArrowRight,
                stringResource(if (months) MR.strings.upcoming_calendar_next else MR.strings.meowmi_activity_next_day),
            )
        }
    }
}

@Composable
private fun YearReview(year: Int, review: ReadingYear) {
    MeowmiSectionGroup(stringResource(MR.strings.meowmi_activity_review, year)) {
        ActivityLine(stringResource(MR.strings.meowmi_activity_time), duration(review.total.activeMs))
        ActivityLine(stringResource(MR.strings.meowmi_activity_days), review.activeDays.toString())
        ActivityLine(stringResource(MR.strings.meowmi_activity_best), dayCount(review.bestStreak))
        ActivityLine(stringResource(MR.strings.meowmi_activity_completed), review.total.completed.toString())
        val rate = review.total.chaptersPerHour
        ActivityLine(
            stringResource(MR.strings.meowmi_activity_speed),
            if (rate == null) {
                stringResource(MR.strings.not_applicable)
            } else {
                stringResource(MR.strings.meowmi_activity_rate, "%.1f".format(Locale.getDefault(), rate))
            },
        )
        Ranking(stringResource(MR.strings.meowmi_activity_series), review.series)
        Ranking(stringResource(MR.strings.meowmi_activity_genres), review.genres)
    }
}

@Composable
private fun Ranking(label: String, rows: List<Pair<String, Long>>) {
    if (rows.isEmpty()) return
    MeowmiRowDivider()
    Text(
        label,
        Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp),
        style = MaterialTheme.typography.titleSmall,
    )
    rows.forEach { (name, time) -> ActivityLine(name, duration(time)) }
}

@Composable
private fun ActivityLine(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            label,
            Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(value, style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"))
    }
}

@Composable
private fun dayInfo(date: String, totals: ReadingTotals): String {
    return stringResource(MR.strings.meowmi_activity_day_info, date, duration(totals.activeMs), totals.completed)
}

@Composable
private fun dayCount(count: Int): String {
    return if (count == 1) {
        stringResource(MR.strings.meowmi_activity_day)
    } else {
        stringResource(MR.strings.meowmi_activity_day_count, count)
    }
}

@Composable
private fun duration(ms: Long): String {
    val minutes = ms / 60_000L
    return when {
        ms > 0 && minutes == 0L -> stringResource(MR.strings.meowmi_activity_brief)
        minutes < 60 -> stringResource(MR.strings.meowmi_activity_minutes, minutes.toInt())
        else -> stringResource(MR.strings.meowmi_activity_hour_minute, (minutes / 60).toInt(), (minutes % 60).toInt())
    }
}
