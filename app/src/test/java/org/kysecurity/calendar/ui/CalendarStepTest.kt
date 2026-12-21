package org.kysecurity.calendar.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate

class CalendarStepTest {
    private val d = LocalDate.of(2026, 1, 31)

    @Test
    fun eachViewStepsByItsOwnSpan() {
        assertEquals(LocalDate.of(2026, 2, 28), step(CalendarView.MONTH, d, true))
        assertEquals(LocalDate.of(2025, 12, 31), step(CalendarView.MONTH, d, false))
        assertEquals(d.plusWeeks(1), step(CalendarView.WEEK, d, true))
        assertEquals(d.plusWeeks(1), step(CalendarView.WORK_WEEK, d, true))
        assertEquals(d.minusWeeks(1), step(CalendarView.WORK_WEEK, d, false))
        assertEquals(d.minusDays(1), step(CalendarView.DAY, d, false))
        assertEquals(d.plusDays(AGENDA_DAYS.toLong()), step(CalendarView.AGENDA, d, true))
    }

    @Test
    fun theWorkWeekSitsBesideWeekInThePicker() {
        assertEquals(
            listOf(CalendarView.MONTH, CalendarView.WEEK, CalendarView.WORK_WEEK, CalendarView.DAY, CalendarView.AGENDA),
            CalendarView.entries.toList(),
        )
    }

    @Test
    fun theWorkWeekShowsTheWeekWithoutTheWeekend() {
        // Saturday 31 January 2026, in a Monday-first week: the week of Monday 26 January.
        val week = visibleDays(CalendarView.WEEK, d, DayOfWeek.MONDAY)
        val work = visibleDays(CalendarView.WORK_WEEK, d, DayOfWeek.MONDAY)
        assertEquals(week.filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }, work)
        assertEquals(LocalDate.of(2026, 1, 26), work.first())
        assertEquals(listOf(d), visibleDays(CalendarView.DAY, d, DayOfWeek.MONDAY))
    }

    @Test
    fun aSavedViewIsReadByNameAndAnythingElseOpensTheAgenda() {
        CalendarView.entries.forEach { assertEquals(it, viewFor(it.name)) }
        assertEquals(CalendarView.AGENDA, viewFor("FORTNIGHT"))
        assertEquals(CalendarView.AGENDA, viewFor("work_week"))
        assertEquals(CalendarView.AGENDA, viewFor(""))
    }
}
