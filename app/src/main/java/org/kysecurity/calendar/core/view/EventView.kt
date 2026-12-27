package org.kysecurity.calendar.core.view

import org.json.JSONException
import org.json.JSONObject

/** Who an event is from, when it isn't all the calendar holder's own. */
data class EventOrigin(
    /** Booked on a booking page, by [email], who gave [name]. */
    val booked: Boolean,
    /** The server added the video link. */
    val room: Boolean,
    /** Written by somebody whose access had ended. */
    val ended: Boolean,
    val email: String = "",
    val name: String = "",
) {
    /** [name] as somebody else typed it, fit to stand between quotation marks; null when it adds nothing to [email]. */
    val givenName: String?
        get() = name.replace(QUOTES, "").replace(SPACE, " ").trim().take(MAX_NAME).trim().takeIf { it.isNotEmpty() && it != email }

    private companion object {
        val QUOTES = Regex("[\u201c\u201d\u201e\u201f]")
        val SPACE = Regex("\\s+")
        const val MAX_NAME = 100
    }
}

/** What an occurrence says besides its title. */
data class EventDetails(
    val location: String = "",
    val notes: String = "",
    val cancelled: Boolean = false,
    val origin: EventOrigin? = null,
)

/**
 * An opened event as the Go core shows it (`clientcore.ReadItem`): plaintext, for memory only.
 * A changed occurrence has its own text in place of the series'.
 */
class EventView private constructor(
    private val series: Text,
    private val changed: Map<String, Text>,
    /** Only changed occurrences, without their series: any other occurrence has no text. */
    private val alone: Boolean,
    private val origin: EventOrigin?,
) {
    private class Text(val title: String, val location: String, val notes: String, val cancelled: Boolean)

    /** The title and the rest for one occurrence, or null when the event doesn't hold it. */
    fun at(recurrenceId: String): Pair<String, EventDetails>? {
        val text = changed[recurrenceId] ?: series.takeIf { !alone } ?: return null
        return text.title to EventDetails(text.location, text.notes, text.cancelled || series.cancelled, origin)
    }

    companion object {
        /** Reads the core's JSON at the boundary; throws when a field is missing or has another type. */
        fun parse(json: String): EventView {
            val o = JSONObject(json)
            val meeting = if (o.has("meeting")) o.getJSONObject("meeting") else null
            val changed = mutableMapOf<String, Text>()
            if (o.has("overrides")) {
                val all = o.getJSONObject("overrides")
                for (key in all.keys()) changed[key] = all.getJSONObject(key).let { it.text(it.flag("cancelled")) }
            }
            val origin = if (o.has("origin")) {
                o.getJSONObject("origin").let {
                    EventOrigin(it.bool("booked"), it.bool("room"), it.bool("ended"), it.string("email", ""), it.string("name", ""))
                }
            } else {
                null
            }
            return EventView(o.text(meeting?.bool("ended") == true), changed, o.bool("alone"), origin)
        }

        private fun JSONObject.text(cancelled: Boolean) = Text(string("title"), string("location"), string("notes"), cancelled)

        private fun JSONObject.string(key: String, missing: String? = null): String =
            if (missing != null && !has(key)) missing else get(key) as? String ?: throw JSONException("$key is not a string")

        private fun JSONObject.bool(key: String): Boolean = get(key) as? Boolean ?: throw JSONException("$key is not a boolean")

        /** Present only when true. */
        private fun JSONObject.flag(key: String): Boolean = has(key) && bool(key)
    }
}
