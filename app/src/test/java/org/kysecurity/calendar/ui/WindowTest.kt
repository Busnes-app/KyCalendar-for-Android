package org.kysecurity.calendar.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.view.CalendarLayout
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

class WindowTest {
    @Test
    fun `a month's window holds every day a view shows from it`() {
        for (month in generateSequence(YearMonth.of(2026, 1)) { it.plusMonths(1) }.take(36)) {
            val (from, days) = window(month)
            val until = from.plusDays(days.toLong())
            fun holds(first: LocalDate, count: Long) =
                assertTrue(!first.isBefore(from) && !first.plusDays(count).isAfter(until), "$month: $first + $count")
            for (start in DayOfWeek.entries) {
                val grid = CalendarLayout.monthGrid(month, start).flatten()
                holds(grid.first(), grid.size.toLong())
                // A week begun on the days before the first, and one begun on the last.
                holds(month.atDay(1).minusDays(6), 7)
                holds(month.atEndOfMonth(), 7)
            }
            holds(month.atEndOfMonth(), AGENDA_DAYS.toLong())
        }
    }
}
