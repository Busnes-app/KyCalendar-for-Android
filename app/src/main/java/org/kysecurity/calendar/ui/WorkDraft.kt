package org.kysecurity.calendar.ui

import org.json.JSONArray
import org.json.JSONObject
import org.kysecurity.calendar.core.edit.Attempt
import org.kysecurity.calendar.core.edit.Edit
import org.kysecurity.calendar.core.edit.EditSession
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.WorkerKeyJson
import org.kysecurity.calendar.core.view.EditScope
import org.kysecurity.calendar.core.view.EventDraft
import org.kysecurity.calendar.core.view.KeptTimes
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.RepeatPreset
import org.kysecurity.calendar.core.view.StoredEntry
import org.kysecurity.calendar.core.view.StoredEvent
import org.kysecurity.calendar.core.view.StoredTask
import org.kysecurity.calendar.core.view.TaskDraft
import org.kysecurity.calendar.core.view.TaskPriority
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Base64

/**
 * An editor as it is kept on disk, sealed: its text, the version it began from and a save without a clear answer.
 * Only this phone reads it, and only in this format's version; it never leaves the phone.
 */
internal object WorkDraft {
    const val EVENT = "VEVENT"
    const val TASK = "VTODO"
    private const val VERSION = 1

    /** Null for what has no text of its own. */
    fun encode(work: Work): ByteArray? {
        val out = JSONObject().put("v", VERSION).put("place", work.place)
        when (work) {
            is QuickWork -> return null
            is EventWork -> out.put("event", event(work.draft)).put("scope", work.scope.name).put("recurrence", work.recurrenceId)
                .put("viewer", work.viewer.id).putOpt("time", work.time?.let(::time))
            is TaskWork -> out.put("task", task(work.draft))
        }
        val kept = work.session.kept()
        out.put("name", kept.name).putOpt("base", kept.base?.let(::served))
        kept.sent?.let { (edit, attempt) ->
            when {
                edit is Edit.Write && attempt.body != null && attempt.sealed != null -> out.put("sent", sent(edit, attempt))
                edit is Edit.Write && attempt.deletion -> out.put("sent", sentDeletion(edit, attempt))
                edit == Edit.Delete && attempt.deletion -> out.put("sent", sentDeletion(null, attempt))
            }
        }
        return out.toString().toByteArray()
    }

    /**
     * [open] opens the version it began from. Where that doesn't open any more the text is there to copy, and
     * nothing can be saved. Throws when [bytes] aren't a kept editor.
     */
    fun decode(
        bytes: ByteArray, account: String, open: (ServerObject) -> StoredEntry?,
        session: (calendar: String, base: ServerObject?, component: String, name: String) -> EditSession,
    ): Work {
        val o = JSONObject(String(bytes))
        require(o.getInt("v") == VERSION) { "another format" }
        val place = o.getString("place")
        val base = o.optJSONObject("base")?.let(::served)
        val entry = base?.let(open)
        val component = if (o.has("event")) EVENT else TASK
        val s = session(place, base, component, o.getString("name"))
        val work = if (component == EVENT) {
            val draft = event(o.getJSONObject("event"))
            val stored = entry as? StoredEvent
            EventWork(
                account, s, place, stored, o.getString("recurrence"), o.optJSONObject("time")?.let(::time), ZoneId.of(o.getString("viewer")),
                draft.takeIf { stored == null }, lost = base != null && stored == null, restored = true,
            ).also {
                if (stored != null) it.about(EditScope.valueOf(o.getString("scope")))
                it.draft = draft
            }
        } else {
            val draft = task(o.getJSONObject("task"))
            val stored = entry as? StoredTask
            TaskWork(account, s, place, stored, stored?.draft(draft.zone) ?: draft, lost = base != null && stored == null, restored = true).also { it.draft = draft }
        }
        o.optJSONObject("sent")?.let {
            val (edit, attempt) = sent(it)
            // Text changed since that try is no part of it: it would be lost if the try turned out to have worked.
            // Its next save reads the entry first, so a try that did arrive shows as another version.
            if (edit == Edit.Delete || work.edit() == edit) s.resume(edit, attempt)
        }
        return work
    }

    private fun event(d: EventDraft) = JSONObject()
        .put("title", d.title).put("location", d.location).put("notes", d.notes).put("all_day", d.allDay)
        .put("start_date", "${d.startDate}").put("start_time", "${d.startTime}").put("end_date", "${d.endDate}").put("end_time", "${d.endTime}")
        .put("zone", d.zone.id).put("repeat", d.repeat.name).put("weekdays", JSONArray(d.weekdays.map { it.name }))
        .putOpt("kept", d.kept?.let { JSONObject().put("start", moment(it.start)).put("end", moment(it.end)) })

    private fun event(o: JSONObject) = EventDraft(
        o.getString("title"), o.getString("location"), o.getString("notes"), o.getBoolean("all_day"),
        LocalDate.parse(o.getString("start_date")), LocalTime.parse(o.getString("start_time")),
        LocalDate.parse(o.getString("end_date")), LocalTime.parse(o.getString("end_time")),
        ZoneId.of(o.getString("zone")), RepeatPreset.valueOf(o.getString("repeat")),
        o.getJSONArray("weekdays").let { all -> (0 until all.length()).map { DayOfWeek.valueOf(all.getString(it)) }.toSet() },
        o.optJSONObject("kept")?.let { KeptTimes(moment(it.getJSONObject("start")), moment(it.getJSONObject("end"))) },
    )

    private fun task(d: TaskDraft) = JSONObject()
        .put("title", d.title).put("notes", d.notes).putOpt("due_date", d.dueDate?.toString()).putOpt("due_time", d.dueTime?.toString())
        .put("zone", d.zone.id).put("done", d.done).put("priority", d.priority.name).putOpt("parent", d.parent)

    private fun task(o: JSONObject) = TaskDraft(
        o.getString("title"), o.getString("notes"), o.text("due_date")?.let(LocalDate::parse), o.text("due_time")?.let(LocalTime::parse),
        ZoneId.of(o.getString("zone")), o.getBoolean("done"), TaskPriority.valueOf(o.getString("priority")), o.text("parent"),
    )

    /** As an instant, so that a wall-clock time that comes twice stays the one it was. */
    private fun moment(t: ZonedDateTime) = JSONObject().put("at", "${t.toInstant()}").put("zone", t.zone.id)
    private fun moment(o: JSONObject) = Instant.parse(o.getString("at")).atZone(ZoneId.of(o.getString("zone")))

    private fun time(t: Occurrence.When): JSONObject = when (t) {
        is Occurrence.AllDay -> JSONObject().put("first", "${t.first}").put("end_date", "${t.endExclusive}")
        is Occurrence.Timed -> JSONObject().put("start", "${t.start}").put("end", "${t.end}")
    }

    private fun time(o: JSONObject): Occurrence.When =
        if (o.has("first")) {
            Occurrence.AllDay(LocalDate.parse(o.getString("first")), LocalDate.parse(o.getString("end_date")))
        } else {
            Occurrence.Timed(Instant.parse(o.getString("start")), Instant.parse(o.getString("end")))
        }

    private fun served(s: ServerObject) = JSONObject()
        .put("calendar", s.calendar).put("name", s.name).put("etag", s.etag).put("parts", s.partsVersion).put("skeleton", s.skeleton)
        .put("sealed", base64(s.sealed)).put("uid", s.uid).put("component", s.component)
        .put("worker_keys", JSONArray(WorkerKeyJson.encode(s.workerKeys))).putOpt("late", s.late?.let(::JSONArray))

    private fun served(o: JSONObject) = ServerObject(
        o.getString("calendar"), o.getString("name"), o.getString("etag"), o.getLong("parts"), o.getString("skeleton"),
        bytes(o, "sealed"), o.getString("uid"), o.getString("component"), WorkerKeyJson.parse(o.getJSONArray("worker_keys")),
        o.optJSONArray("late")?.let { all -> (0 until all.length()).map(all::getInt) },
    )

    private fun sent(edit: Edit.Write, a: Attempt) = JSONObject()
        .put("fields", edit.fields).putOpt("scope", edit.scope?.name).put("recurrence", edit.recurrenceId)
        .put("calendar", a.calendar).put("name", a.name).putOpt("base", a.base).putOpt("parts", a.baseParts)
        .put("body", base64(a.body!!)).put("sealed", base64(a.sealed!!)).putOpt("token", a.syncToken)

    private fun sentDeletion(edit: Edit.Write?, a: Attempt) = JSONObject()
        .put("delete", edit == null)
        .apply { if (edit != null) put("fields", edit.fields).putOpt("scope", edit.scope?.name).put("recurrence", edit.recurrenceId) }
        .put("calendar", a.calendar).put("name", a.name).putOpt("base", a.base).putOpt("parts", a.baseParts)
        .putOpt("token", a.syncToken)

    private fun sent(o: JSONObject): Pair<Edit, Attempt> {
        val edit: Edit = if (o.optBoolean("delete")) {
            Edit.Delete
        } else {
            Edit.Write(o.getString("fields"), o.text("scope")?.let(EditScope::valueOf), o.getString("recurrence"))
        }
        val body = if (o.has("body")) bytes(o, "body") else null
        val sealed = if (o.has("sealed")) bytes(o, "sealed") else null
        return edit to Attempt(
            o.getString("calendar"), o.getString("name"), o.text("base"), if (o.has("parts")) o.getLong("parts") else null,
            body, sealed, o.text("token"), unanswered = true,
        )
    }

    private fun JSONObject.text(key: String): String? = if (has(key)) getString(key) else null
    private fun base64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun bytes(o: JSONObject, key: String) = Base64.getDecoder().decode(o.getString(key))
}
