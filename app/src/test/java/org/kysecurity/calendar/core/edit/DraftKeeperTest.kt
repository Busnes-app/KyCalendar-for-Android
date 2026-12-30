package org.kysecurity.calendar.core.edit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.open.MemoryKeys
import org.kysecurity.calendar.core.open.MemoryRecordFile
import org.kysecurity.calendar.core.open.SealedRecord
import org.kysecurity.calendar.core.session.Generation

class DraftKeeperTest {
    private val file = MemoryRecordFile()
    private val keys = MemoryKeys()
    private val generation = Generation()
    private val drafts = DraftKeeper({ SealedRecord("draft.$it.", file, keys) }, generation)
    private fun write(turn: DraftKeeper.Turn, text: String) = drafts.write("a", turn) { text.toByteArray() }
    private fun read() = drafts.read("a")?.let { String(it) }

    @Test
    fun `the newest one asked for decides, whatever order they come in`() {
        val (first, second, third) = List(3) { drafts.next() }
        assertTrue(write(second, "Dentist"))
        assertTrue(write(first, "Den"))
        assertEquals("Dentist", read())
        assertFalse("Dentist" in String(file.bytes!!, Charsets.ISO_8859_1))
        assertTrue(drafts.clear("a", third))
        assertTrue(write(second, "Dentist"))
        assertNull(read())
        assertTrue(file.bytes == null && keys.held.isEmpty())
    }

    @Test
    fun `a text that has ended isn't offered again, also when it couldn't be deleted`() {
        write(drafts.next(), "Dentist")
        keys.deleteFails = { true }
        val over = drafts.next().also(drafts::end)
        assertFalse(drafts.clear("a", over))
        assertNull(read())
        keys.deleteFails = { false }
        assertNull(read())
        assertTrue(keys.held.isEmpty())
    }

    @Test
    fun `nothing is written for a sign-in that ended, and a failed write says so`() {
        val late = drafts.next()
        generation.raise()
        assertFalse(write(late, "Dentist"))
        assertNull(file.bytes)
        file.beforeWrite = { error("disk full") }
        assertFalse(write(drafts.next(), "Dentist"))
        file.beforeWrite = {}
        assertTrue(write(drafts.next(), "Dentist"))
        assertEquals("Dentist", read())
    }
}
