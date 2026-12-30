package org.kysecurity.calendar.core.view

import org.json.JSONException
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Why the person can't change an entry on this phone. */
enum class EditLock { GONE, SHARED, SUBSCRIBED, GUESTS, BOOKED, ROOM, NOT_ALL_YOURS, UNREADABLE, KEY_DUE, SIGN_IN }

/** What an edit of a repeating event is about, in the core's words. */
enum class EditScope(val wire: String) { THIS("this"), ALL("all") }

/** An opened entry as the editor needs it (`clientcore.ReadItem`): plaintext, for memory only. */
sealed interface StoredEntry {
    /** Null when it can be changed here. */
    val lock: EditLock?

    companion object {
        /** Reads the core's JSON for an object of [component]; throws when a field is missing or has another type. */
        fun parse(component: String, json: String): StoredEntry = JSONObject(json).let {
            when (component) {
                "VEVENT" -> StoredEvent.read(it)
                "VTODO" -> StoredTask.read(it)
                else -> throw JSONException("$component is neither an event nor a task")
            }
        }

        internal fun lock(o: JSONObject): EditLock? {
            val origin = if (o.has("origin")) o.getJSONObject("origin") else null
            return when {
                o.has("meeting") -> EditLock.GUESTS
                origin?.bool("booked") == true -> EditLock.BOOKED
                origin?.bool("room") == true -> EditLock.ROOM
                origin?.bool("ended") == true || !o.bool("editable") -> EditLock.NOT_ALL_YOURS
                else -> null
            }
        }
    }
}

class StoredEvent private constructor(
    override val lock: EditLock?,
    private val series: Text,
    private val changed: Map<String, Text>,
    /** Only changed occurrences, without their series. */
    private val alone: Boolean,
    private val repeat: RepeatPreset,
    private val weekdays: Set<DayOfWeek>,
) : StoredEntry {
    /** [time] is null where the core couldn't read it, and [zone] empty where the times name none. */
    private class Text(val title: String, val location: String, val notes: String, val time: Occurrence.When?, val zone: String)

    val title get() = series.title
    val location get() = series.location
    val notes get() = series.notes
    val repeats get() = repeat != RepeatPreset.NONE

    /** What an edit from the occurrence [recurrenceId] can be about; the first one is offered first. */
    fun scopes(recurrenceId: String): List<EditScope> = when {
        recurrenceId.isEmpty() -> listOf(EditScope.ALL)
        alone -> listOf(EditScope.THIS)
        else -> EditScope.entries
    }

    /**
     * The editor's draft for the occurrence [recurrenceId], or for the whole event. [time] is that occurrence's, as
     * the core expanded it: an unchanged one has no times of its own here. A time in no zone the
     * phone knows is shown in the [viewer]'s.
     */
    fun draft(scope: EditScope, recurrenceId: String, time: Occurrence.When, viewer: ZoneId): EventDraft {
        val own = changed[recurrenceId]
        return if (scope == EditScope.THIS) {
            val text = own ?: series
            draft(text, time, zone(text.zone) ?: zone(series.zone) ?: viewer)
        } else {
            draft(series, series.time ?: time, zone(series.zone) ?: viewer).copy(repeat = repeat, weekdays = weekdays)
        }
    }

    /** When the occurrence, or the whole event, is; null where that isn't said here. */
    fun time(scope: EditScope, recurrenceId: String): Occurrence.When? = if (scope == EditScope.THIS) changed[recurrenceId]?.time else series.time

    companion object {
        private val DAYS = EventDraft.WEEKDAY_CODES.entries.associate { (day, code) -> code to day }

        internal fun read(o: JSONObject): StoredEvent {
            val changed = mutableMapOf<String, Text>()
            if (o.has("overrides")) {
                val all = o.getJSONObject("overrides")
                for (key in all.keys()) changed[key] = all.getJSONObject(key).let { text(it, "start", "end") }
            }
            val r = o.getJSONObject("repeat")
            val freq = r.string("freq")
            val days = if (r.has("weekdays") && !r.isNull("weekdays")) r.getJSONArray("weekdays") else null
            return StoredEvent(
                StoredEntry.lock(o),
                text(o, "series_start", "series_end"),
                changed,
                o.bool("alone"),
                RepeatPreset.entries.firstOrNull { it.freq == freq } ?: throw JSONException("unknown repeat"),
                (0 until (days?.length() ?: 0)).map { DAYS[days!!.get(it)] ?: throw JSONException("unknown weekday") }.toSet(),
            )
        }

        private fun text(o: JSONObject, start: String, end: String): Text {
            val time = when {
                !o.has(start) -> null
                o.bool("all_day") -> Occurrence.AllDay(LocalDate.parse(o.string(start)), LocalDate.parse(o.string(end)))
                else -> Occurrence.Timed(Instant.parse(o.string(start)), Instant.parse(o.string(end)))
            }
            return Text(o.string("title"), o.string("location"), o.string("notes"), time, o.string("zone", ""))
        }

        /** The zone the core would take back, as the web decides it too. */
        private fun zone(id: String): ZoneId? = id.takeIf { '/' in it || it == "UTC" }?.let { runCatching { ZoneId.of(it) }.getOrNull() }

        private fun draft(text: Text, time: Occurrence.When, zone: ZoneId): EventDraft = when (time) {
            is Occurrence.AllDay -> EventDraft(
                text.title, text.location, text.notes, allDay = true,
                startDate = time.first, endDate = time.endExclusive.minusDays(1), zone = zone,
            )
            is Occurrence.Timed -> {
                val start = time.start.atZone(zone)
                val end = time.end.atZone(zone)
                EventDraft(
                    text.title, text.location, text.notes, startDate = start.toLocalDate(), startTime = start.toLocalTime(),
                    endDate = end.toLocalDate(), endTime = end.toLocalTime(), zone = zone, kept = KeptTimes(start, end),
                )
            }
        }
    }
}

/** What a task has that the editor doesn't offer. An edit leaves it as it is. */
enum class TaskExtra { IN_PROGRESS, CANCELLED, START, LENGTH, TAGS, REPEAT, REMINDERS, SUBTASK }

class StoredTask private constructor(
    override val lock: EditLock?,
    val title: String,
    val notes: String,
    val status: String,
    val priority: Int,
    /** A date, or a moment; null without one. */
    val due: Due?,
    val completedAt: Instant?,
    val extras: Set<TaskExtra>,
) : StoredEntry {
    sealed interface Due {
        data class Day(val date: LocalDate) : Due
        data class At(val moment: Instant) : Due
    }

    val done get() = status == "COMPLETED"
    val repeats get() = TaskExtra.REPEAT in extras

    fun draft(viewer: ZoneId): TaskDraft {
        val at = (due as? Due.At)?.moment?.atZone(viewer)
        return TaskDraft(
            title, notes, dueDate = (due as? Due.Day)?.date ?: at?.toLocalDate(), dueTime = at?.toLocalTime(), zone = viewer, done = done,
            priority = when (priority) {
                0 -> TaskPriority.NONE
                in 1..4 -> TaskPriority.HIGH
                5 -> TaskPriority.MEDIUM
                else -> TaskPriority.LOW
            },
        )
    }

    /** [TaskDraft.problems] of an edit of this task: a repeating one keeps a date to repeat from. */
    fun problems(draft: TaskDraft): Set<TaskProblem> = draft.problems(draft(draft.zone)) +
        if (repeats && TaskExtra.START !in extras && draft.dueDate == null) setOf(TaskProblem.REPEAT_NEEDS_DATE) else emptySet()

    companion object {
        internal fun read(o: JSONObject): StoredTask {
            val t = o.getJSONObject("task")
            val status = t.string("status")
            val due = t.string("due", "")
            val completed = t.string("completed_at", "")
            fun number(key: String) = if (t.has(key)) t.getInt(key) else 0
            fun any(key: String) = t.has(key) && !t.isNull(key) && t.getJSONArray(key).length() > 0
            return StoredTask(
                StoredEntry.lock(o), o.string("title"), o.string("notes"), status, number("priority"),
                when {
                    due.isEmpty() -> null
                    due.length == DATE -> Due.Day(LocalDate.parse(due))
                    else -> Due.At(Instant.parse(due))
                },
                if (completed.isEmpty()) null else Instant.parse(completed),
                buildSet {
                    if (status == "IN-PROCESS") add(TaskExtra.IN_PROGRESS)
                    if (status == "CANCELLED") add(TaskExtra.CANCELLED)
                    if (t.string("start", "").isNotEmpty()) add(TaskExtra.START)
                    if (number("duration_min") > 0 || number("estimate_min") > 0) add(TaskExtra.LENGTH)
                    if (any("tags")) add(TaskExtra.TAGS)
                    if (t.string("rrule", "").isNotEmpty()) add(TaskExtra.REPEAT)
                    if (any("reminders")) add(TaskExtra.REMINDERS)
                    if (t.string("parent", "").isNotEmpty()) add(TaskExtra.SUBTASK)
                },
            )
        }

        private const val DATE = 10
    }
}
