package org.kysecurity.calendar

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.view.TaskDraft
import org.kysecurity.calendar.core.view.TaskPriority
import org.kysecurity.calendar.gocore.mobile.Mobile
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * The task editor's fields go through the Go core on the phone: NewTask builds the task from
 * [TaskDraft.toFields], the due date, priority and status land in the skeleton the server reads,
 * and the title and notes stay in the base that gets sealed (EE3).
 */
@RunWith(AndroidJUnit4::class)
class GoCoreTaskDraftTest {
    private val london = ZoneId.of("Europe/London")
    private val now = Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()

    /** The task's VTODO properties from the skeleton, one unfolded line each. */
    private fun created(draft: TaskDraft): Pair<List<String>, String> {
        val split = Mobile.newTask(draft.toFields().toByteArray(), now)
        try {
            val todo = String(split.skeleton(), Charsets.UTF_8).replace("\r\n ", "").split("\r\n")
                .dropWhile { it != "BEGIN:VTODO" }.takeWhile { it != "END:VTODO" }
            return todo to String(split.base(), Charsets.UTF_8)
        } finally {
            split.close()
        }
    }

    @Test
    fun aTimedTaskKeepsItsDueTimeZoneAndPriority() {
        val draft = TaskDraft(
            title = "Send the report", notes = "with totals", dueDate = LocalDate.of(2026, 12, 21),
            dueTime = LocalTime.of(17, 0), zone = london, priority = TaskPriority.HIGH,
        )
        val (todo, base) = created(draft)
        assertTrue(todo.toString(), "DUE;TZID=Europe/London:20261221T170000" in todo)
        assertTrue(todo.toString(), "PRIORITY:1" in todo)
        assertTrue(todo.toString(), "STATUS:NEEDS-ACTION" in todo)
        assertFalse("the title reached the server's skeleton", todo.any { "Send the report" in it })
        assertTrue("the title is missing from the sealed base", "Send the report" in base)
        assertTrue("the notes are missing from the sealed base", "with totals" in base)
    }

    @Test
    fun aDoneTaskWithADateAloneIsCompletedAndAllDay() {
        val (todo, _) = created(TaskDraft(title = "Pay rent", dueDate = LocalDate.of(2026, 12, 21), zone = london, done = true))
        assertTrue(todo.toString(), "DUE;VALUE=DATE:20261221" in todo)
        assertTrue(todo.toString(), "STATUS:COMPLETED" in todo)
        assertEquals(listOf("COMPLETED:20261216T120000Z"), todo.filter { it.startsWith("COMPLETED:") })
    }

    @Test
    fun theCoreRefusesFieldsTheEditorNeverSends() {
        val fields = TaskDraft(title = "Pay rent", zone = london).toFields()
        // JUnit's assertion, not Kotlin's assert: ART runs with assertions disabled.
        assertTrue("trailing bytes after the fields were accepted", runCatching { Mobile.newTask("$fields}".toByteArray(), now) }.isFailure)
        val blank = TaskDraft(title = "   ", zone = london).toFields()
        assertTrue("a blank title was accepted", runCatching { Mobile.newTask(blank.toByteArray(), now) }.isFailure)
    }
}
