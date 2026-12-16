package org.kysecurity.calendar.core.view

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.LocalStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Expands one readable skeleton over `[from, to)` for a viewer in [zone] and returns the Go core's
 * JSON occurrences (`clientcore.Occurrence`). The app implements it with the Go core AAR
 * (`Mobile.expandSkeleton`); Kotlin never reads the Calendar format (design §3.1).
 */
fun interface SkeletonExpander {
    fun expand(skeleton: ByteArray, from: Instant, to: Instant, zone: ZoneId): String
}

/** A calendar the views show, by its server ID and the name its label speaks (design §10). */
data class CalendarRef(val id: String, val name: String)

/**
 * The occurrences of a calendar's synced events, laid out without opening anything (design §5.2):
 * every verified stored object's skeleton is expanded over the visible window. Unverified and
 * quarantined rows are never shown. The skeleton carries no title (EE3), so each occurrence shows
 * [untitled] until its content is opened.
 */
class SyncedOccurrences(private val store: LocalStore, private val expander: SkeletonExpander) {
    fun occurrences(calendars: List<CalendarRef>, from: LocalDate, days: Int, zone: ZoneId, untitled: String): List<Occurrence> {
        val start = from.atStartOfDay(zone).toInstant()
        val end = from.plusDays(days.toLong()).atStartOfDay(zone).toInstant()
        return calendars.flatMap { cal ->
            store.verified(cal.id).flatMap { obj ->
                // One object the core can't expand, or that expands to something malformed, is
                // left out on its own; it never hides the rest of the calendar.
                runCatching {
                    OccurrenceJson.parse(
                        expander.expand(obj.skeleton.toByteArray(Charsets.UTF_8), start, end, zone),
                        keyPrefix = "${cal.id}/${obj.name}", title = untitled, calendar = cal.name,
                    )
                }.getOrDefault(emptyList())
            }
        }
    }
}

/** Reads the Go core's occurrence JSON at the boundary: every field has its exact type. */
object OccurrenceJson {
    fun parse(json: String, keyPrefix: String, title: String, calendar: String): List<Occurrence> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val rid = if (o.has("recurrence_id")) o.string("recurrence_id") else ""
            val time = if (o.bool("all_day")) {
                Occurrence.AllDay(LocalDate.parse(o.string("first_date")), LocalDate.parse(o.string("end_date")))
            } else {
                Occurrence.Timed(Instant.ofEpochMilli(o.long("start_ms")), Instant.ofEpochMilli(o.long("end_ms")))
            }
            Occurrence("$keyPrefix/${o.string("uid")}/$rid", title, calendar, time)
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
