package org.kysecurity.calendar.core

import java.time.LocalDate
import java.time.LocalTime

/** One event in the offline demo. Times are local wall-clock times on [date]. */
data class DemoEvent(
    val title: String,
    val calendar: String,
    val date: LocalDate,
    val start: LocalTime?,
    val end: LocalTime?,
) {
    val allDay: Boolean get() = start == null
}

/** A day of the agenda and its events, all-day first, then by start time. */
data class AgendaDay(val date: LocalDate, val events: List<DemoEvent>)

/**
 * Try demo (design §2, store-reviewer path): sample events generated in memory around [today].
 * It makes no network call, writes nothing to disk and touches no Keystore key.
 */
object DemoCalendar {
    const val DAYS = 7

    fun events(today: LocalDate): List<DemoEvent> = listOf(
        DemoEvent("Team sync", "Work", today, LocalTime.of(10, 0), LocalTime.of(10, 30)),
        DemoEvent("Lunch with Sam", "Personal", today, LocalTime.of(12, 30), LocalTime.of(13, 30)),
        DemoEvent("Design review", "Work", today.plusDays(1), LocalTime.of(15, 0), LocalTime.of(16, 0)),
        DemoEvent("Public holiday", "Holidays", today.plusDays(2), null, null),
        DemoEvent("Dentist", "Personal", today.plusDays(3), LocalTime.of(9, 0), LocalTime.of(9, 45)),
        DemoEvent("Quarterly planning", "Work", today.plusDays(4), LocalTime.of(13, 0), LocalTime.of(15, 0)),
        DemoEvent("Swimming", "Personal", today.plusDays(6), LocalTime.of(7, 30), LocalTime.of(8, 30)),
    )

    /** The agenda for [days] days from [from], skipping empty days. */
    fun agenda(events: List<DemoEvent>, from: LocalDate, days: Int = DAYS): List<AgendaDay> {
        val until = from.plusDays(days.toLong())
        return events
            .filter { !it.date.isBefore(from) && it.date.isBefore(until) }
            .groupBy { it.date }
            .toSortedMap()
            .map { (date, list) -> AgendaDay(date, list.sortedWith(compareBy({ !it.allDay }, { it.start }))) }
    }
}
