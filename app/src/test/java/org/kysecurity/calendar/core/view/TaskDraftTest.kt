package org.kysecurity.calendar.core.view

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class TaskDraftTest {
    private val london = ZoneId.of("Europe/London")
    private val day = LocalDate.of(2026, 12, 21)

    @Test
    fun aTimedTaskBecomesTheCoresFields() {
        val d = TaskDraft(
            title = "  Send the report ", notes = "with\ttotals\n", dueDate = day, dueTime = LocalTime.of(17, 0),
            zone = london, done = true, priority = TaskPriority.HIGH, parent = "parent-uid",
        )
        assertTrue(d.problems().isEmpty())
        val f = JSONObject(d.toFields())
        assertEquals("Send the report", f.getString("title"), "the core trims the title, so the form sends it trimmed")
        assertEquals("with\ttotals\n", f.getString("notes"))
        assertEquals("COMPLETED", f.getString("status"))
        assertEquals(1, f.getInt("priority"))
        assertEquals("2026-12-21T17:00:00Z", f.getString("due"))
        assertEquals("Europe/London", f.getString("zone"))
        assertEquals("parent-uid", f.getString("parent"))
        // Summer time: the offset follows the zone on that date.
        assertEquals("2026-06-01T17:00:00+01:00", JSONObject(d.copy(dueDate = LocalDate.of(2026, 6, 1)).toFields()).getString("due"))
    }

    @Test
    fun aDateAloneIsAllDayAndNoDateRemovesTheDueDate() {
        val dated = JSONObject(TaskDraft(title = "Pay rent", dueDate = day, zone = london).toFields())
        assertEquals("2026-12-21", dated.getString("due"))
        assertFalse(dated.has("zone"), "an all-day due date has no zone")
        assertEquals("NEEDS-ACTION", dated.getString("status"))
        assertEquals(0, dated.getInt("priority"))
        assertFalse(dated.has("parent"))

        // Every field the editor owns is sent, so an edit that clears the date removes it.
        val undated = JSONObject(TaskDraft(title = "Pay rent", dueTime = LocalTime.NOON, zone = london).toFields())
        assertEquals("", undated.getString("due"))
        assertFalse(undated.has("zone"))
    }

    @Test
    fun theFormRefusesWhatTheCoreRefuses() {
        val ok = TaskDraft(title = "Task", zone = london)
        assertEquals(setOf(TaskProblem.NO_TITLE), ok.copy(title = "   ").problems())
        assertEquals(setOf(TaskProblem.TITLE_TOO_LONG), ok.copy(title = "é".repeat(501)).problems())
        assertTrue(ok.copy(title = "é".repeat(500)).problems().isEmpty())
        assertEquals(setOf(TaskProblem.NOTES_TOO_LONG), ok.copy(notes = "x".repeat(EventDraft.MAX_NOTES_BYTES + 1)).problems())
        // A title is one line; notes may hold newlines and tabs but no other control characters.
        assertEquals(setOf(TaskProblem.CONTROL_CHARACTERS), ok.copy(title = "a\tb").problems())
        assertEquals(setOf(TaskProblem.CONTROL_CHARACTERS), ok.copy(notes = "bell\u0007").problems())
        assertEquals(setOf(TaskProblem.YEAR_OUT_OF_RANGE), ok.copy(dueDate = LocalDate.of(9001, 1, 1)).problems())
    }

    @Test
    fun anEditSendsOnlyWhatChanged() {
        val stored = TaskDraft(title = "Pay", notes = "n", dueDate = day, dueTime = LocalTime.NOON, zone = london, priority = TaskPriority.HIGH)
        assertEquals(null, stored.toPatch(stored))
        assertEquals(null, stored.copy(title = "Pay ").toPatch(stored), "the core trims it")
        assertEquals("""{"status":"COMPLETED"}""", stored.copy(done = true).toPatch(stored))
        assertEquals("""{"due":""}""", stored.copy(dueDate = null, dueTime = null).toPatch(stored))
        assertEquals("""{"due":"2026-12-21"}""", stored.copy(dueTime = null).toPatch(stored))
        assertEquals(setOf("title", "notes", "priority", "due", "zone"),
            JSONObject(TaskDraft(title = "Buy", dueDate = day, dueTime = LocalTime.MIDNIGHT, zone = london).toPatch(stored)!!).keys().asSequence().toSet())
    }

    @Test
    fun whatIsNotSentIsNoProblem() {
        val stored = TaskDraft(title = "", notes = "bell\u0007", dueDate = LocalDate.of(1800, 1, 1), zone = london)
        assertTrue(stored.copy(done = true).problems(stored).isEmpty())
        assertEquals(setOf(TaskProblem.CONTROL_CHARACTERS), stored.copy(notes = "\u0007").problems(stored))
    }
}
