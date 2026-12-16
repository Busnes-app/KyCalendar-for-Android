package org.kysecurity.calendar.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.LocalTime

class DemoCalendarTest {
    private val today = LocalDate.of(2026, 12, 15)

    @Test
    fun agendaCoversSevenDaysInOrder() {
        val days = DemoCalendar.agenda(DemoCalendar.events(today), today)
        assertTrue(days.isNotEmpty())
        assertEquals(days.map { it.date }, days.map { it.date }.sorted())
        assertTrue(days.all { !it.date.isBefore(today) && it.date.isBefore(today.plusDays(7)) })
        assertEquals(DemoCalendar.events(today).size, days.sumOf { it.events.size })
    }

    @Test
    fun allDayComesFirstThenByStart() {
        val events = listOf(
            DemoEvent("late", "c", today, LocalTime.of(15, 0), LocalTime.of(16, 0)),
            DemoEvent("holiday", "c", today, null, null),
            DemoEvent("early", "c", today, LocalTime.of(8, 0), LocalTime.of(9, 0)),
        )
        assertEquals(listOf("holiday", "early", "late"), DemoCalendar.agenda(events, today).single().events.map { it.title })
    }

    @Test
    fun outOfRangeEventsAreDropped() {
        val events = listOf(
            DemoEvent("yesterday", "c", today.minusDays(1), null, null),
            DemoEvent("next week", "c", today.plusDays(7), null, null),
            DemoEvent("today", "c", today, null, null),
        )
        assertEquals(listOf("today"), DemoCalendar.agenda(events, today).flatMap { day -> day.events.map { it.title } })
    }
}
