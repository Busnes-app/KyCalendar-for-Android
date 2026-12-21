package org.kysecurity.calendar.core.view

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

class CalendarLayoutTest {
    private val zone = ZoneId.of("Europe/London")
    private val day = LocalDate.of(2026, 12, 15)

    private fun timed(key: String, from: String, to: String, z: ZoneId = zone) = Occurrence(
        key, key, "Work",
        Occurrence.Timed(LocalDateTime.parse(from).atZone(z).toInstant(), LocalDateTime.parse(to).atZone(z).toInstant()),
    )

    private fun allDay(key: String, first: LocalDate, days: Long = 1) =
        Occurrence(key, key, "Holidays", Occurrence.AllDay(first, first.plusDays(days)))

    @Test
    fun theMonthGridStartsOnTheLocaleFirstDay() {
        val monday = CalendarLayout.monthGrid(YearMonth.of(2026, 12), DayOfWeek.MONDAY)
        assertEquals(LocalDate.of(2026, 11, 30), monday.first().first())
        assertEquals(5, monday.size)
        assertTrue(monday.all { it.size == 7 && it.first().dayOfWeek == DayOfWeek.MONDAY })
        assertTrue(LocalDate.of(2026, 12, 31) in monday.last())
        val sunday = CalendarLayout.monthGrid(YearMonth.of(2026, 12), DayOfWeek.SUNDAY)
        assertEquals(LocalDate.of(2026, 11, 29), sunday.first().first())
        // A month that starts on the first day takes no days from the month before.
        assertEquals(LocalDate.of(2026, 6, 1), CalendarLayout.monthGrid(YearMonth.of(2026, 6), DayOfWeek.MONDAY).first().first())
        assertEquals(LocalDate.of(2026, 12, 14), CalendarLayout.week(day, DayOfWeek.MONDAY).first())
        assertEquals(LocalDate.of(2026, 12, 13), CalendarLayout.week(day, DayOfWeek.SUNDAY).first())
    }

    @Test
    fun theWorkWeekIsMondayToFridayOfTheLocaleWeek() {
        val mondayToFriday = listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
        // Every anchor of every first day gives five consecutive days, Monday to Friday.
        for (firstDay in DayOfWeek.entries) {
            for (offset in 0L until 14L) {
                val anchor = LocalDate.of(2026, 12, 13).plusDays(offset)
                val work = CalendarLayout.workWeek(anchor, firstDay)
                assertEquals(mondayToFriday, work.map { it.dayOfWeek }, "$firstDay $anchor")
                assertEquals(work.first().plusDays(4), work.last())
                // The work week's Monday is the Monday of the locale's week holding the anchor.
                assertTrue(work.first() in CalendarLayout.week(anchor, firstDay), "$firstDay $anchor")
            }
        }
        val dec14 = (14..18).map { LocalDate.of(2026, 12, it) }
        val dec21 = (21..25).map { LocalDate.of(2026, 12, it) }
        // Tuesday 15 December 2026, any common first day: the week of Monday 14.
        for (firstDay in listOf(DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.SATURDAY)) {
            assertEquals(dec14, CalendarLayout.workWeek(day, firstDay))
        }
        // Sunday-first (en-US): Saturday shows the week just ended, Sunday the coming one.
        assertEquals(dec14, CalendarLayout.workWeek(LocalDate.of(2026, 12, 19), DayOfWeek.SUNDAY))
        assertEquals(dec21, CalendarLayout.workWeek(LocalDate.of(2026, 12, 20), DayOfWeek.SUNDAY))
        // Monday-first (en-GB): the whole weekend shows the week just ended.
        assertEquals(dec14, CalendarLayout.workWeek(LocalDate.of(2026, 12, 19), DayOfWeek.MONDAY))
        assertEquals(dec14, CalendarLayout.workWeek(LocalDate.of(2026, 12, 20), DayOfWeek.MONDAY))
        // Saturday-first: the whole weekend shows the coming week.
        assertEquals(dec21, CalendarLayout.workWeek(LocalDate.of(2026, 12, 19), DayOfWeek.SATURDAY))
        assertEquals(dec21, CalendarLayout.workWeek(LocalDate.of(2026, 12, 20), DayOfWeek.SATURDAY))
        // Across the new year.
        assertEquals(
            listOf(LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 29), LocalDate.of(2026, 12, 30), LocalDate.of(2026, 12, 31), LocalDate.of(2027, 1, 1)),
            CalendarLayout.workWeek(LocalDate.of(2027, 1, 1), DayOfWeek.MONDAY),
        )
    }

    @Test
    fun theGridOpensAtEightOrTheFirstEventsHour() {
        val week = (0L until 5L).map { day.plusDays(it) }
        fun opening(vararg items: Occurrence) = CalendarLayout.openingMinute(week.map { CalendarLayout.on(it, zone, items.toList()) }, zone)
        // Nothing planned, or only later: 8 AM.
        assertEquals(8 * 60, opening())
        assertEquals(8 * 60, opening(timed("late", "2026-12-15T10:00", "2026-12-15T11:00")))
        assertEquals(8 * 60, opening(timed("eight", "2026-12-16T08:30", "2026-12-16T09:00")))
        // An earlier event on any visible day opens on its hour.
        assertEquals(6 * 60, opening(timed("gym", "2026-12-17T06:15", "2026-12-17T07:00"), timed("late", "2026-12-15T10:00", "2026-12-15T11:00")))
        // All-day events do not move it; a night across midnight opens at midnight.
        assertEquals(8 * 60, opening(allDay("trip", day)))
        assertEquals(0, opening(timed("overnight", "2026-12-14T23:00", "2026-12-15T01:00")))
        // A day outside the visible ones does not count.
        assertEquals(8 * 60, opening(timed("next week", "2026-12-21T05:00", "2026-12-21T06:00")))
    }

    @Test
    fun aTitleNamesTheYearOnlyOutsideThisYear() {
        val today = LocalDate.of(2026, 12, 21)
        assertFalse(CalendarLayout.titleNeedsYear(LocalDate.of(2026, 12, 21), LocalDate.of(2026, 12, 25), today))
        assertFalse(CalendarLayout.titleNeedsYear(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 1), today))
        assertTrue(CalendarLayout.titleNeedsYear(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 1), today))
        assertTrue(CalendarLayout.titleNeedsYear(LocalDate.of(2025, 12, 29), LocalDate.of(2026, 1, 2), today))
        assertTrue(CalendarLayout.titleNeedsYear(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 5), today))
    }

    @Test
    fun aDayHoldsWhatTouchesItAllDayFirst() {
        val items = listOf(
            timed("late", "2026-12-15T15:00", "2026-12-15T16:00"),
            timed("overnight", "2026-12-14T23:00", "2026-12-15T01:00"),
            timed("ends-at-midnight", "2026-12-14T22:00", "2026-12-15T00:00"),
            timed("instant", "2026-12-15T09:00", "2026-12-15T09:00"),
            allDay("trip", LocalDate.of(2026, 12, 14), days = 3),
            allDay("yesterday", LocalDate.of(2026, 12, 14)),
        )
        val d = CalendarLayout.on(day, zone, items)
        assertEquals(listOf("trip"), d.allDay.map { it.key })
        assertEquals(listOf("overnight", "instant", "late"), d.timed.map { it.key })
        assertEquals(listOf("trip"), CalendarLayout.on(LocalDate.of(2026, 12, 16), zone, items).allDay.map { it.key })
        assertTrue(CalendarLayout.on(LocalDate.of(2026, 12, 17), zone, items).isEmpty)
    }

    @Test
    fun timedOccurrencesFollowTheViewersZone() {
        val tokyo = timed("tokyo", "2026-12-16T08:00", "2026-12-16T09:00", ZoneId.of("Asia/Tokyo"))
        // 08:00 in Tokyo is 23:00 the day before in London.
        assertEquals(listOf("tokyo"), CalendarLayout.on(day, zone, listOf(tokyo)).timed.map { it.key })
        // 02:00 on the 16th in London is 21:00 on the 15th in New York, and on the 16th in UTC.
        val late = timed("late", "2026-12-16T02:00", "2026-12-16T03:00")
        val ny = ZoneId.of("America/New_York")
        assertEquals(listOf("late"), CalendarLayout.on(day, ny, listOf(late)).timed.map { it.key })
        assertTrue(CalendarLayout.on(day.plusDays(1), ny, listOf(late)).isEmpty)
        // All-day dates are the same everywhere.
        val holiday = allDay("holiday", day)
        assertEquals(listOf("holiday"), CalendarLayout.on(day, ZoneId.of("Pacific/Kiritimati"), listOf(holiday)).allDay.map { it.key })
    }

    @Test
    fun overlapsShareLanesAndClustersAreIndependent() {
        val placed = CalendarLayout.place(day, zone, listOf(
            timed("a", "2026-12-15T09:00", "2026-12-15T10:00"),
            timed("b", "2026-12-15T09:30", "2026-12-15T11:00"),
            timed("c", "2026-12-15T10:00", "2026-12-15T10:30"),
            timed("d", "2026-12-15T13:00", "2026-12-15T14:00"),
        )).associateBy { it.occurrence.key }
        assertEquals(0, placed["a"]!!.lane)
        assertEquals(1, placed["b"]!!.lane)
        assertEquals(0, placed["c"]!!.lane, "c reuses a's lane once a has ended")
        assertEquals(setOf(2), setOf(placed["a"]!!.lanes, placed["b"]!!.lanes, placed["c"]!!.lanes))
        assertEquals(1, placed["d"]!!.lanes)
        assertEquals(540, placed["a"]!!.topMinute)
        assertEquals(600, placed["a"]!!.bottomMinute)
    }

    @Test
    fun theGridClipsToTheDayAndKeepsShortOnesTappable() {
        val placed = CalendarLayout.place(day, zone, listOf(
            timed("overnight", "2026-12-14T23:00", "2026-12-15T01:00"),
            timed("into-tomorrow", "2026-12-15T23:00", "2026-12-16T02:00"),
            timed("instant", "2026-12-15T12:00", "2026-12-15T12:00"),
        )).associateBy { it.occurrence.key }
        assertEquals(0 to 60, placed["overnight"]!!.let { it.topMinute to it.bottomMinute })
        assertEquals(1380 to 1440, placed["into-tomorrow"]!!.let { it.topMinute to it.bottomMinute })
        assertEquals(720 to 735, placed["instant"]!!.let { it.topMinute to it.bottomMinute })
    }

    @Test
    fun aDstDayStillDrawsOnWallClockMinutes() {
        val spring = LocalDate.of(2026, 3, 29) // London skips 01:00-02:00
        val p = CalendarLayout.place(spring, zone, listOf(timed("after", "2026-03-29T03:00", "2026-03-29T04:00"))).single()
        assertEquals(180 to 240, p.topMinute to p.bottomMinute)
    }

    @Test
    fun theAgendaSkipsEmptyDays() {
        val items = listOf(timed("a", "2026-12-15T09:00", "2026-12-15T10:00"), allDay("b", day.plusDays(3)))
        assertEquals(listOf(day, day.plusDays(3)), CalendarLayout.agenda(day, 7, zone, items).map { it.date })
    }

    @Test
    fun theSpokenLabelNamesTitleDayTimeAndCalendar() {
        val words = CalendarLayout.Words("all day", "%1\$s to %2\$s", "%1\$s calendar")
        val o = timed("Team sync", "2026-12-15T10:00", "2026-12-15T10:30")
        assertEquals(
            "Team sync, Tuesday, 15 December 2026, 10:00 to 10:30, Work calendar",
            CalendarLayout.spokenLabel(o, day, zone, Locale.UK, use24Hour = true, words = words),
        )
        assertEquals(
            "Team sync, Tuesday, December 15, 2026, 10:00 AM to 10:30 AM, Work calendar",
            CalendarLayout.spokenLabel(o, day, zone, Locale.US, use24Hour = false, words = words),
        )
        assertEquals(
            "holiday, Tuesday, 15 December 2026, all day, Holidays calendar",
            CalendarLayout.spokenLabel(allDay("holiday", day), day, zone, Locale.UK, use24Hour = true, words = words),
        )
    }
}
