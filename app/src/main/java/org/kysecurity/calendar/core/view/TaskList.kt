package org.kysecurity.calendar.core.view

import java.time.Instant
import java.time.ZoneOffset

/** One task of a list, with the calendar it is in. */
data class TaskItem(val id: EventId, val calendar: String, val task: StoredTask)

/** The task list's rules, the same as the web's: what it shows, and in which order. */
object TaskList {
    /** Still to do: overdue first, then by due date, priority and title. A cancelled one is in neither list. */
    fun open(all: List<TaskItem>): List<TaskItem> = all.filter { it.task.status == "NEEDS-ACTION" || it.task.status == "IN-PROCESS" }
        .sortedWith(compareBy<TaskItem, Instant?>(nullsLast()) { moment(it.task.due) }.thenBy { if (it.task.priority == 0) 10 else it.task.priority }.then(TIE))

    /** The latest first. */
    fun done(all: List<TaskItem>): List<TaskItem> = all.filter { it.task.done }
        .sortedWith(compareByDescending<TaskItem> { it.task.completedAt ?: Instant.EPOCH }.then(TIE))

    fun overdue(task: StoredTask, now: Instant): Boolean = !task.done && moment(task.due)?.isBefore(now) == true

    /** A date alone counts from its midnight in UTC, as on the web. */
    private fun moment(due: StoredTask.Due?): Instant? = when (due) {
        null -> null
        is StoredTask.Due.Day -> due.date.atStartOfDay(ZoneOffset.UTC).toInstant()
        is StoredTask.Due.At -> due.moment
    }

    private val TIE = compareBy<TaskItem>({ it.task.title.lowercase() }, { it.id.calendar }, { it.id.name })
}
