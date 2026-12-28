package org.kysecurity.calendar

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.view.EventDraft
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.OccurrenceJson
import org.kysecurity.calendar.core.view.RepeatPreset
import org.kysecurity.calendar.gocore.mobile.Mobile
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * The event editor's fields go through the Go core on the phone: NewEvent builds the event from
 * [EventDraft.toFields], and its skeleton expands to the times and days the person picked.
 */
@RunWith(AndroidJUnit4::class)
class GoCoreEventDraftTest {
    private val london = ZoneId.of("Europe/London")
    private val now = Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()

    private fun occurrences(draft: EventDraft): List<Occurrence> {
        val split = Mobile.newEvent(draft.toFields().toByteArray(), now)
        try {
            val json = GoCoreExpander.expand(split.skeleton(), Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), london, "")
            return OccurrenceJson.parse(json, EventId("cal", "obj"), "Work") { "Event" to null }
        } finally {
            split.close()
        }
    }

    @Test
    fun aWeeklyDraftRepeatsOnThePickedDays() {
        val draft = EventDraft(
            title = "Standup", startDate = LocalDate.of(2026, 12, 21), startTime = LocalTime.of(9, 0),
            endTime = LocalTime.of(9, 15), zone = london,
            repeat = RepeatPreset.WEEKLY, weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY),
        )
        val starts = occurrences(draft).map { (it.time as Occurrence.Timed).start }
        assertEquals(
            listOf("2026-12-21T09:00:00Z", "2026-12-23T09:00:00Z", "2026-12-28T09:00:00Z", "2026-12-30T09:00:00Z").map(Instant::parse),
            starts,
        )
    }

    @Test
    fun anAllDayDraftKeepsItsInclusiveLastDay() {
        val draft = EventDraft(title = "Holiday", allDay = true, startDate = LocalDate.of(2026, 12, 24), endDate = LocalDate.of(2026, 12, 26), zone = london)
        assertEquals(
            listOf(Occurrence.AllDay(LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 27))),
            occurrences(draft).map { it.time },
        )
    }

    @Test
    fun theCoreRefusesFieldsTheEditorNeverSends() {
        val fields = EventDraft(title = "Standup", startDate = LocalDate.of(2026, 12, 21), zone = london).toFields()
        val failed = runCatching { Mobile.newEvent("$fields}".toByteArray(), now) }
        // JUnit's assertion, not Kotlin's assert: ART runs with assertions disabled.
        assertTrue("trailing bytes after the fields were accepted", failed.isFailure)
    }
}
