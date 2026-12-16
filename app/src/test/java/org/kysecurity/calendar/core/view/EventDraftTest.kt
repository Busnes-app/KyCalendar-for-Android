package org.kysecurity.calendar.core.view

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class EventDraftTest {
    private val london = ZoneId.of("Europe/London")
    private val day = LocalDate.of(2026, 12, 21)

    @Test
    fun aTimedDraftBecomesTheCoresFields() {
        val d = EventDraft(
            title = "Standup", location = "Room 1", notes = "agenda\nitems", startDate = day,
            startTime = LocalTime.of(9, 0), endTime = LocalTime.of(9, 15), zone = london,
            repeat = RepeatPreset.WEEKLY, weekdays = setOf(DayOfWeek.WEDNESDAY, DayOfWeek.MONDAY),
        )
        assertTrue(d.problems().isEmpty())
        val f = JSONObject(d.toFields())
        assertEquals("Standup", f.getString("title"))
        assertEquals("agenda\nitems", f.getString("description"))
        assertEquals("2026-12-21T09:00:00Z", f.getString("start"))
        assertEquals("2026-12-21T09:15:00Z", f.getString("end"))
        assertEquals("Europe/London", f.getString("zone"))
        assertFalse(f.getBoolean("all_day"))
        val r = f.getJSONObject("repeat")
        assertEquals("weekly", r.getString("freq"))
        assertEquals(listOf("MO", "WE"), (0 until r.getJSONArray("weekdays").length()).map { r.getJSONArray("weekdays").getString(it) })
        // Summer time: the offset follows the zone on that date.
        val june = JSONObject(d.copy(startDate = LocalDate.of(2026, 6, 1), endDate = LocalDate.of(2026, 6, 1)).toFields())
        assertEquals("2026-06-01T09:00:00+01:00", june.getString("start"))
    }

    @Test
    fun allDayDatesAreInclusiveInTheFormAndExclusiveForTheCore() {
        val f = JSONObject(EventDraft(title = "Trip", allDay = true, startDate = day, endDate = day.plusDays(2), zone = london).toFields())
        assertEquals("2026-12-21", f.getString("start"))
        assertEquals("2026-12-24", f.getString("end"))
        assertTrue(f.getBoolean("all_day"))
        assertFalse(f.has("zone"))
        assertEquals("", f.getJSONObject("repeat").getString("freq"))
        assertFalse(f.getJSONObject("repeat").has("weekdays"))
    }

    @Test
    fun problemsMatchTheCoresRules() {
        val ok = EventDraft(title = "T", startDate = day, zone = london)
        assertEquals(setOf(DraftProblem.ENDS_BEFORE_START), ok.copy(endTime = LocalTime.of(8, 0)).problems())
        assertTrue(ok.copy(endTime = ok.startTime).problems().isEmpty(), "an instant event is allowed")
        assertEquals(setOf(DraftProblem.ENDS_BEFORE_START), ok.copy(allDay = true, endDate = day.minusDays(1)).problems())
        assertEquals(setOf(DraftProblem.TITLE_TOO_LONG), ok.copy(title = "é".repeat(501)).problems(), "the limit is in bytes")
        assertEquals(setOf(DraftProblem.CONTROL_CHARACTERS), ok.copy(notes = "a\u0007b").problems())
        assertTrue(ok.copy(notes = "tab\tand\nnewline").problems().isEmpty())
        assertEquals(setOf(DraftProblem.NO_WEEKDAY), ok.copy(repeat = RepeatPreset.WEEKLY).problems())
        assertEquals(setOf(DraftProblem.YEAR_OUT_OF_RANGE), ok.copy(startDate = LocalDate.of(1899, 12, 31), endDate = LocalDate.of(1900, 1, 1)).problems())
    }
}
