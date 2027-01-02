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
import org.kysecurity.calendar.core.session.MemoryMark
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class DraftKeeperTest {
    private val file = MemoryRecordFile()
    private val over = MemoryMark()
    private val keys = MemoryKeys()
    private val generation = Generation()
    private val drafts = DraftKeeper({ SealedRecord("draft.$it.", file, keys) }, { over }, generation)
    private val home get() = drafts.home { "a" }!!
    private fun write(turn: DraftKeeper.Turn, text: String) = drafts.write(turn) { text.toByteArray() }
    private fun read() = drafts.read(home)?.let { String(it) }

    @Test
    fun `the newest one asked for decides, whatever order they come in`() {
        val (first, second, third) = List(3) { drafts.next(home) }
        assertTrue(write(second, "Dentist"))
        assertTrue(write(first, "Den"))
        assertEquals("Dentist", read())
        assertFalse("Dentist" in String(file.bytes!!, Charsets.ISO_8859_1))
        assertTrue(drafts.clear(third))
        assertTrue(write(second, "Dentist"))
        assertNull(read())
        assertTrue(file.bytes == null && keys.held.isEmpty())
    }

    @Test
    fun `a text that has ended isn't offered again, also when it couldn't be deleted`() {
        write(drafts.next(home), "Dentist")
        keys.deleteFails = { true }
        val over = drafts.next(home).also(drafts::end)
        assertFalse(drafts.clear(over))
        assertNull(read())
        keys.deleteFails = { false }
        assertNull(read())
        assertTrue(keys.held.isEmpty())
    }

    @Test
    fun `another account can't open a text, even from the same bytes`() {
        write(drafts.next(home), "Dentist")
        val other = drafts.home { "b" }!!
        // Not with the same key at hand under its own name either.
        val key = keys.held.keys.single()
        keys.held[key.replace("draft.a.", "draft.b.")] = keys.held.getValue(key)
        assertNull(drafts.read(other))
        assertEquals("Dentist", read())
    }

    @Test
    fun `nothing is written for a sign-in that ended, and a failed write says so`() {
        val late = drafts.next(home)
        generation.raise()
        assertFalse(write(late, "Dentist"))
        assertNull(file.bytes)
        file.beforeWrite = { error("disk full") }
        assertFalse(write(drafts.next(home), "Dentist"))
        file.beforeWrite = {}
        assertTrue(write(drafts.next(home), "Dentist"))
        assertEquals("Dentist", read())
    }

    @Test
    fun `a write asked for before the text ended doesn't bring it back, one asked for after does`() {
        write(drafts.next(home), "Dentist")
        val late = drafts.next(home)
        val end = drafts.next(home).also(drafts::end)
        keys.deleteFails = { true }
        assertFalse(write(late, "Dentist at 9"))
        assertFalse(drafts.clear(end))
        assertFalse(write(drafts.next(home), "Doctor"))
        assertEquals("over", over.text)
        keys.deleteFails = { false }
        assertTrue(write(late, "Dentist at 9"))
        assertNull(file.bytes)
        assertEquals("over", over.text)
        assertTrue(write(drafts.next(home), "Doctor"))
        assertNull(over.text)
        assertEquals("Doctor", read())
    }

    @Test
    fun `without its mark a text still ends at once, and a sign-out leaves no mark`() {
        write(drafts.next(home), "Dentist")
        over.setFails = true
        val ended = drafts.next(home).also(drafts::end)
        // Even if the process dies before clear() runs, the file is already gone and a fresh keeper reads nothing.
        assertNull(file.bytes)
        val restarted = DraftKeeper({ SealedRecord("draft.$it.", file, keys) }, { over }, Generation())
        assertNull(restarted.read(restarted.home { "a" }!!))
        assertTrue(keys.held.isEmpty())
        assertTrue(drafts.clear(ended))
        over.setFails = false
        val late = drafts.next(home)
        generation.raise()
        drafts.end(late)
        assertNull(over.text)
        val now = drafts.next(home)
        over.onSet = generation::raise
        drafts.end(now)
        assertNull(over.text)
    }

    @Test
    fun `a text ends without waiting for one that is being sealed`() {
        val sealing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val turn = drafts.next(home)
        val writer = thread { drafts.write(turn) { sealing.countDown(); go.await(); "Dentist".toByteArray() } }
        sealing.await()
        val end = drafts.next(home)
        val ender = thread { drafts.end(end) }
        ender.join(5_000)
        val waited = ender.isAlive
        go.countDown()
        listOf(writer, ender).forEach { it.join(5_000) }
        assertFalse(waited || writer.isAlive)
        assertNull(read())
    }

    @Test
    fun `an older write still sealing cannot bring back a text after a fallback end without its mark`() {
        write(drafts.next(home), "Old")
        over.setFails = true
        val sealing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val turn = drafts.next(home)
        val writer = thread { drafts.write(turn) { sealing.countDown(); go.await(); "Dentist".toByteArray() } }
        sealing.await()
        val end = drafts.next(home)
        val ender = thread { drafts.end(end) }
        ender.join(5_000)
        val waited = ender.isAlive
        assertNull(file.bytes)
        go.countDown()
        listOf(writer, ender).forEach { it.join(5_000) }
        assertFalse(waited || writer.isAlive)
        assertNull(file.bytes)
        val restarted = DraftKeeper({ SealedRecord("draft.$it.", file, keys) }, { over }, Generation())
        assertNull(restarted.read(restarted.home { "a" }!!))
        assertTrue(keys.held.isEmpty())
    }
}
