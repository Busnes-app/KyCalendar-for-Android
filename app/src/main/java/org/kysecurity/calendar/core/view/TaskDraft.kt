package org.kysecurity.calendar.core.view

import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** The priorities the editor offers, as RFC 5545 PRIORITY values (1 highest, 9 lowest, 0 none). */
enum class TaskPriority(val value: Int) { NONE(0), HIGH(1), MEDIUM(5), LOW(9) }

/** Why a task draft can't be saved yet. The Go core checks again; these only guide the form. */
enum class TaskProblem { NO_TITLE, TITLE_TOO_LONG, NOTES_TOO_LONG, CONTROL_CHARACTERS, YEAR_OUT_OF_RANGE }

/**
 * One task as the editor holds it: a due date with an optional time in [zone], completion,
 * priority and, for a subtask, its [parent]'s UID. [toFields] gives the JSON `tasks.Fields` the
 * Go core's NewTask and EditTask take.
 */
data class TaskDraft(
    val title: String = "",
    val notes: String = "",
    val dueDate: LocalDate? = null,
    val dueTime: LocalTime? = null,
    val zone: ZoneId,
    val done: Boolean = false,
    val priority: TaskPriority = TaskPriority.NONE,
    val parent: String? = null,
) {
    /** The same limits as tasks.ParsePatch, so the form never offers what the core refuses. */
    fun problems(): Set<TaskProblem> = buildSet {
        if (title.isBlank()) add(TaskProblem.NO_TITLE)
        if (title.trim().toByteArray().size > EventDraft.MAX_TITLE_BYTES) add(TaskProblem.TITLE_TOO_LONG)
        if (notes.toByteArray().size > EventDraft.MAX_NOTES_BYTES) add(TaskProblem.NOTES_TOO_LONG)
        if (title.any { it.isISOControl() } || notes.any { it.isISOControl() && it != '\n' && it != '\t' }) {
            add(TaskProblem.CONTROL_CHARACTERS)
        }
        if (dueDate != null && dueDate.year !in 1900..9000) add(TaskProblem.YEAR_OUT_OF_RANGE)
    }

    /**
     * Every field the editor owns, so an edit replaces them all: no due date sends "" (which
     * removes it), a date alone is an all-day due date, and a time adds the zone.
     */
    fun toFields(): String {
        val o = JSONObject()
            .put("title", title.trim())
            .put("notes", notes)
            .put("status", if (done) "COMPLETED" else "NEEDS-ACTION")
            .put("priority", priority.value)
        when {
            dueDate == null -> o.put("due", "")
            dueTime == null -> o.put("due", dueDate.toString())
            else -> o.put("due", ZonedDateTime.of(dueDate, dueTime, zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).put("zone", zone.id)
        }
        parent?.let { o.put("parent", it) }
        return o.toString()
    }
}
