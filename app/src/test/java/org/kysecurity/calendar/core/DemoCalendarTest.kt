package org.kysecurity.calendar.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.view.CalendarLayout
import org.kysecurity.calendar.core.view.Occurrence
import java.time.LocalDate
import java.time.ZoneId

class DemoCalendarTest {
    private val today = LocalDate.of(2026, 12, 15)
    private val zone = ZoneId.of("Europe/London")

    @Test
    fun theDemoFillsTheComingFortnightWithUniqueKeys() {
        val all = DemoCalendar.occurrences(today, zone)
        assertEquals(all.size, all.map { it.key }.toSet().size)
        val days = CalendarLayout.agenda(today, 14, zone, all)
        assertTrue(days.first().date == today && days.size >= 7)
        assertTrue(all.any { it.time is Occurrence.AllDay && (it.time as Occurrence.AllDay).endExclusive.isAfter((it.time as Occurrence.AllDay).first.plusDays(1)) }, "no multi-day sample")
        assertTrue(CalendarLayout.place(today, zone, CalendarLayout.on(today, zone, all).timed).any { it.lanes > 1 }, "no overlap to lay out")
    }
}
