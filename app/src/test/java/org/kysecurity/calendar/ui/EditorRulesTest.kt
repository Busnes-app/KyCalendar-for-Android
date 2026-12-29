package org.kysecurity.calendar.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.view.EventDraft
import org.kysecurity.calendar.core.view.RepeatPreset
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class EditorRulesTest {
    private val zone = ZoneId.of("Europe/London")
    private val day = LocalDate.of(2026, 12, 21)

    @Test
    fun movingTheStartKeepsTheLength() {
        val d = EventDraft(startDate = day, startTime = LocalTime.of(9, 0), endDate = day, endTime = LocalTime.of(10, 30), zone = zone)
        val later = d.withStartTime(LocalTime.of(23, 0))
        assertEquals(day.plusDays(1) to LocalTime.of(0, 30), later.endDate to later.endTime, "an event moved late runs into the next day")
        val trip = EventDraft(allDay = true, startDate = day, endDate = day.plusDays(2), zone = zone).withStartDate(day.plusDays(5))
        assertEquals(day.plusDays(7), trip.endDate)
    }

    @Test
    fun aNewDraftStartsOnTheNextHourTodayOrAtNineElsewhere() {
        val now = ZonedDateTime.of(day, LocalTime.of(14, 20), zone)
        assertEquals(LocalTime.of(15, 0) to LocalTime.of(16, 0), newDraft(day, zone, now).let { it.startTime to it.endTime })
        assertEquals(LocalTime.of(9, 0), newDraft(day.plusDays(1), zone, now).startTime)
        val late = newDraft(day, zone, ZonedDateTime.of(day, LocalTime.of(22, 10), zone))
        assertEquals(Triple(LocalTime.of(23, 0), day.plusDays(1), LocalTime.of(0, 0)), Triple(late.startTime, late.endDate, late.endTime))
        assert(late.problems().isEmpty())
    }

    @Test
    fun theOnlyWeekdayGoesWithTheStart() {
        val weekly = EventDraft(startDate = day, zone = zone, repeat = RepeatPreset.WEEKLY, weekdays = setOf(DayOfWeek.MONDAY))
        assertEquals(setOf(DayOfWeek.TUESDAY), weekly.withStartDate(day.plusDays(1)).weekdays)
        val two = weekly.copy(weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY))
        assertEquals(two.weekdays, two.withStartDate(day.plusDays(1)).weekdays)
    }
}
