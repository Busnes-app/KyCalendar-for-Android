package org.kysecurity.calendar

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.OccurrenceJson
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The Go core expands a real skeleton on the phone: weekly rule, exception, all-day event. */
@RunWith(AndroidJUnit4::class)
class GoCoreExpanderTest {
    private val skeleton = ("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//test//EN\r\n" +
        "BEGIN:VEVENT\r\nUID:weekly\r\nDTSTAMP:20261201T000000Z\r\nDTSTART;TZID=Europe/London:20261201T100000\r\nDTEND;TZID=Europe/London:20261201T103000\r\nRRULE:FREQ=WEEKLY;COUNT=4\r\nEXDATE;TZID=Europe/London:20261208T100000\r\nEND:VEVENT\r\n" +
        "BEGIN:VEVENT\r\nUID:holiday\r\nDTSTAMP:20261201T000000Z\r\nDTSTART;VALUE=DATE:20261225\r\nDTEND;VALUE=DATE:20261227\r\nEND:VEVENT\r\n" +
        "END:VCALENDAR\r\n").toByteArray()

    @Test
    fun aWeeklyRuleWithAnExceptionAndAnAllDayEventExpand() {
        val zone = ZoneId.of("America/New_York")
        val json = GoCoreExpander.expand(skeleton, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), zone, "")
        val got = OccurrenceJson.parse(json, EventId("cal", "obj"), "Work") { "Event" to null }
        val timed = got.mapNotNull { (it.time as? Occurrence.Timed)?.start }
        assertEquals(
            listOf("2026-12-01T10:00:00Z", "2026-12-15T10:00:00Z", "2026-12-22T10:00:00Z").map(Instant::parse),
            timed,
        )
        assertEquals(
            listOf(Occurrence.AllDay(LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 27))),
            got.map { it.time }.filterIsInstance<Occurrence.AllDay>(),
        )
    }
}
