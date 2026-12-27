package org.kysecurity.calendar.core.view

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class EventViewTest {
    private fun json(rest: String = "", alone: Boolean = false) =
        """{"title":"Series","notes":"n","location":"l","editable":true,"alone":$alone$rest}"""

    private fun cancelled(rest: String, id: String = "") = EventView.parse(json(rest)).at(id)!!.second.cancelled

    @Test
    fun `an occurrence has the series' text unless it was changed`() {
        val view = EventView.parse(json(""","overrides":{"r1":{"title":"Other","notes":"","location":"m"}}"""))
        assertEquals("Series" to EventDetails("l", "n"), view.at(""))
        assertEquals("Series" to EventDetails("l", "n"), view.at("r2"))
        assertEquals("Other" to EventDetails("m", ""), view.at("r1"))
    }

    @Test
    fun `a changed occurrence without its series is all there is`() {
        val view = EventView.parse(json(""","overrides":{"r1":{"title":"Other","notes":"","location":""}}""", alone = true))
        assertEquals("Other", view.at("r1")!!.first)
        assertNull(view.at("r2"))
        assertNull(view.at(""))
    }

    @Test
    fun `cancelled comes from the occurrence or the whole meeting`() {
        val one = ""","overrides":{"r1":{"title":"","notes":"","location":"","cancelled":true}}"""
        assertEquals(true, cancelled(one, "r1"))
        assertEquals(false, cancelled(one, "r2"))
        fun meeting(ended: Boolean) = ""","meeting":{"organizer":"a@b","mine":false,"ended":$ended}"""
        assertEquals(false, cancelled(meeting(false)))
        assertEquals(true, cancelled(meeting(true)))
        assertEquals(true, cancelled(meeting(true) + ""","overrides":{"r1":{"title":"","notes":"","location":""}}""", "r1"))
    }

    @Test
    fun `the origin is kept with every occurrence`() {
        assertNull(EventView.parse(json()).at("")!!.second.origin)
        val room = EventView.parse(json(""","origin":{"booked":false,"room":true,"ended":true}"""))
        assertEquals(EventOrigin(booked = false, room = true, ended = true), room.at("")!!.second.origin)
        val booked = EventView.parse(json(""","origin":{"booked":true,"room":false,"ended":false,"email":"v@x","name":"V"}"""))
        assertEquals(EventOrigin(booked = true, room = false, ended = false, email = "v@x", name = "V"), booked.at("r")!!.second.origin)
    }

    @Test
    fun `a given name can't close its quotation marks or fill the screen`() {
        fun given(name: String, email: String = "a@b") = EventOrigin(booked = true, room = false, ended = false, email, name).givenName
        assertEquals("Ann Lee", given("  Ann\n\t Lee "))
        assertEquals("x). By Bob (y", given("x\u201d). By \u201cBob (y"))
        assertEquals(100, given("n".repeat(500))!!.length)
        assertNull(given("\u201c \u201d"))
        assertNull(given("a@b"))
    }

    @Test
    fun `a missing field or another type is refused`() {
        for (bad in listOf(
            "[]", "{}", """{"title":"t","notes":"n","location":"l"}""", """{"title":1,"notes":"n","location":"l","alone":false}""",
            """{"title":"t","notes":null,"location":"l","alone":false}""",
            json(""","overrides":[]"""), json(""","overrides":{"r1":{"title":"t"}}"""),
            json(""","overrides":{"r1":{"title":"t","notes":"","location":"","cancelled":"yes"}}"""),
            json(""","origin":{"booked":true}"""), json(""","meeting":{"mine":true}"""),
            json(""","origin":{"booked":true,"room":false,"ended":false,"email":1}"""),
        )) assertThrows(Exception::class.java, { EventView.parse(bad) }, bad)
    }
}
