package org.kysecurity.calendar.core.open

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Real AES-GCM, keys in a map: what Keystore does, without Android. */
class MemoryKeys : KeyBox {
    val held = sortedMapOf<String, ByteArray>()
    var deleteFails: (String) -> Boolean = { false }
    var openFailures = 0

    override fun names(prefix: String) = held.keys.filter { it.startsWith(prefix) }
    override fun seal(name: String, plain: ByteArray, aad: ByteArray): ByteArray {
        check(name !in held)
        held[name] = ByteArray(32).also(SecureRandom()::nextBytes)
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        return iv + cipher(Cipher.ENCRYPT_MODE, name, iv, aad).doFinal(plain)
    }
    override fun open(name: String, sealed: ByteArray, aad: ByteArray): ByteArray {
        if (openFailures > 0) { openFailures--; error("Keystore is busy") }
        return cipher(Cipher.DECRYPT_MODE, name, sealed.copyOf(12), aad).doFinal(sealed, 12, sealed.size - 12)
    }
    override fun delete(name: String) {
        if (deleteFails(name)) throw IOException("key stays")
        held -= name
    }
    private fun cipher(mode: Int, name: String, iv: ByteArray, aad: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(held[name] ?: error("no key"), "AES"), GCMParameterSpec(128, iv))
        updateAAD(aad)
    }
}

class MemoryRecordFile(var bytes: ByteArray? = null) : RecordFile {
    var readFails = false
    var beforeWrite: () -> Unit = {}
    var afterWrite: () -> Unit = {}
    override fun read(): ByteArray? = if (readFails) throw IOException("no read") else bytes?.copyOf()
    override fun write(bytes: ByteArray) { beforeWrite(); this.bytes = bytes.copyOf(); afterWrite() }
    override fun delete() { bytes = null }
}

class SealedRecordTest {
    private val file = MemoryRecordFile()
    private val keys = MemoryKeys()
    private val record = SealedRecord("floor.a.", file, keys)
    private fun text(aad: String = "") = record.read(aad.toByteArray())?.let(::String)
    private fun write(text: String, aad: String = "") = record.write(text.toByteArray(), aad.toByteArray())

    @Test
    fun `what was written is read back, sealed, under one key`() {
        assertNull(text())
        assertFalse(record.exists)
        write("one"); write("two")
        assertEquals("two", text())
        assertTrue(record.exists)
        assertEquals(1, keys.held.size)
        assertFalse(String(file.bytes!!, Charsets.ISO_8859_1).contains("two"))
    }

    @Test
    fun `an earlier copy of the file never opens again once a write is over`() {
        write("one")
        val earlier = file.bytes!!
        write("two")
        file.bytes = earlier
        assertThrows(UnreadableRecord::class.java) { record.read() }
    }

    /** The one known limit: a write cut short between the new file and the delete, and the file before put back. */
    @Test
    fun `an earlier file put back before a cut-short write was cleaned up is the one that counts`() {
        write("one")
        val earlier = file.bytes!!
        file.afterWrite = { throw IOException("killed") }
        assertThrows(IOException::class.java) { write("two") }
        file.afterWrite = {}
        val later = file.bytes!!
        assertEquals(2, keys.held.size)
        file.bytes = earlier
        assertEquals("one", text())
        assertEquals(1, keys.held.size)
        file.bytes = later
        assertThrows(UnreadableRecord::class.java) { record.read() }
    }

    @Test
    fun `the file of another account, purpose or sign-in does not open`() {
        write("one", aad = "sign-in 1")
        assertThrows(UnreadableRecord::class.java) { text("sign-in 2") }
        assertEquals("one", text("sign-in 1"))
        // Even with the same key at hand under the other name.
        val id = String(file.bytes!!.copyOf(32))
        keys.held["floor.b.$id"] = keys.held.getValue("floor.a.$id")
        assertThrows(UnreadableRecord::class.java) { SealedRecord("floor.b.", file, keys).read("sign-in 1".toByteArray()) }
    }

    @Test
    fun `a write cut short leaves one whole version and one key`() {
        write("one")
        file.beforeWrite = { throw IOException("full") }
        assertThrows(IOException::class.java) { write("two") }
        file.beforeWrite = {}
        assertEquals("one", text())
        assertEquals(1, keys.held.size)

        file.afterWrite = { throw IOException("killed") }
        assertThrows(IOException::class.java) { write("two") }
        file.afterWrite = {}
        assertEquals("two", text())
        assertEquals(1, keys.held.size)
    }

    @Test
    fun `nothing is read while the key before it can't be deleted`() {
        write("one")
        val first = keys.held.keys.single()
        keys.deleteFails = { it == first }
        assertThrows(IOException::class.java) { write("two") }
        assertThrows(IOException::class.java) { record.read() }
        assertThrows(IOException::class.java) { write("three") }
        keys.deleteFails = { false }
        assertEquals("two", text())
        assertEquals(1, keys.held.size)
    }

    @Test
    fun `keys of other records stay`() {
        val other = SealedRecord("floor.b.", MemoryRecordFile(), keys).apply { write("b".toByteArray()) }
        write("one"); write("two"); text(); record.delete()
        assertArrayEquals("b".toByteArray(), other.read())
        assertEquals(1, keys.held.size)
    }

    @Test
    fun `deleting takes the keys before the file`() {
        write("one")
        keys.deleteFails = { true }
        assertThrows(IOException::class.java) { record.delete() }
        assertTrue(record.exists)
        keys.deleteFails = { false }
        record.delete()
        assertNull(text())
        assertTrue(keys.held.isEmpty())
    }

    @Test
    fun `a damaged file says so and deletes no key`() {
        write("one")
        val good = file.bytes!!
        for (bad in listOf(ByteArray(0), good.copyOf(32), good.copyOf().also { it[0] = 'x'.code.toByte() })) {
            file.bytes = bad
            assertThrows(UnreadableRecord::class.java) { record.read() }
            assertEquals(1, keys.held.size)
        }
        file.bytes = good.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }
        assertThrows(UnreadableRecord::class.java) { record.read() }
        file.bytes = good
        assertEquals("one", text())
    }

    @Test
    fun `a file that can't be read is a failure of its own, and one busy answer is asked again`() {
        write("one")
        file.readFails = true
        assertThrows(IOException::class.java) { record.read() }
        file.readFails = false
        keys.openFailures = 1
        assertEquals("one", text())
        keys.openFailures = 2
        assertThrows(UnreadableRecord::class.java) { record.read() }
        assertEquals("one", text())
    }
}
