package org.kysecurity.calendar.core.view

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.ServerObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Expands one readable skeleton over `[from, to)` for a viewer in [zone] and returns the Go core's
 * JSON occurrences (`clientcore.Occurrence`). The app implements it with the Go core AAR
 * (`Mobile.expandSkeleton`); Kotlin never reads the Calendar format (design §3.1). Only with the viewer's
 * own address as [self] does an occurrence say that they declined it; empty when it isn't needed.
 */
fun interface SkeletonExpander {
    fun expand(skeleton: ByteArray, from: Instant, to: Instant, zone: ZoneId, self: String): String
}

/** A calendar the views show, by its server ID and the name its label speaks (design §10). */
data class CalendarRef(val id: String, val name: String)

/**
 * The occurrences of the open calendars' synced events. A stored object's readable skeleton says when;
 * [occurrences]' `read` opens the object and says what. A row is shown only once it has opened with its
 * calendar's key: the core checks there that the skeleton belongs to it. One that doesn't open, a
 * quarantined one and a task are left out.
 */
class SyncedOccurrences(private val store: LocalStore, private val expander: SkeletonExpander) {
    fun occurrences(
        calendars: List<CalendarRef>, from: LocalDate, days: Int, zone: ZoneId, untitled: String,
        read: (ServerObject) -> EventView?,
    ): List<Occurrence> {
        val start = from.atStartOfDay(zone).toInstant()
        val end = from.plusDays(days.toLong()).atStartOfDay(zone).toInstant()
        // No verifier has looked at them yet; opening them here is the same check.
        val waiting = store.unverified().groupBy { it.calendar }
        return calendars.flatMap { cal ->
            (store.verified(cal.id) + waiting[cal.id].orEmpty()).filter { it.component == EVENT && !store.isQuarantined(cal.id, it.name, it.etag) }.flatMap { obj ->
                // One object the core can't expand or open, or that reads as something malformed, is
                // left out on its own; it never hides the rest of the calendar.
                runCatching {
                    val expanded = expander.expand(obj.skeleton.toByteArray(Charsets.UTF_8), start, end, zone, self = "")
                    // Opened only when something of it is in the window.
                    val view by lazy(LazyThreadSafetyMode.NONE) { read(obj) }
                    OccurrenceJson.parse(expanded, EventId(cal.id, obj.name), calendar = cal.name) { recurrenceId ->
                        view?.at(recurrenceId)?.let { (title, details) -> title.ifBlank { untitled } to details }
                    }
                }.getOrDefault(emptyList())
            }
        }
    }

    private companion object {
        const val EVENT = "VEVENT"
    }
}

/** Reads the Go core's occurrence JSON at the boundary: every field has its exact type. */
object OccurrenceJson {
    /** [text] gives an occurrence its title and details by its recurrence ID, empty for none; null leaves it out. */
    fun parse(json: String, event: EventId, calendar: String, text: (recurrenceId: String) -> Pair<String, EventDetails?>?): List<Occurrence> {
        val arr = JSONArray(json)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val rid = if (o.has("recurrence_id")) o.string("recurrence_id") else ""
            val time = if (o.bool("all_day")) {
                Occurrence.AllDay(LocalDate.parse(o.string("first_date")), LocalDate.parse(o.string("end_date")))
            } else {
                Occurrence.Timed(Instant.ofEpochMilli(o.long("start_ms")), Instant.ofEpochMilli(o.long("end_ms")))
            }
            text(rid)?.let { (title, details) -> Occurrence("${event.calendar}/${event.name}/${o.string("uid")}/$rid", title, calendar, time, details, event, rid) }
        }
    }

    private fun JSONObject.string(key: String): String =
        (get(key) as? String)?.takeIf { it.isNotEmpty() } ?: throw JSONException("$key is not a non-empty string")

    private fun JSONObject.bool(key: String): Boolean = get(key) as? Boolean ?: throw JSONException("$key is not a boolean")

    private fun JSONObject.long(key: String): Long = when (val v = get(key)) {
        is Int -> v.toLong()
        is Long -> v
        else -> throw JSONException("$key is not an integer")
    }
}
