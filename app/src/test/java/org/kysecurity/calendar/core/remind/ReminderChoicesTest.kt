package org.kysecurity.calendar.core.remind

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.view.EventId

class ReminderChoicesTest {
    private val full = ReminderChoices("mailto:me@example.com", true, 15, mapOf(EventId("cal", "a") to 60, EventId("cal", "b") to null), mapOf("at-5" to 4L), mapOf(EventId("cal", "a") to 6L), 123)

    @Test
    fun `what is written reads back the same`() {
        for (choices in listOf(ReminderChoices(), full, full.copy(address = null, lead = null))) {
            assertEquals(choices, ReminderChoices.decode(choices.encode()))
        }
    }

    @Test
    fun `nothing unknown is read`() {
        val whole = String(full.encode())
        val event = JSONObject().put("calendar", "cal").put("name", "a").put("lead", 7)
        for ((field, value) in listOf(
            "v" to 2, "answered" to "true", "answered" to 1, "lead" to 7, "lead" to "10", "lead" to -2, "changed" to "1", "rang" to JSONObject(), "address" to 5,
            "events" to JSONObject(), "events" to org.json.JSONArray().put(event), "events" to org.json.JSONArray().put("x"),
            "rang" to org.json.JSONArray().put(JSONObject().put("tag", "at-5").put("at", "4")), "passed" to JSONObject(),
            "passed" to org.json.JSONArray().put(JSONObject().put("calendar", "cal").put("name", "a").put("at", "4")),
        )) {
            assertThrows(Exception::class.java, { ReminderChoices.decode(JSONObject(whole).put(field, value).toString().toByteArray()) }, "$field: $value")
        }
        for (field in JSONObject(whole).keys()) {
            assertThrows(Exception::class.java, { ReminderChoices.decode(JSONObject(whole).apply { remove(field) }.toString().toByteArray()) }, "without $field")
        }
        assertThrows(Exception::class.java) { ReminderChoices.decode("no".toByteArray()) }
    }

    @Test
    fun `nothing rings before the person was asked`() {
        assertFalse(ReminderChoices().on)
        assertFalse(ReminderChoices(answered = true).on)
        assertTrue(ReminderChoices("mailto:me@example.com", answered = true).on)
        assertFalse(ReminderChoices("mailto:me@example.com", answered = true, lead = null).on)
        assertTrue(ReminderChoices("mailto:me@example.com", answered = true, lead = null, events = mapOf(EventId("cal", "a") to 5)).on)
        assertFalse(ReminderChoices("mailto:me@example.com", answered = true, lead = null, events = mapOf(EventId("cal", "a") to null)).on)
    }

    @Test
    fun `an event's own choice goes before the one for all`() {
        assertEquals(60, full.leadOf(EventId("cal", "a")))
        assertNull(full.leadOf(EventId("cal", "b")))
        assertEquals(15, full.leadOf(EventId("other", "a")))
    }
}
