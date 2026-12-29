package org.kysecurity.calendar.core.view

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** One stored event by the names the server gave it. A repeating event is one. */
data class EventId(val calendar: String, val name: String)

/**
 * One occurrence ready to lay out: an instance already expanded by the Go core (design §3.1), or
 * a demo event. Views never read a Calendar format.
 */
data class Occurrence(
    /** Stable across recomposition: calendar, object name and recurrence instance. */
    val key: String,
    val title: String,
    val calendar: String,
    val time: When,
    /** Of an opened event; null in the demo. */
    val details: EventDetails? = null,
    /** The stored event it comes from; null for a demo event. */
    val event: EventId? = null,
    /** Which of a repeating event's dates it is, as the Go core names it; empty for an event that doesn't repeat. */
    val recurrenceId: String = "",
) {
    sealed interface When

    /** A timed occurrence, `[start, end)`. A zero-length one shows at its start. */
    data class Timed(val start: Instant, val end: Instant) : When {
        init {
            require(!end.isBefore(start)) { "an occurrence ends before it starts" }
        }
    }

    /** An all-day occurrence on `[first, endExclusive)`, the same dates in every time zone. */
    data class AllDay(val first: LocalDate, val endExclusive: LocalDate) : When {
        init {
            require(endExclusive.isAfter(first)) { "an all-day occurrence covers at least one day" }
        }
    }

    val allDay: Boolean get() = time is AllDay
}

/** What one day shows: all-day occurrences, then timed ones by start. */
data class DayItems(val date: LocalDate, val allDay: List<Occurrence>, val timed: List<Occurrence>) {
    val isEmpty: Boolean get() = allDay.isEmpty() && timed.isEmpty()
}

/**
 * A timed occurrence placed on one day's grid: wall-clock minutes from midnight (so a DST day
 * still draws on a 24-hour grid), and the lane it takes among the occurrences it overlaps.
 */
data class Placed(val occurrence: Occurrence, val topMinute: Int, val bottomMinute: Int, val lane: Int, val lanes: Int)

/** Layout for the month, week, work week, day and agenda views (design §1.1). Pure: no Android types. */
object CalendarLayout {
    const val MINUTES_PER_DAY = 24 * 60

    /** The shortest an occurrence draws on a time grid, so a short one stays tappable (§10). */
    const val MIN_MINUTES = 15

    /** The weeks that cover [month], each starting on [firstDay]. */
    fun monthGrid(month: YearMonth, firstDay: DayOfWeek): List<List<LocalDate>> {
        val start = month.atDay(1).with(TemporalAdjusters.previousOrSame(firstDay))
        val end = month.atEndOfMonth()
        return generateSequence(start) { it.plusWeeks(1) }
            .takeWhile { !it.isAfter(end) }
            .map { week -> (0L until 7L).map { week.plusDays(it) } }
            .toList()
    }

    /** The seven days of the week holding [anchor], starting on [firstDay]. */
    fun week(anchor: LocalDate, firstDay: DayOfWeek): List<LocalDate> {
        val start = anchor.with(TemporalAdjusters.previousOrSame(firstDay))
        return (0L until 7L).map { start.plusDays(it) }
    }

    /**
     * The work week holding [anchor]: the Monday of [week] (the locale's week, from [firstDay]) and
     * the four days after it, so always Monday to Friday. With a Sunday first day a Saturday shows
     * the week just ended and a Sunday the coming one, as the web calendar does; with a Monday
     * first day the whole weekend shows the week just ended.
     */
    fun workWeek(anchor: LocalDate, firstDay: DayOfWeek): List<LocalDate> {
        val monday = week(anchor, firstDay).first { it.dayOfWeek == DayOfWeek.MONDAY }
        return (0L until 5L).map { monday.plusDays(it) }
    }

    /**
     * Whether a title over [first]..[last] names the year: only when either date falls outside
     * [today]'s year, so "Dec 21 – 25" this year and "Dec 28, 2026 – Jan 1, 2027" across one.
     */
    fun titleNeedsYear(first: LocalDate, last: LocalDate, today: LocalDate): Boolean =
        first.year != today.year || last.year != today.year

    /** Everything that touches [date] in [zone]. A timed occurrence across midnight shows on both days. */
    fun on(date: LocalDate, zone: ZoneId, occurrences: List<Occurrence>): DayItems {
        val dayStart = date.atStartOfDay(zone).toInstant()
        val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant()
        val allDay = occurrences.filter { o ->
            val t = o.time
            t is Occurrence.AllDay && !date.isBefore(t.first) && date.isBefore(t.endExclusive)
        }
        val timed = occurrences.filter { o ->
            val t = o.time
            t is Occurrence.Timed && t.start.isBefore(dayEnd) && (t.end.isAfter(dayStart) || (t.end == t.start && !t.start.isBefore(dayStart)))
        }
        return DayItems(
            date,
            allDay.sortedWith(compareBy({ (it.time as Occurrence.AllDay).first }, { it.title }, { it.key })),
            timed.sortedWith(compareBy({ (it.time as Occurrence.Timed).start }, { (it.time as Occurrence.Timed).end }, { it.key })),
        )
    }

    /**
     * Places [date]'s timed occurrences on its grid. Overlapping occurrences share a cluster and
     * each takes the first free lane; every member of a cluster knows the cluster's lane count.
     */
    fun place(date: LocalDate, zone: ZoneId, timed: List<Occurrence>): List<Placed> {
        val dayStart = date.atStartOfDay(zone)
        val nextDay = date.plusDays(1).atStartOfDay(zone).toInstant()
        fun minuteOf(i: Instant): Int =
            if (!i.isBefore(nextDay)) MINUTES_PER_DAY
            else if (i.isBefore(dayStart.toInstant())) 0
            else i.atZone(zone).toLocalTime().toSecondOfDay() / 60
        val spans = timed.mapNotNull { o ->
            val t = o.time as? Occurrence.Timed ?: return@mapNotNull null
            val top = minuteOf(t.start)
            val bottom = maxOf(minuteOf(t.end), minOf(top + MIN_MINUTES, MINUTES_PER_DAY))
            Triple(o, top, bottom)
        }.sortedWith(compareBy({ it.second }, { -it.third }, { it.first.key }))

        val out = ArrayList<Placed>(spans.size)
        var cluster = ArrayList<Pair<Triple<Occurrence, Int, Int>, Int>>()
        var clusterEnd = -1
        val laneEnds = ArrayList<Int>()
        fun flush() {
            val lanes = (cluster.maxOfOrNull { it.second } ?: -1) + 1
            cluster.forEach { (s, lane) -> out += Placed(s.first, s.second, s.third, lane, lanes) }
            cluster = ArrayList()
            laneEnds.clear()
        }
        for (s in spans) {
            if (s.second >= clusterEnd) {
                flush()
                clusterEnd = s.third
            } else {
                clusterEnd = maxOf(clusterEnd, s.third)
            }
            val lane = laneEnds.indexOfFirst { it <= s.second }.let { if (it == -1) laneEnds.size else it }
            if (lane == laneEnds.size) laneEnds += s.third else laneEnds[lane] = s.third
            cluster += s to lane
        }
        flush()
        return out
    }

    /** The hour a time grid opens on when nothing earlier is planned. */
    const val OPENING_MINUTE = 8 * 60

    /**
     * Where a time grid over [days] opens: [OPENING_MINUTE], or the hour of the earliest timed
     * occurrence drawn on any of those days when that is earlier (an occurrence from the night
     * before counts from midnight).
     */
    fun openingMinute(days: List<DayItems>, zone: ZoneId): Int {
        val earliest = days.flatMap { place(it.date, zone, it.timed) }.minOfOrNull { it.topMinute }
            ?: return OPENING_MINUTE
        return minOf(OPENING_MINUTE, earliest / 60 * 60)
    }

    /** The agenda: [days] days from [from], empty days left out. */
    fun agenda(from: LocalDate, days: Int, zone: ZoneId, occurrences: List<Occurrence>): List<DayItems> =
        (0L until days.toLong()).map { on(from.plusDays(it), zone, occurrences) }.filterNot { it.isEmpty }

    /**
     * The spoken label of design §10, for one occurrence on [date]: "Team sync, Tuesday 16
     * December, 10:00 to 10:30, Work calendar". The calendar's name is always in it, so colour is
     * never the only signal.
     */
    fun spokenLabel(o: Occurrence, date: LocalDate, zone: ZoneId, locale: Locale, use24Hour: Boolean, words: Words): String {
        val day = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(date)
        val time = when (val t = o.time) {
            is Occurrence.AllDay -> words.allDay
            is Occurrence.Timed -> {
                val f = DateTimeFormatter.ofPattern(if (use24Hour) "HH:mm" else "h:mm a", locale)
                val from = f.format(t.start.atZone(zone))
                if (t.end == t.start) from else words.range.format(from, f.format(t.end.atZone(zone)))
            }
        }
        return listOf(o.title, day, time, words.calendar.format(o.calendar)).joinToString(", ")
    }

    /** The translated words a label needs: "all day", "%1$s to %2$s" and "%1$s calendar". */
    data class Words(val allDay: String, val range: String, val calendar: String)
}
