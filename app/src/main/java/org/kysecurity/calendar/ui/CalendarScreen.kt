package org.kysecurity.calendar.ui

import android.text.format.DateFormat
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.view.CalendarLayout
import org.kysecurity.calendar.core.view.DayItems
import org.kysecurity.calendar.core.view.Occurrence
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale

/**
 * The views of design §1.1, in picker order, plus the work week (Monday to Friday, owner
 * 2026-12-21). The agenda is the primary accessible view (§10).
 */
enum class CalendarView(val label: Int) {
    MONTH(R.string.view_month),
    WEEK(R.string.view_week),
    WORK_WEEK(R.string.view_work_week),
    DAY(R.string.view_day),
    AGENDA(R.string.view_agenda),
}

/** How far each view moves with Previous and Next, and how long the agenda runs. */
internal fun step(view: CalendarView, anchor: LocalDate, forward: Boolean): LocalDate {
    val n = if (forward) 1L else -1L
    return when (view) {
        CalendarView.MONTH -> anchor.plusMonths(n)
        CalendarView.WEEK, CalendarView.WORK_WEEK -> anchor.plusWeeks(n)
        CalendarView.DAY -> anchor.plusDays(n)
        CalendarView.AGENDA -> anchor.plusDays(n * AGENDA_DAYS)
    }
}

internal const val AGENDA_DAYS = 14

/** The days a time-grid view shows for [anchor]: Week's seven, Work week's five, Day's one. */
internal fun visibleDays(view: CalendarView, anchor: LocalDate, firstDay: java.time.DayOfWeek): List<LocalDate> = when (view) {
    CalendarView.WEEK -> CalendarLayout.week(anchor, firstDay)
    CalendarView.WORK_WEEK -> CalendarLayout.workWeek(anchor, firstDay)
    CalendarView.DAY, CalendarView.MONTH, CalendarView.AGENDA -> listOf(anchor)
}

private val HOUR_HEIGHT = 56.dp

/** Everything a label needs from the device: locale, 24-hour setting and the translated words. */
private class LabelContext(val zone: ZoneId, val locale: Locale, val use24Hour: Boolean, val words: CalendarLayout.Words) {
    fun label(o: Occurrence, date: LocalDate) = CalendarLayout.spokenLabel(o, date, zone, locale, use24Hour, words)
}

@Composable
fun CalendarScreen(
    occurrences: List<Occurrence>,
    today: LocalDate,
    zone: ZoneId,
    header: @Composable () -> Unit,
    onNewEvent: ((LocalDate) -> Unit)? = null,
    onNewTask: ((LocalDate) -> Unit)? = null,
) {
    // Saved by name, so adding a view never reopens another one after the state is restored.
    var viewName by rememberSaveable { mutableStateOf(CalendarView.AGENDA.name) }
    val view = viewFor(viewName)
    var anchorDay by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    val anchor = LocalDate.ofEpochDay(anchorDay)
    val locale = LocalConfiguration.current.locales[0]
    val firstDay = remember(locale) { WeekFields.of(locale).firstDayOfWeek }
    val labels = LabelContext(
        zone, locale, DateFormat.is24HourFormat(LocalContext.current),
        CalendarLayout.Words(
            stringResource(R.string.event_all_day),
            stringResource(R.string.event_time_range),
            stringResource(R.string.event_calendar),
        ),
    )
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            header()
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { anchorDay = step(view, anchor, false).toEpochDay() }) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.nav_previous))
                }
                Text(
                    title(view, anchor, firstDay, locale),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).semantics { heading() },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { anchorDay = today.toEpochDay() }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.nav_today))
                }
                if (onNewEvent != null && onNewTask != null) {
                    // One "New" button with a menu keeps the bar to five targets on narrow phones.
                    var menu by rememberSaveable { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menu = true }, modifier = Modifier.testTag("new-item")) {
                            Icon(Icons.Filled.Add, stringResource(R.string.new_item))
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.new_item_event)) },
                                onClick = { menu = false; onNewEvent(anchor) },
                                modifier = Modifier.testTag("new-event"),
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.new_item_task)) },
                                onClick = { menu = false; onNewTask(anchor) },
                                modifier = Modifier.testTag("new-task"),
                            )
                        }
                    }
                } else if (onNewEvent != null) {
                    IconButton(onClick = { onNewEvent(anchor) }, modifier = Modifier.testTag("new-event")) {
                        Icon(Icons.Filled.Add, stringResource(R.string.editor_new_event))
                    }
                }
                IconButton(onClick = { anchorDay = step(view, anchor, true).toEpochDay() }) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.nav_next))
                }
            }
            ViewSwitcher(view) { viewName = it.name }
            HorizontalDivider()
            when (view) {
                CalendarView.MONTH -> MonthView(anchor, today, firstDay, occurrences, labels) { day ->
                    anchorDay = day.toEpochDay()
                    viewName = CalendarView.DAY.name
                }
                CalendarView.WEEK, CalendarView.WORK_WEEK, CalendarView.DAY ->
                    TimeGrid(visibleDays(view, anchor, firstDay), today, occurrences, labels)
                CalendarView.AGENDA -> AgendaView(CalendarLayout.agenda(anchor, AGENDA_DAYS, zone, occurrences), labels)
            }
        }
    }
}

/** A saved view name, read strictly: anything unknown opens the agenda. */
internal fun viewFor(name: String): CalendarView =
    CalendarView.entries.firstOrNull { it.name == name } ?: CalendarView.AGENDA

private fun title(view: CalendarView, anchor: LocalDate, firstDay: java.time.DayOfWeek, locale: Locale): String = when (view) {
    CalendarView.MONTH -> DateTimeFormatter.ofPattern("LLLL yyyy", locale).format(YearMonth.from(anchor))
    CalendarView.WEEK, CalendarView.WORK_WEEK -> visibleDays(view, anchor, firstDay).let { w ->
        val f = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
        "${f.format(w.first())} – ${f.format(w.last())}"
    }
    CalendarView.DAY, CalendarView.AGENDA -> DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(anchor)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ViewSwitcher(selected: CalendarView, onSelect: (CalendarView) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        CalendarView.entries.forEachIndexed { i, v ->
            SegmentedButton(
                selected = v == selected,
                onClick = { onSelect(v) },
                shape = SegmentedButtonDefaults.itemShape(i, CalendarView.entries.size),
                modifier = Modifier.heightIn(min = 48.dp).testTag("view-${v.name}"),
                // Five views share a phone's width: the fill marks the chosen one, so the check
                // icon's room goes to the label, which may take two lines at large font scales.
                icon = {},
            ) { Text(stringResource(v.label), maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center) }
        }
    }
}

@Composable
private fun MonthView(
    anchor: LocalDate,
    today: LocalDate,
    firstDay: java.time.DayOfWeek,
    occurrences: List<Occurrence>,
    labels: LabelContext,
    onOpenDay: (LocalDate) -> Unit,
) {
    val month = YearMonth.from(anchor)
    val weeks = remember(month, firstDay) { CalendarLayout.monthGrid(month, firstDay) }
    val dayLabel = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(labels.locale)
    Column(Modifier.fillMaxSize().padding(4.dp)) {
        Row(Modifier.fillMaxWidth()) {
            weeks.first().forEach { d ->
                Text(
                    d.dayOfWeek.getDisplayName(TextStyle.SHORT, labels.locale),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).padding(4.dp).clearAndSetSemantics { },
                )
            }
        }
        weeks.forEach { week ->
            Row(Modifier.fillMaxWidth().weight(1f)) {
                week.forEach { d ->
                    val items = CalendarLayout.on(d, labels.zone, occurrences)
                    val all = items.allDay + items.timed
                    val inMonth = YearMonth.from(d) == month
                    val spoken = pluralStringResource(R.plurals.month_day_events, all.size, dayLabel.format(d), all.size)
                    Column(
                        Modifier.weight(1f).fillMaxHeight().padding(1.dp)
                            .border(
                                width = if (d == today) 2.dp else 0.5.dp,
                                color = if (d == today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                shape = RoundedCornerShape(4.dp),
                            )
                            .clickable(role = Role.Button) { onOpenDay(d) }
                            .clearAndSetSemantics { contentDescription = spoken; role = Role.Button; testTag = "day-$d" }
                            .padding(2.dp),
                    ) {
                        Text(
                            d.dayOfMonth.toString(),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (inMonth) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        all.take(2).forEach { o ->
                            Text(o.title, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (all.size > 2) {
                            Text(
                                stringResource(R.string.month_more, all.size - 2),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The week, work week and day views: an all-day row, then a 24-hour grid with each event as one node (§10). */
@Composable
private fun TimeGrid(days: List<LocalDate>, today: LocalDate, occurrences: List<Occurrence>, labels: LabelContext) {
    val items = days.map { CalendarLayout.on(it, labels.zone, occurrences) }
    val hourLabel = DateTimeFormatter.ofPattern(if (labels.use24Hour) "HH:mm" else "h a", labels.locale)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.width(52.dp))
            items.forEach { day ->
                Column(Modifier.weight(1f).padding(1.dp)) {
                    Text(
                        if (days.size > 1) "${day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, labels.locale)} ${day.date.dayOfMonth}" else "",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (day.date == today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clearAndSetSemantics { },
                    )
                    day.allDay.forEach { o -> EventBlock(o, labels.label(o, day.date), Modifier.fillMaxWidth().heightIn(min = 48.dp)) }
                }
            }
        }
        HorizontalDivider()
        val scroll = rememberScrollState(initial = with(LocalDensity.current) { (HOUR_HEIGHT * 8).roundToPx() })
        Row(Modifier.fillMaxSize().verticalScroll(scroll)) {
            Column(Modifier.width(52.dp)) {
                (0 until 24).forEach { h ->
                    Text(
                        hourLabel.format(java.time.LocalTime.of(h, 0)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.height(HOUR_HEIGHT).padding(end = 4.dp).clearAndSetSemantics { },
                    )
                }
            }
            items.forEach { day -> DayColumn(day, labels, Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun DayColumn(day: DayItems, labels: LabelContext, modifier: Modifier) {
    val placed = remember(day) { CalendarLayout.place(day.date, labels.zone, day.timed) }
    BoxWithConstraints(modifier.height(HOUR_HEIGHT * 24).border(0.5.dp, MaterialTheme.colorScheme.outlineVariant)) {
        val laneWidth = maxWidth
        placed.forEach { p ->
            val top = HOUR_HEIGHT * (p.topMinute / 60f)
            val height = HOUR_HEIGHT * ((p.bottomMinute - p.topMinute) / 60f)
            EventBlock(
                p.occurrence,
                labels.label(p.occurrence, day.date),
                Modifier.offset(x = laneWidth * (p.lane.toFloat() / p.lanes), y = top)
                    .width(laneWidth / p.lanes)
                    .height(height)
                    .padding(1.dp),
            )
        }
    }
}

@Composable
private fun EventBlock(o: Occurrence, label: String, modifier: Modifier) {
    Box(
        modifier
            .border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp))
            .clearAndSetSemantics { contentDescription = label; testTag = "event-${o.key}" }
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Text(o.title, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AgendaView(days: List<DayItems>, labels: LabelContext) {
    if (days.isEmpty()) {
        Text(stringResource(R.string.agenda_empty), modifier = Modifier.padding(16.dp))
        return
    }
    val dayFormat = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(labels.locale)
    val timeFormat = DateTimeFormatter.ofPattern(if (labels.use24Hour) "HH:mm" else "h:mm a", labels.locale)
    LazyColumn(Modifier.fillMaxSize()) {
        days.forEach { day ->
            item(key = day.date.toString()) {
                Text(
                    day.date.format(dayFormat),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp).semantics { heading() },
                )
            }
            items(day.allDay + day.timed, key = { "${day.date}/${it.key}" }) { o ->
                val time = when (val t = o.time) {
                    is Occurrence.AllDay -> labels.words.allDay
                    is Occurrence.Timed -> labels.words.range.format(
                        timeFormat.format(t.start.atZone(labels.zone)),
                        timeFormat.format(t.end.atZone(labels.zone)),
                    )
                }
                // One focusable row with the full spoken label (design §10).
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clearAndSetSemantics { contentDescription = labels.label(o, day.date); testTag = "agenda-${day.date}/${o.key}" }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(o.title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "$time · ${o.calendar}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
