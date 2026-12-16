package org.kysecurity.calendar.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate

class CalendarStepTest {
    private val d = LocalDate.of(2026, 1, 31)

    @Test
    fun eachViewStepsByItsOwnSpan() {
        assertEquals(LocalDate.of(2026, 2, 28), step(CalendarView.MONTH, d, true))
        assertEquals(LocalDate.of(2025, 12, 31), step(CalendarView.MONTH, d, false))
        assertEquals(d.plusWeeks(1), step(CalendarView.WEEK, d, true))
        assertEquals(d.minusDays(1), step(CalendarView.DAY, d, false))
        assertEquals(d.plusDays(AGENDA_DAYS.toLong()), step(CalendarView.AGENDA, d, true))
    }
}
