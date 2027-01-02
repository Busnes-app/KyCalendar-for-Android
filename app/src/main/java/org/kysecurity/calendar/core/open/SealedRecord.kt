package org.kysecurity.calendar.core.open

import java.security.SecureRandom

/** The phone's keys, by name (Keystore in the app). */
interface KeyBox {
    /** The names of the keys that begin with [prefix]. */
    fun names(prefix: String): List<String>

    /** Makes the key [name] and seals with it. */
    fun seal(name: String, plain: ByteArray, aad: ByteArray): ByteArray
    fun open(name: String, sealed: ByteArray, aad: ByteArray): ByteArray

    /** Throws unless the key is gone. */
    fun delete(name: String)
}

/** One file, whose changes are on disk once a call returns. Every call throws when it can't do its work. */
interface RecordFile {
    /** Null when there is no such file. */
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun delete()
}

/** The record is there and doesn't open: another key, purpose or account, damaged, or its key is gone. */
class UnreadableRecord : Exception("the record can't be opened")

/**
 * One sealed record whose earlier versions can't be put back: every write makes a new key, the file
 * names it, and then the key before it is deleted. An earlier copy of the file names a key that no
 * longer exists.
 *
 * [prefix] belongs to this record alone; no key outside it is touched. Before the record is used, the
 * keys its file doesn't name are deleted. While one can't be, [read] and [write] throw, and the next
 * call tries again. A write cut short leaves the earlier or the new version, whole.
 */
class SealedRecord(private val prefix: String, private val file: RecordFile, private val keys: KeyBox) {
    val exists: Boolean get() = file.read() != null

    /** Null when nothing is kept. Throws [UnreadableRecord] when what is kept doesn't open. */
    fun read(aad: ByteArray = ByteArray(0)): ByteArray? {
        val bytes = file.read()
        val name = bytes?.let(::nameIn)
        // A file that names no key says nothing about which one is in use: every key stays.
        if (bytes != null && name == null) throw UnreadableRecord()
        dropAllBut(name)
        if (bytes == null) return null
        val sealed = bytes.copyOfRange(ID, bytes.size)
        // Keystore fails now and then for no reason of ours: only a second failure counts.
        return runCatching { keys.open(name!!, sealed, bound(aad)) }.recoverCatching { keys.open(name!!, sealed, bound(aad)) }
            .getOrElse { throw UnreadableRecord() }
    }

    fun write(plain: ByteArray, aad: ByteArray = ByteArray(0), commit: (() -> Unit) -> Boolean = { it(); true }): Boolean {
        val earlier = file.read()
        val used = earlier?.let(::nameIn)
        if (earlier == null || used != null) dropAllBut(used)
        val id = ByteArray(ID / 2).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val sealed = id.toByteArray() + keys.seal(prefix + id, plain, bound(aad))
        val written = commit { file.write(sealed) }
        if (written) dropAllBut(prefix + id) else dropAllBut(used)
        return written
    }

    /** The keys first: without them the file is nothing. */
    fun delete() {
        dropAllBut(null)
        file.delete()
    }

    /** Deletes only the file, without touching Keystore. Leftover keys are cleaned up on the next read, write or delete. */
    fun dropFile() = file.delete()

    private fun dropAllBut(name: String?) = keys.names(prefix).filter { it != name }.forEach(keys::delete)

    private fun nameIn(bytes: ByteArray): String? =
        bytes.takeIf { it.size > ID }?.copyOf(ID)?.takeIf { id -> id.all { it.toInt().toChar() in HEX } }?.let { prefix + String(it) }

    /** Binds what is sealed to its purpose and account, both in [prefix], and to [aad]. */
    private fun bound(aad: ByteArray) = "$FORMAT/$prefix/".toByteArray() + aad

    private companion object {
        const val FORMAT = "v1"
        const val ID = 32
        const val HEX = "0123456789abcdef"
    }
}
