package org.kysecurity.calendar.ui
import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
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
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.view.CalendarLayout
import org.kysecurity.calendar.core.view.DayItems
import org.kysecurity.calendar.core.view.Occurrence
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.roundToInt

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

/** A picker segment's padding either side of its label. */
private val SEGMENT_PADDING = 8.dp

/** The narrowest a time-grid day column gets at 1x text before the days scroll sideways. */
private val MIN_COLUMN = 44.dp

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
    /** Hears the day the views stand on, at first and at each move. */
    onAnchor: (LocalDate) -> Unit = {},
    /** Said by an agenda with no events; while they aren't open, that isn't that there are none. */
    emptyText: String = stringResource(R.string.agenda_empty),
    onOpen: ((Occurrence) -> Unit)? = null,
) {
    // Saved by name, so adding a view never reopens another one after the state is restored.
    var viewName by rememberSaveable { mutableStateOf(CalendarView.AGENDA.name) }
    val view = viewFor(viewName)
    var anchorDay by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    val anchor = LocalDate.ofEpochDay(anchorDay)
    LaunchedEffect(anchorDay) { onAnchor(anchor) }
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
    val context = LocalContext.current
    val titles = remember(view, anchor, firstDay, today, locale) { title(context, view, anchor, firstDay, today, locale) }
    // From 1.5x text the bar's buttons leave the title too little room: it takes its own row.
    val titleOwnRow = LocalDensity.current.fontScale >= LARGE_TEXT
    val titleText: @Composable (Modifier) -> Unit = { modifier ->
        WordSafeText(
            titles.shown,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            metricsKey = "title",
            // TalkBack reads the whole range with its year, however compact the visible one is.
            modifier = modifier.semantics { heading(); contentDescription = titles.spoken }.testTag("view-title"),
        )
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            header()
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { anchorDay = step(view, anchor, false).toEpochDay() }) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.nav_previous))
                }
                if (titleOwnRow) Spacer(Modifier.weight(1f)) else titleText(Modifier.weight(1f))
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
            if (titleOwnRow) titleText(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            ViewSwitcher(view) { viewName = it.name }
            HorizontalDivider()
            when (view) {
                CalendarView.MONTH -> MonthView(anchor, today, firstDay, occurrences, labels) { day ->
                    anchorDay = day.toEpochDay()
                    viewName = CalendarView.DAY.name
                }
                // Keyed by view: a new view starts at its first day, never at the last one's
                // sideways scroll (Work week scrolled to Friday would cut Week's start off).
                CalendarView.WEEK, CalendarView.WORK_WEEK, CalendarView.DAY -> key(view) {
                    TimeGrid(visibleDays(view, anchor, firstDay), today, occurrences, labels, onOpen)
                }
                CalendarView.AGENDA -> AgendaView(CalendarLayout.agenda(anchor, AGENDA_DAYS, zone, occurrences), labels, emptyText, onOpen)
            }
        }
    }
}

/** A saved view name, read strictly: anything unknown opens the agenda. */
internal fun viewFor(name: String): CalendarView =
    CalendarView.entries.firstOrNull { it.name == name } ?: CalendarView.AGENDA

/** The font scale from which the title takes its own row and the time grid grows. */
private const val LARGE_TEXT = 1.5f

/** A view's title as shown (compact) and as spoken (whole, with the year). */
private data class Title(val shown: String, val spoken: String)

/**
 * The title for [view]: the platform's localized date ranges, so a week in one month reads
 * "Dec 21 – 25" and one across months "Dec 28 – Jan 1". The year shows only outside [today]'s year
 * ([CalendarLayout.titleNeedsYear]); the spoken title always has it.
 */
private fun title(context: Context, view: CalendarView, anchor: LocalDate, firstDay: java.time.DayOfWeek, today: LocalDate, locale: Locale): Title {
    if (view == CalendarView.MONTH) {
        val month = DateTimeFormatter.ofPattern("LLLL yyyy", locale).format(YearMonth.from(anchor))
        return Title(month, month)
    }
    val days = if (view == CalendarView.AGENDA) listOf(anchor) else visibleDays(view, anchor, firstDay)
    // Noon on each date, in the zone DateUtils formats in, so no DST shift moves a day.
    fun millis(d: LocalDate) = d.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    val from = millis(days.first())
    val to = millis(days.last())
    val year = if (CalendarLayout.titleNeedsYear(days.first(), days.last(), today)) DateUtils.FORMAT_SHOW_YEAR else DateUtils.FORMAT_NO_YEAR
    val oneDay = days.size == 1
    val weekday = if (oneDay) DateUtils.FORMAT_SHOW_WEEKDAY else 0
    val shown = DateUtils.formatDateRange(
        context, from, to,
        DateUtils.FORMAT_SHOW_DATE or weekday or year or DateUtils.FORMAT_ABBREV_MONTH or (if (oneDay) DateUtils.FORMAT_ABBREV_WEEKDAY else 0),
    )
    val spoken = DateUtils.formatDateRange(context, from, to, DateUtils.FORMAT_SHOW_DATE or weekday or DateUtils.FORMAT_SHOW_YEAR)
    return Title(shown, spoken)
}

/**
 * The view picker: one segment per view, each label on one line in full. When every label fits
 * (1x text on a 360 dp phone) the segments fill the width in proportion to their labels and nothing
 * scrolls; otherwise each keeps its label's width and the row scrolls sideways, only as far as
 * needed to show the chosen view, so the first segment starts in view on open. Every segment has
 * the row's height, so none is shorter or overflows the outline.
 */
@Composable
private fun ViewSwitcher(selected: CalendarView, onSelect: (CalendarView) -> Unit) {
    val views = CalendarView.entries
    val labels = views.map { stringResource(it.label) }
    val style = MaterialTheme.typography.labelLarge
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val pad = SEGMENT_PADDING
    // Each segment's natural width: its label on one line plus the padding either side.
    val natural = remember(labels, style, density) {
        labels.map { l ->
            with(density) { measurer.measure(l, style = style, maxLines = 1, softWrap = false, density = density).size.width.toDp() } + pad * 2
        }
    }
    val scroll = rememberScrollState()
    val bounds = remember { mutableStateMapOf<CalendarView, IntRange>() }
    val outline = MaterialTheme.colorScheme.outline
    val shape = RoundedCornerShape(50)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val dividers = (views.size - 1).dp
        val total = natural.fold(0.dp) { a, w -> a + w } + dividers
        val fits = total <= maxWidth
        val viewport = constraints.maxWidth
        // Bring the chosen segment into view with the least scroll; at the start nothing moves.
        val shown = bounds[selected]
        LaunchedEffect(selected, shown, viewport) {
            if (shown != null && !fits) {
                val target = when {
                    shown.first < scroll.value -> shown.first
                    shown.last > scroll.value + viewport -> shown.last - viewport
                    else -> scroll.value
                }
                scroll.animateScrollTo(target)
            }
        }
        Row(
            (if (fits) Modifier.fillMaxWidth() else Modifier.horizontalScroll(scroll))
                .height(IntrinsicSize.Min)
                .border(1.dp, outline, shape)
                .clip(shape)
                .selectableGroup(),
        ) {
            views.forEachIndexed { i, v ->
                if (i > 0) Spacer(Modifier.width(1.dp).fillMaxHeight().background(outline))
                val on = v == selected
                // Sharing out the spare width in proportion keeps every label whole.
                val width = if (fits) Modifier.weight(natural[i].value) else Modifier.widthIn(min = natural[i])
                Box(
                    width
                        .fillMaxHeight()
                        .heightIn(min = 48.dp)
                        .onPlaced { c ->
                            val x = c.positionInParent().x.roundToInt()
                            bounds[v] = x..(x + c.size.width)
                        }
                        .background(if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                        .selectable(selected = on, role = Role.RadioButton, onClick = { onSelect(v) })
                        .testTag("view-${v.name}")
                        .padding(horizontal = pad, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        labels[i],
                        style = style,
                        color = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                        onTextLayout = { CalendarTextMetrics.record("view-label-${v.name}", labels[i], it) },
                    )
                }
            }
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

/**
 * The week, work week and day views: an all-day row, then a 24-hour grid with each event as one
 * node (§10). The hour gutter is as wide as its widest label, so "8 AM" never wraps, and stays put:
 * only the days scroll sideways, the headings and the grid together (one shared scroll state).
 * Hours grow with the font scale; a day column never gets narrower than [MIN_COLUMN] scaled by
 * it. Day headings stack the weekday over the date, so the date always shows. The grid opens at
 * [CalendarLayout.openingMinute]: 8 AM, or the hour of an earlier event.
 */
@Composable
private fun TimeGrid(days: List<LocalDate>, today: LocalDate, occurrences: List<Occurrence>, labels: LabelContext, onOpen: ((Occurrence) -> Unit)?) {
    val items = days.map { CalendarLayout.on(it, labels.zone, occurrences) }
    val hourLabel = remember(labels.use24Hour, labels.locale) {
        DateTimeFormatter.ofPattern(if (labels.use24Hour) "HH:mm" else "h a", labels.locale)
    }
    val density = LocalDensity.current
    val hourStyle = MaterialTheme.typography.labelSmall
    val measurer = rememberTextMeasurer()
    val gutter = remember(hourLabel, hourStyle, density) {
        val widest = (0 until 24).maxOf { h ->
            measurer.measure(hourLabel.format(LocalTime.of(h, 0)), style = hourStyle, maxLines = 1, softWrap = false, density = density).size.width
        }
        // The label's 4 dp end padding and a little air.
        maxOf(with(density) { widest.toDp() } + 8.dp, 40.dp)
    }
    val scale = maxOf(1f, density.fontScale)
    val hour = HOUR_HEIGHT * scale
    val opening = CalendarLayout.openingMinute(items, labels.zone)
    val scroll = rememberScrollState()
    // Scrolled once laid out and again for each new set of days, so every week opens on its
    // working hours at whatever height an hour has.
    LaunchedEffect(days, hour, opening) { scroll.scrollTo(with(density) { (hour * (opening / 60f)).roundToPx() }) }
    // One state for both sideways scrollers: the headings always sit over their columns.
    val across = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val fit = (maxWidth - gutter) / days.size
        val column = maxOf(fit, MIN_COLUMN * scale)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(gutter))
                Row(Modifier.weight(1f).horizontalScroll(across)) {
                    items.forEach { day ->
                        Column(Modifier.width(column).padding(1.dp)) {
                            if (days.size > 1) {
                                val color = if (day.date == today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                WordSafeText(
                                    day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, labels.locale),
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    metricsKey = "day-name-${day.date}",
                                    color = color,
                                    modifier = Modifier.clearAndSetSemantics { },
                                )
                                WordSafeText(
                                    day.date.dayOfMonth.toString(),
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    metricsKey = "day-number-${day.date}",
                                    color = color,
                                    modifier = Modifier.clearAndSetSemantics { },
                                )
                            }
                            day.allDay.forEach { o -> EventBlock(o, labels.label(o, day.date), Modifier.fillMaxWidth().heightIn(min = 48.dp), onOpen = onOpen) }
                        }
                    }
                }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxSize().verticalScroll(scroll)) {
                Column(Modifier.width(gutter)) {
                    (0 until 24).forEach { h ->
                        val text = hourLabel.format(LocalTime.of(h, 0))
                        Text(
                            text,
                            style = hourStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            onTextLayout = { CalendarTextMetrics.record("hour-$h", text, it) },
                            modifier = Modifier.height(hour).padding(end = 4.dp).clearAndSetSemantics { testTag = "hour-$h" },
                        )
                    }
                }
                Row(Modifier.weight(1f).horizontalScroll(across)) {
                    items.forEach { day -> DayColumn(day, labels, hour, Modifier.width(column), onOpen) }
                }
            }
        }
    }
}

@Composable
private fun DayColumn(day: DayItems, labels: LabelContext, hour: Dp, modifier: Modifier, onOpen: ((Occurrence) -> Unit)?) {
    val placed = remember(day) { CalendarLayout.place(day.date, labels.zone, day.timed) }
    val line = with(LocalDensity.current) { MaterialTheme.typography.labelMedium.lineHeight.toDp() }
    BoxWithConstraints(modifier.height(hour * 24).border(0.5.dp, MaterialTheme.colorScheme.outlineVariant)) {
        val laneWidth = maxWidth
        placed.forEach { p ->
            val top = hour * (p.topMinute / 60f)
            val height = hour * ((p.bottomMinute - p.topMinute) / 60f)
            EventBlock(
                p.occurrence,
                labels.label(p.occurrence, day.date),
                // As many title lines as the block holds (its padding taken off), at most two, so a
                // short event ends in an ellipsis rather than a cut-off line.
                maxLines = ((height - 6.dp) / line).toInt().coerceIn(1, 2),
                modifier = Modifier.offset(x = laneWidth * (p.lane.toFloat() / p.lanes), y = top)
                    .width(laneWidth / p.lanes)
                    .height(height)
                    .padding(1.dp),
                onOpen = onOpen,
            )
        }
    }
}

/** An event is one node with its spoken label (design §10), and a button when it opens. */
private fun Modifier.eventNode(o: Occurrence, label: String, tag: String, onOpen: ((Occurrence) -> Unit)?): Modifier =
    (if (onOpen == null) this else clickable(role = Role.Button) { onOpen(o) }).clearAndSetSemantics {
        contentDescription = label
        testTag = tag
        if (onOpen != null) {
            role = Role.Button
            onClick { onOpen(o); true }
        }
    }

@Composable
private fun EventBlock(o: Occurrence, label: String, modifier: Modifier, maxLines: Int = 2, onOpen: ((Occurrence) -> Unit)?) {
    Box(
        modifier
            .border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp))
            .eventNode(o, label, "event-${o.key}", onOpen)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        WordSafeText(o.title, style = MaterialTheme.typography.labelMedium, maxLines = maxLines, metricsKey = "event-title-${o.key}")
    }
}

@Composable
private fun AgendaView(days: List<DayItems>, labels: LabelContext, emptyText: String, onOpen: ((Occurrence) -> Unit)?) {
    if (days.isEmpty()) {
        Text(emptyText, modifier = Modifier.padding(16.dp))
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
                        .eventNode(o, labels.label(o, day.date), "agenda-${day.date}/${o.key}", onOpen)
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
