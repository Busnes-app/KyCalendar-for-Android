package org.kysecurity.calendar.core.remind

import org.json.JSONArray
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.strictLong
import org.kysecurity.calendar.core.sync.strictString
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.SkeletonExpander
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** When something starts: one notification each, however many events start then. */
data class Slot(val startMs: Long, val allDay: Boolean) {
    /** Names the notification. Other apps may be able to read it, so it says no more than the time. */
    val tag: String get() = (if (allDay) "day-" else "at-") + startMs
}

/** Rings at [atMs], and up to [untilMs] when the phone was off or asleep then. */
data class Reminder(val slot: Slot, val atMs: Long, val untilMs: Long)

/** What to do at one moment. */
data class ReminderPlan(
    val ring: List<Reminder>,
    /** The notifications that may stay; any other is about something moved, deleted, turned off or over. */
    val keep: Set<String>,
    /** The next reminder, or null when there is none within [LOOK_AHEAD_MS]. */
    val nextMs: Long?,
) {
    companion object {
        const val LOOK_AHEAD_MS = 48 * 3_600_000L
        private const val MINUTE_MS = 60_000L

        /** A timed event's reminder is of use a little longer than its start. */
        const val LATE_MS = 30 * MINUTE_MS

        /** All-day events have no start to count back from. */
        val ALL_DAY_AT: LocalTime = LocalTime.of(9, 0)
        val ALL_DAY_UNTIL: LocalTime = LocalTime.of(12, 0)

        fun of(reminders: List<Reminder>, handledMs: Long, nowMs: Long): ReminderPlan {
            val due = reminders.filter { it.atMs <= nowMs && nowMs <= it.untilMs }
            return ReminderPlan(
                ring = due.filter { it.atMs > handledMs }.sortedBy { it.atMs }.associateBy { it.slot }.values.toList(),
                keep = due.map { it.slot.tag }.toSet(),
                nextMs = reminders.map { it.atMs }.filter { it > nowMs && it <= nowMs + LOOK_AHEAD_MS }.minOrNull(),
            )
        }

        /**
         * The reminders around [nowMs] for the account's own calendars. Only times are read, from the
         * readable skeletons, so it works while the phone is locked. The server could send a wrong time
         * and cause a false reminder: the check against the sealed part needs the calendar's key, which a
         * locked phone doesn't have. A row that failed that check is left out.
         */
        // ponytail: expands every object at every look; keep the results by ETag if large calendars make it slow.
        fun reminders(store: LocalStore, expander: SkeletonExpander, choices: ReminderChoices, nowMs: Long, zone: ZoneId): List<Reminder> {
            val from = Instant.ofEpochMilli(nowMs - LATE_MS)
            val to = Instant.ofEpochMilli(nowMs + LOOK_AHEAD_MS + ReminderChoices.LEADS.max() * MINUTE_MS)
            val waiting = store.unverified().groupBy { it.calendar }
            return store.calendars().filter { it.own }.flatMap { cal ->
                (store.verified(cal.id) + waiting[cal.id].orEmpty()).flatMap { obj ->
                    val lead = choices.leadOf(EventId(cal.id, obj.name))
                    if (lead == null || obj.component != "VEVENT" || store.isQuarantined(cal.id, obj.name, obj.etag)) return@flatMap emptyList()
                    // One that can't be read is left out on its own.
                    runCatching {
                        parse(expander.expand(obj.skeleton.toByteArray(Charsets.UTF_8), from, to, zone, choices.address.orEmpty()), lead, zone)
                    }.getOrDefault(emptyList())
                }
            }.distinct()
        }

        private fun parse(json: String, lead: Int, zone: ZoneId): List<Reminder> {
            val all = JSONArray(json)
            return (0 until all.length()).map(all::getJSONObject).filterNot { it.flag("cancelled") || it.flag("declined") }.map { o ->
                if (o.get("all_day") as Boolean) {
                    val day = LocalDate.parse(o.strictString("first_date"))
                    fun at(time: LocalTime) = day.atTime(time).atZone(zone).toInstant().toEpochMilli()
                    Reminder(Slot(day.atStartOfDay(zone).toInstant().toEpochMilli(), allDay = true), at(ALL_DAY_AT), at(ALL_DAY_UNTIL))
                } else {
                    val start = o.strictLong("start_ms")
                    Reminder(Slot(start, allDay = false), start - lead * MINUTE_MS, start + LATE_MS)
                }
            }
        }

        /** Left out by the core when false. */
        private fun JSONObject.flag(key: String) = has(key) && get(key) as Boolean
    }
}
