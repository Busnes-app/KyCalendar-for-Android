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
enum class TaskProblem { NO_TITLE, TITLE_TOO_LONG, NOTES_TOO_LONG, CONTROL_CHARACTERS, YEAR_OUT_OF_RANGE, REPEAT_NEEDS_DATE }

/**
 * One task as the editor holds it: a due date with an optional time in [zone], completion,
 * priority and, for a subtask, its [parent]'s UID. [toFields] gives the JSON `tasks.Fields` the
 * Go core's NewTask takes, [toPatch] the one for EditTask.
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
    /**
     * The same limits as tasks.ParsePatch, so the form never offers what the core refuses. Only what
     * differs from [stored] is sent, so only that can be wrong.
     */
    fun problems(stored: TaskDraft? = null): Set<TaskProblem> = buildSet {
        if (title != stored?.title) {
            if (title.isBlank()) add(TaskProblem.NO_TITLE)
            if (title.trim().toByteArray().size > EventDraft.MAX_TITLE_BYTES) add(TaskProblem.TITLE_TOO_LONG)
            if (title.any { it.isISOControl() }) add(TaskProblem.CONTROL_CHARACTERS)
        }
        if (notes != stored?.notes) {
            if (notes.toByteArray().size > EventDraft.MAX_NOTES_BYTES) add(TaskProblem.NOTES_TOO_LONG)
            if (notes.any { it.isISOControl() && it != '\n' && it != '\t' }) add(TaskProblem.CONTROL_CHARACTERS)
        }
        if (dueDate != null && dueDate != stored?.dueDate && dueDate.year !in 1900..9000) add(TaskProblem.YEAR_OUT_OF_RANGE)
    }

    private fun sameDue(o: TaskDraft) = dueDate == o.dueDate && dueTime == o.dueTime

    /**
     * What differs from [stored], as the patch `tasks.Fields` the Go core's EditTask takes: a field
     * left out stays as it is, also where the editor shows it only roughly (a priority of 3, a task
     * in progress, the due time's own zone). Null when nothing differs.
     */
    fun toPatch(stored: TaskDraft): String? {
        val o = JSONObject()
        if (title.trim() != stored.title.trim()) o.put("title", title.trim())
        if (notes != stored.notes) o.put("notes", notes)
        if (done != stored.done) o.put("status", status)
        if (priority != stored.priority) o.put("priority", priority.value)
        if (!sameDue(stored)) o.putDue()
        return if (o.length() == 0) null else o.toString()
    }

    private val status get() = if (done) "COMPLETED" else "NEEDS-ACTION"

    private fun JSONObject.putDue() {
        when {
            dueDate == null -> put("due", "")
            dueTime == null -> put("due", dueDate.toString())
            else -> put("due", ZonedDateTime.of(dueDate, dueTime, zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).put("zone", zone.id)
        }
    }

    /**
     * Every field the editor owns, for a new task: no due date sends "", a date alone is an all-day
     * due date, and a time adds the zone.
     */
    fun toFields(): String {
        val o = JSONObject()
            .put("title", title.trim())
            .put("notes", notes)
            .put("status", status)
            .put("priority", priority.value)
        o.putDue()
        parent?.let { o.put("parent", it) }
        return o.toString()
    }
}
