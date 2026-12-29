package org.kysecurity.calendar.core.view

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * The repeat presets the Go core accepts (calendar.RepeatFields). [CUSTOM] stands for a stored rule
 * that no preset says: the core keeps it as it is, and nobody can choose it.
 */
enum class RepeatPreset(val freq: String) {
    NONE(""),
    DAILY("daily"),
    WEEKLY("weekly"),
    MONTHLY("monthly"),
    YEARLY("yearly"),
    CUSTOM("custom"),
}

/** Why a draft can't be saved yet. The Go core checks again; these only guide the form. */
enum class DraftProblem { TITLE_TOO_LONG, LOCATION_TOO_LONG, NOTES_TOO_LONG, CONTROL_CHARACTERS, ENDS_BEFORE_START, YEAR_OUT_OF_RANGE }

/** An event's stored times. A wall-clock time that comes twice, when clocks go back, keeps its offset here. */
data class KeptTimes(val start: ZonedDateTime, val end: ZonedDateTime)

/**
 * One event as the editor holds it. All-day dates are inclusive here, as a person reads them;
 * [toFields] turns them into the core's exclusive end. Times are wall-clock times in [zone].
 */
data class EventDraft(
    val title: String = "",
    val location: String = "",
    val notes: String = "",
    val allDay: Boolean = false,
    val startDate: LocalDate,
    val startTime: LocalTime = LocalTime.of(9, 0),
    val endDate: LocalDate = startDate,
    val endTime: LocalTime = startTime.plusHours(1),
    val zone: ZoneId,
    val repeat: RepeatPreset = RepeatPreset.NONE,
    /** Of a weekly event. Empty: only the day it starts on, as some calendars write it. */
    val weekdays: Set<DayOfWeek> = emptySet(),
    val kept: KeptTimes? = null,
) {
    /** The same limits as calendar.ParseEventInput, so the form never offers what the core refuses. */
    fun problems(): Set<DraftProblem> = buildSet {
        if (title.toByteArray().size > MAX_TITLE_BYTES) add(DraftProblem.TITLE_TOO_LONG)
        if (location.toByteArray().size > MAX_LOCATION_BYTES) add(DraftProblem.LOCATION_TOO_LONG)
        if (notes.toByteArray().size > MAX_NOTES_BYTES) add(DraftProblem.NOTES_TOO_LONG)
        if (listOf(title, location, notes).any { text -> text.any { it.isISOControl() && it != '\n' && it != '\t' } }) {
            add(DraftProblem.CONTROL_CHARACTERS)
        }
        if (allDay) {
            if (endDate.isBefore(startDate)) add(DraftProblem.ENDS_BEFORE_START)
        } else if (end().isBefore(start())) {
            add(DraftProblem.ENDS_BEFORE_START)
        }
        if (listOf(startDate, endDate).any { it.year !in 1900..9000 }) add(DraftProblem.YEAR_OUT_OF_RANGE)
    }

    private fun start(): ZonedDateTime = moment(startDate, startTime, kept?.start)
    private fun end(): ZonedDateTime = moment(endDate, endTime, kept?.end)

    /** [stored] while the form still says the same, so that an edit of the text doesn't move the event. */
    private fun moment(date: LocalDate, time: LocalTime, stored: ZonedDateTime?): ZonedDateTime =
        stored?.takeIf { it.zone == zone && it.toLocalDateTime() == date.atTime(time) } ?: ZonedDateTime.of(date, time, zone)

    /**
     * Whether a repeating event stays on [stored]'s dates. Otherwise the core moves them all, and
     * changes made to single dates go, deleted ones included.
     */
    fun sameSeries(stored: EventDraft): Boolean =
        allDay == stored.allDay && repeat == stored.repeat && weekdays == stored.weekdays &&
            if (allDay) startDate == stored.startDate else start().toInstant() == stored.start().toInstant()

    /** The weekday that can't be taken away: the one the event starts on, unless [stored] has it otherwise and stays so. */
    fun fixedDay(stored: EventDraft? = null): DayOfWeek? {
        val day = startDate.dayOfWeek
        val otherwise = stored != null && stored.weekdays.isNotEmpty() && stored.startDate.dayOfWeek !in stored.weekdays && sameSeries(stored)
        return day.takeUnless { otherwise }
    }

    /** What the person typed over [was] stays; the times, the repeat and the other texts become [now]'s. */
    fun rescope(was: EventDraft, now: EventDraft) = now.copy(
        title = if (title == was.title) now.title else title,
        location = if (location == was.location) now.location else location,
        notes = if (notes == was.notes) now.notes else notes,
    )

    /** As an event of its own: a rule the editor can't show stays behind. */
    fun asNew() = if (repeat == RepeatPreset.CUSTOM) copy(repeat = RepeatPreset.NONE) else this

    /** The JSON `calendar.EventFields` the Go core's NewEvent and EditEvent take. [stored]: what is being edited. */
    fun toFields(stored: EventDraft? = null): String {
        val o = JSONObject()
            .put("title", title)
            .put("location", location)
            .put("description", notes)
            .put("all_day", allDay)
        if (allDay) {
            o.put("start", startDate.toString()).put("end", endDate.plusDays(1).toString())
        } else {
            o.put("start", start().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                .put("end", end().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                .put("zone", zone.id)
        }
        val r = JSONObject().put("freq", repeat.freq)
        if (repeat == RepeatPreset.WEEKLY && weekdays.isNotEmpty()) {
            r.put("weekdays", JSONArray((weekdays + listOfNotNull(fixedDay(stored))).sorted().map { WEEKDAY_CODES.getValue(it) }))
        }
        return o.put("repeat", r).toString()
    }

    companion object {
        const val MAX_TITLE_BYTES = 1000
        const val MAX_LOCATION_BYTES = 1000
        const val MAX_NOTES_BYTES = 65536

        internal val WEEKDAY_CODES = mapOf(
            DayOfWeek.MONDAY to "MO", DayOfWeek.TUESDAY to "TU", DayOfWeek.WEDNESDAY to "WE",
            DayOfWeek.THURSDAY to "TH", DayOfWeek.FRIDAY to "FR", DayOfWeek.SATURDAY to "SA", DayOfWeek.SUNDAY to "SU",
        )
    }
}
