package org.kysecurity.calendar.core

import org.kysecurity.calendar.core.view.Occurrence
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Try demo (design §2, store-reviewer path): sample occurrences generated in memory around
 * [today]. It makes no network call, writes nothing to disk and touches no Keystore key.
 */
object DemoCalendar {
    private data class Sample(val title: String, val calendar: String, val day: Long, val start: LocalTime?, val minutes: Long, val days: Long = 1)

    private val samples = listOf(
        Sample("Team sync", "Work", 0, LocalTime.of(10, 0), 30),
        Sample("Lunch with Sam", "Personal", 0, LocalTime.of(12, 30), 60),
        Sample("Code review", "Work", 0, LocalTime.of(12, 0), 90),
        Sample("Design review", "Work", 1, LocalTime.of(15, 0), 60),
        Sample("Public holiday", "Holidays", 2, null, 0),
        Sample("Dentist", "Personal", 3, LocalTime.of(9, 0), 45),
        Sample("Quarterly planning", "Work", 4, LocalTime.of(13, 0), 120),
        Sample("Conference", "Work", 8, null, 0, days = 3),
        Sample("Swimming", "Personal", 6, LocalTime.of(7, 30), 60),
        Sample("Book club", "Personal", 12, LocalTime.of(19, 0), 90),
    )

    fun occurrences(today: LocalDate, zone: ZoneId): List<Occurrence> = samples.mapIndexed { i, s ->
        val date = today.plusDays(s.day)
        val time = if (s.start == null) {
            Occurrence.AllDay(date, date.plusDays(s.days))
        } else {
            val start = date.atTime(s.start).atZone(zone).toInstant()
            Occurrence.Timed(start, start.plusSeconds(s.minutes * 60))
        }
        Occurrence("demo/$i", s.title, s.calendar, time)
    }
}
