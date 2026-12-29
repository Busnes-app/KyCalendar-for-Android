package org.kysecurity.calendar.core.view

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class StoredEntryTest {
    private val london = ZoneId.of("Europe/London")
    private val berlin = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 12, 21)
    private val rid = "20261228T080000Z"

    private fun event(rest: String = "", editable: Boolean = true, alone: Boolean = false) = StoredEntry.parse(
        "VEVENT",
        """{"title":"Standup","notes":"n","location":"Room 1","date":"2026-12-21","editable":$editable,"repeat":{"freq":"weekly","weekdays":["MO","WE"]},
            "zone":"Europe/Berlin","series_start":"2026-12-21T08:00:00Z","series_end":"2026-12-21T08:15:00Z","all_day":false,"alone":$alone$rest}""",
    ) as StoredEvent

    private fun at(start: String, minutes: Long) = Instant.parse(start).let { Occurrence.Timed(it, it.plusSeconds(minutes * 60)) }

    @Test
    fun theWholeSeriesFillsFromItsOwnStartAndOneDateFromThatDate() {
        val e = event()
        val time = at("2026-12-28T08:00:00Z", 15)
        assertNull(e.lock)
        assertEquals(listOf(EditScope.THIS, EditScope.ALL), e.scopes(rid))
        val all = e.draft(EditScope.ALL, rid, time, london)
        assertEquals(listOf(day, LocalTime.of(9, 0), LocalTime.of(9, 15), berlin), listOf(all.startDate, all.startTime, all.endTime, all.zone))
        assertEquals(RepeatPreset.WEEKLY to setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), all.repeat to all.weekdays)
        val one = e.draft(EditScope.THIS, rid, time, london)
        assertEquals(listOf("Standup", day.plusDays(7), LocalTime.of(9, 0), berlin, RepeatPreset.NONE), listOf(one.title, one.startDate, one.startTime, one.zone, one.repeat))
    }

    @Test
    fun aChangedDateHasItsOwnTextAndZone() {
        val e = event(""","overrides":{"$rid":{"title":"Moved","notes":"","location":"","start":"2026-12-28T10:00:00Z","end":"2026-12-28T11:00:00Z","all_day":false,"zone":"Europe/London","floating":false}}""")
        val d = e.draft(EditScope.THIS, rid, at("2026-12-28T10:00:00Z", 60), berlin)
        assertEquals(listOf("Moved", "", LocalTime.of(10, 0), london), listOf(d.title, d.location, d.startTime, d.zone))
        assertEquals("Standup", e.draft(EditScope.ALL, rid, at("2026-12-28T10:00:00Z", 60), berlin).title)
        assertEquals(at("2026-12-28T10:00:00Z", 60), e.time(EditScope.THIS, rid))
        assertNull(e.time(EditScope.THIS, "20270104T080000Z"), "its time isn't said here")
    }

    @Test
    fun allDayDatesAndZonesTheCoreWouldRefuse() {
        val trip = StoredEntry.parse(
            "VEVENT",
            """{"title":"Trip","notes":"","location":"","editable":true,"repeat":{"freq":"","weekdays":[]},"series_start":"2026-12-21","series_end":"2026-12-24","all_day":true,"alone":false}""",
        ) as StoredEvent
        val d = trip.draft(EditScope.ALL, "", Occurrence.AllDay(day, day.plusDays(3)), london)
        assertEquals(listOf(true, day, day.plusDays(2), london, RepeatPreset.NONE), listOf(d.allDay, d.startDate, d.endDate, d.zone, d.repeat))
        assertEquals(listOf(EditScope.ALL), trip.scopes(""))
        // A made-up zone, and one the core doesn't take, are shown in the viewer's.
        for (zone in listOf("Mars/Olympus", "CET", "")) {
            val e = StoredEntry.parse("VEVENT", """{"title":"","notes":"","location":"","editable":true,"repeat":{"freq":"custom","weekdays":null},"zone":"$zone","series_start":"2026-12-21T08:00:00Z","series_end":"2026-12-21T08:15:00Z","all_day":false,"alone":false}""") as StoredEvent
            assertEquals(london, e.draft(EditScope.ALL, "", at("2026-12-21T08:00:00Z", 15), london).zone)
            assertEquals(RepeatPreset.CUSTOM, e.draft(EditScope.ALL, "", at("2026-12-21T08:00:00Z", 15), london).repeat)
        }
    }

    @Test
    fun datesWithoutTheirSeriesAreEditedOneByOne() {
        assertEquals(listOf(EditScope.THIS), event(alone = true).scopes(rid))
    }

    @Test
    fun whatIsNotAllThePersonsOwnIsLocked() {
        fun origin(what: String) = ""","origin":{"booked":${what == "booked"},"room":${what == "room"},"ended":${what == "ended"}}"""
        val cases = mapOf(
            ""","meeting":{"ended":false}""" to EditLock.GUESTS,
            origin("booked") to EditLock.BOOKED,
            origin("room") to EditLock.ROOM,
            origin("ended") to EditLock.NOT_ALL_YOURS,
        )
        for ((rest, lock) in cases) assertEquals(lock, event(rest).lock, rest)
        assertEquals(EditLock.NOT_ALL_YOURS, event(editable = false).lock)
    }

    private fun task(fields: String, title: String = "Pay") = StoredEntry.parse(
        "VTODO", """{"title":"$title","notes":"n","date":"","editable":true,"task":{$fields}}""",
    ) as StoredTask

    @Test
    fun aTaskFillsTheFormAndNamesWhatTheFormDoesNotShow() {
        val t = task(
            """"status":"IN-PROCESS","completed_at":"","percent":20,"priority":3,"due":"2026-12-21T08:00:00Z","start":"2026-12-20","duration_min":0,"estimate_min":30,
               "tags":["home"],"parent":"p","rrule":"FREQ=DAILY","reminders":[{"before_min":5}]""",
        )
        val d = t.draft(berlin)
        assertEquals(listOf("Pay", "n", day, LocalTime.of(9, 0), false, TaskPriority.HIGH), listOf(d.title, d.notes, d.dueDate, d.dueTime, d.done, d.priority))
        assertEquals(TaskExtra.entries.toSet() - TaskExtra.CANCELLED, t.extras)
        assertNull(d.toPatch(t.draft(berlin)), "an untouched form changes nothing, however roughly it shows the task")
        val bare = task(""""status":"COMPLETED","completed_at":"2026-12-20T10:00:00Z","percent":100,"priority":0,"due":"2026-12-21","start":"","tags":[],"parent":"","rrule":"","reminders":[]""")
        assertTrue(bare.extras.isEmpty() && bare.done)
        assertEquals(day to null, bare.draft(berlin).let { it.dueDate to it.dueTime })
    }

    @Test
    fun aRepeatingTaskKeepsADateToRepeatFrom() {
        val fields = """"status":"NEEDS-ACTION","priority":0,"due":"2026-12-21","rrule":"FREQ=DAILY""""
        val t = task(fields)
        val without = t.draft(london).copy(dueDate = null)
        assertEquals(setOf(TaskProblem.REPEAT_NEEDS_DATE), t.problems(without))
        assertTrue(task("""$fields,"start":"2026-12-20"""").problems(without).isEmpty())
    }

    @Test
    fun anythingMalformedIsRefused() {
        for ((component, bad) in listOf(
            "VEVENT" to """{"title":"t","notes":"","location":"","repeat":{"freq":""},"alone":false}""",
            "VEVENT" to """{"title":"t","notes":"","location":"","editable":true,"alone":false}""",
            "VEVENT" to """{"title":"t","notes":"","location":"","editable":true,"repeat":{"freq":"hourly"},"alone":false}""",
            "VEVENT" to """{"title":"t","notes":"","location":"","editable":true,"repeat":{"freq":"weekly","weekdays":["XX"]},"alone":false}""",
            "VEVENT" to """{"title":"t","notes":"","location":"","editable":true,"repeat":{"freq":""},"alone":false,"series_start":"soon","series_end":"later","all_day":false}""",
            "VTODO" to """{"title":"t","notes":"","editable":true,"task":null}""",
            "VTODO" to """{"title":"t","notes":"","editable":true,"task":{"status":"NEEDS-ACTION","due":"soon"}}""",
            "VJOURNAL" to "{}",
        )) {
            assertThrows(Exception::class.java, { StoredEntry.parse(component, bad) }, bad)
        }
    }

    @Test
    fun theListShowsWhatIsDueFirst() {
        fun item(name: String, fields: String, title: String = name) = TaskItem(EventId("cal", name), "Home", task(fields, title))
        val all = listOf(
            item("later", """"status":"NEEDS-ACTION","priority":0,"due":"2026-12-24""""),
            item("never", """"status":"NEEDS-ACTION","priority":0,"due":"""""),
            item("never-high", """"status":"NEEDS-ACTION","priority":1,"due":"""""),
            item("b", """"status":"NEEDS-ACTION","priority":0,"due":"2026-12-21T00:00:00Z"""", title = "Beta"),
            item("a", """"status":"IN-PROCESS","priority":0,"due":"2026-12-21"""", title = "alpha"),
            item("old", """"status":"COMPLETED","priority":0,"due":"","completed_at":"2026-12-01T00:00:00Z""""),
            item("new", """"status":"COMPLETED","priority":0,"due":"2026-12-01","completed_at":"2026-12-02T00:00:00Z""""),
            item("off", """"status":"CANCELLED","priority":0,"due":"""""),
        )
        assertEquals(listOf("a", "b", "later", "never-high", "never"), TaskList.open(all).map { it.id.name })
        assertEquals(listOf("new", "old"), TaskList.done(all).map { it.id.name })
        val now = Instant.parse("2026-12-22T00:00:00Z")
        assertEquals(setOf("a", "b"), all.filter { TaskList.overdue(it.task, now) }.map { it.id.name }.toSet())
        assertFalse(TaskList.overdue(all.last().task, now))
    }
}
