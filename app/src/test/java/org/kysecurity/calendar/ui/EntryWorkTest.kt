package org.kysecurity.calendar.ui

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.edit.EditSession
import org.kysecurity.calendar.core.sync.FakeApi
import org.kysecurity.calendar.core.view.EditScope
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.StoredEntry
import org.kysecurity.calendar.core.view.StoredEvent
import org.kysecurity.calendar.core.view.StoredTask
import org.kysecurity.calendar.core.view.TaskDraft
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** What is asked of the core for what the person typed. */
class EntryWorkTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val rid = "20261228T080000Z"
    private val session = EditSession(FakeApi(), { _, _, _, _ -> null }, "cal", null, { null }, { "new.ics" })

    private val weekly = StoredEntry.parse(
        "VEVENT",
        """{"title":"Standup","notes":"n","location":"","date":"2026-12-21","editable":true,"repeat":{"freq":"weekly","weekdays":["MO"]},"zone":"Europe/Berlin",
            "series_start":"2026-12-21T08:00:00Z","series_end":"2026-12-21T08:15:00Z","all_day":false,"alone":false}""",
    ) as StoredEvent

    private fun event(recurrenceId: String = rid): EventWork {
        val start = Instant.parse("2026-12-28T08:00:00Z")
        return EventWork("me", session, "cal", weekly, recurrenceId, Occurrence.Timed(start, start.plusSeconds(900)), zone, null)
    }

    private fun task(fields: String) = StoredEntry.parse("VTODO", """{"title":"Pay","notes":"","date":"","editable":true,"task":{$fields}}""") as StoredTask
    private fun work(task: StoredTask) = TaskWork("me", session, "cal", task, task.draft(zone))

    @Test fun `one date is offered first and what was typed goes along to all of them`() {
        val w = event()
        assertEquals(EditScope.THIS to LocalDate.of(2026, 12, 28), w.scope to w.draft.startDate)
        assertFalse(w.changed)
        assertEquals(rid, w.edit().recurrenceId)

        w.draft = w.draft.copy(title = "Daily")
        w.about(EditScope.ALL)
        assertEquals("Daily" to LocalDate.of(2026, 12, 21), w.draft.title to w.draft.startDate)
        assertTrue(w.changed)
        assertEquals(EditScope.ALL to "", w.edit().scope to w.edit().recurrenceId)
        assertTrue(w.draft.sameSeries(w.stored!!))
    }

    @Test fun `an event is unchanged again once the text is put back`() {
        val w = event("")
        assertEquals(listOf(EditScope.ALL), w.scopes)
        w.draft = w.draft.copy(title = "x")
        assertTrue(w.changed)
        w.draft = w.draft.copy(title = "Standup")
        assertFalse(w.changed)
    }

    @Test fun `a new event has no scope`() {
        val w = EventWork("me", session, "cal", null, "", null, zone, newDraft(LocalDate.of(2026, 12, 21), zone))
        assertFalse(w.changed)
        assertNull(w.edit().scope)
        w.draft = w.draft.copy(startTime = LocalTime.of(7, 0))
        assertTrue(w.changed)
    }

    @Test fun `a task sends only what was changed`() {
        val w = work(task(""""status":"IN-PROCESS","priority":3"""))
        assertNull(w.edit())
        w.draft = w.draft.copy(title = "Pay rent")
        assertEquals("""{"title":"Pay rent"}""", w.edit()!!.fields)
    }

    @Test fun `mine over the other version makes the task say what mine says`() {
        val w = work(task(""""status":"NEEDS-ACTION""""))
        w.draft = w.draft.copy(title = "Pay rent")
        // Done over there, and not in the text the person chose to keep.
        val over = JSONObject(w.over(task(""""status":"COMPLETED""""))!!.fields)
        assertEquals(setOf("title", "status"), over.keys().asSequence().toSet())
        assertEquals("NEEDS-ACTION", over.getString("status"))
        w.draft = w.draft.copy(title = "Pay")
        assertNull(w.over(task(""""status":"NEEDS-ACTION"""")))
    }

    @Test fun `a new task sends every field`() {
        val w = TaskWork("me", session, "cal", null, TaskDraft("Pay", zone = zone))
        assertEquals("NEEDS-ACTION", JSONObject(w.edit()!!.fields).getString("status"))
    }

    @Test fun `what is being sent can't be changed or sent twice from the tap on`() {
        val w = event()
        w.type { w.draft = w.draft.copy(title = "Doctor") }
        assertTrue(w.send())
        assertFalse(w.open)
        w.type { w.draft = w.draft.copy(title = "too late") }
        assertEquals("Doctor", w.draft.title)
        assertFalse(w.send(), "a second tap sent it again")
        w.sent()
        w.type { w.draft = w.draft.copy(title = "Doctor 2") }
        assertEquals("Doctor 2", w.draft.title)
        assertTrue(w.send())
    }
}
