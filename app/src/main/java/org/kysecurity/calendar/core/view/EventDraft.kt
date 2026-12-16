package org.kysecurity.calendar.core.view

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** The repeat presets the Go core accepts (calendar.RepeatFields). */
enum class RepeatPreset(val freq: String) {
    NONE(""),
    DAILY("daily"),
    WEEKLY("weekly"),
    MONTHLY("monthly"),
    YEARLY("yearly"),
}

/** Why a draft can't be saved yet. The Go core checks again; these only guide the form. */
enum class DraftProblem { TITLE_TOO_LONG, LOCATION_TOO_LONG, NOTES_TOO_LONG, CONTROL_CHARACTERS, ENDS_BEFORE_START, YEAR_OUT_OF_RANGE, NO_WEEKDAY }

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
    val weekdays: Set<DayOfWeek> = emptySet(),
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
        if (repeat == RepeatPreset.WEEKLY && weekdays.isEmpty()) add(DraftProblem.NO_WEEKDAY)
    }

    private fun start(): ZonedDateTime = ZonedDateTime.of(startDate, startTime, zone)
    private fun end(): ZonedDateTime = ZonedDateTime.of(endDate, endTime, zone)

    /** The JSON `calendar.EventFields` the Go core's NewEvent and EditEvent take. */
    fun toFields(): String {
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
        if (repeat == RepeatPreset.WEEKLY) {
            r.put("weekdays", JSONArray(weekdays.sorted().map { WEEKDAY_CODES.getValue(it) }))
        }
        return o.put("repeat", r).toString()
    }

    companion object {
        const val MAX_TITLE_BYTES = 1000
        const val MAX_LOCATION_BYTES = 1000
        const val MAX_NOTES_BYTES = 65536

        private val WEEKDAY_CODES = mapOf(
            DayOfWeek.MONDAY to "MO", DayOfWeek.TUESDAY to "TU", DayOfWeek.WEDNESDAY to "WE",
            DayOfWeek.THURSDAY to "TH", DayOfWeek.FRIDAY to "FR", DayOfWeek.SATURDAY to "SA", DayOfWeek.SUNDAY to "SU",
        )
    }
}
