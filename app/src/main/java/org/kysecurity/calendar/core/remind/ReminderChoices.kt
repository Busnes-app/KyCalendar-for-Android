package org.kysecurity.calendar.core.remind

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.objects
import org.kysecurity.calendar.core.sync.strictLong
import org.kysecurity.calendar.core.sync.strictString
import org.kysecurity.calendar.core.view.EventId

/**
 * What one account's reminders need and the person chose, on this phone only. Kept readable while the
 * phone is locked, so nothing else belongs in here: no title, no other person's address.
 */
data class ReminderChoices(
    /** The account's own address, to leave out what it declined. While it isn't known (null), nothing rings. */
    val address: String? = null,
    /** The person has answered the explaining screen. Nothing rings before. */
    val answered: Boolean = false,
    /** Minutes before the start, for every event without its own choice; null for off. */
    val lead: Int? = DEFAULT_LEAD,
    /** An event's own choice, null for off. A repeating event has one for the whole series. */
    val events: Map<EventId, Int?> = emptyMap(),
    /**
     * What rang lately: the [Slot.tag] with the time its reminder was due. That one and
     * an earlier one for the same start don't ring again. One for each start, not one time for all: a sync
     * may bring an event whose reminder was due before another one rang.
     */
    val rang: Map<String, Long> = emptyMap(),
    /**
     * Events whose choice changed lately, with the time: what was due for one up to then is passed over.
     * For each event, so that no other one's reminder is lost with it.
     */
    val passed: Map<EventId, Long> = emptyMap(),
    /** When the choice for all changed. The next look notes in [passed] the events this concerns; 0 when it has. */
    val changed: Long = 0,
) {
    init {
        require((events.values + lead).all { it == null || it in LEADS })
    }

    fun leadOf(event: EventId): Int? = if (event in events) events[event] else lead

    /** Whether anything could ring at all. */
    val on: Boolean get() = address != null && answered && (lead != null || events.values.any { it != null })

    fun encode(): ByteArray = JSONObject()
        .put("v", VERSION)
        .put("address", address.orEmpty())
        .put("answered", answered)
        .put("lead", lead ?: OFF)
        .put("events", JSONArray(events.map { (e, lead) -> JSONObject().put("calendar", e.calendar).put("name", e.name).put("lead", lead ?: OFF) }))
        .put("rang", JSONArray(rang.map { (tag, at) -> JSONObject().put("tag", tag).put("at", at) }))
        .put("passed", JSONArray(passed.map { (e, at) -> JSONObject().put("calendar", e.calendar).put("name", e.name).put("at", at) }))
        .put("changed", changed)
        .toString().toByteArray()

    companion object {
        val LEADS = listOf(0, 5, 10, 15, 30, 60)
        const val DEFAULT_LEAD = 10
        private const val VERSION = 1L
        private const val OFF = -1

        /** Throws on anything [encode] doesn't write. */
        fun decode(bytes: ByteArray): ReminderChoices {
            val o = JSONObject(String(bytes, Charsets.UTF_8))
            if (o.strictLong("v") != VERSION) throw JSONException("unknown version")
            return ReminderChoices(
                address = o.strictString("address").ifEmpty { null },
                answered = o.get("answered") as? Boolean ?: throw JSONException("answered is not a boolean"),
                lead = o.lead(),
                events = o.objects("events").associate { it.event() to it.lead() },
                rang = o.objects("rang").associate { it.strictString("tag") to it.strictLong("at") },
                passed = o.objects("passed").associate { it.event() to it.strictLong("at") },
                changed = o.strictLong("changed"),
            )
        }

        private fun JSONObject.event() = EventId(strictString("calendar"), strictString("name"))

        private fun JSONObject.lead(): Int? {
            val lead = strictLong("lead")
            if (lead == OFF.toLong()) return null
            return LEADS.firstOrNull { it.toLong() == lead } ?: throw JSONException("unknown lead")
        }
    }
}
