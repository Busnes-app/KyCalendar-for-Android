package org.kysecurity.calendar.core.open

import java.nio.ByteBuffer

/** The account isn't the one this phone kept, or nothing here can say that it is. */
class AccountChanged : Exception("the account isn't the kept one")

/**
 * What this phone keeps of one account so that its calendars open without a sign-in.
 *
 * - [floor]: the account and calendars as last verified. No secret, but nothing older is accepted
 *   again, so it stays when the keys go and only the person's own sign-out or removal deletes it.
 * - [keys]: the calendars' keys, for one sign-in and only while the phone is unlocked. The account's
 *   own keys are never kept.
 *
 * The floor is always written before the keys that belong to it.
 */
class CalendarKeys(private val floor: SealedRecord, private val keys: SealedRecord) {
    /**
     * Empty when the phone has kept nothing of the account yet. A floor that can't be opened, or is
     * missing beside kept keys, is never taken for that: it throws [AccountChanged].
     */
    fun floor(): ByteArray {
        val kept = try {
            floor.read()
        } catch (_: UnreadableRecord) {
            throw AccountChanged()
        }
        if (kept == null && keys.exists) throw AccountChanged()
        return kept ?: ByteArray(0)
    }

    /** Written only when it says something new, for each write makes a key. */
    fun raise(next: ByteArray, now: ByteArray = floor()) {
        if (!next.contentEquals(now)) floor.write(next)
    }

    /** Zeroes [secret]. */
    fun store(signInId: String, safetyNumber: String, secret: ByteArray) {
        val number = safetyNumber.toByteArray()
        val plain = ByteBuffer.allocate(Short.SIZE_BYTES + number.size + secret.size).putShort(number.size.toShort()).put(number).put(secret).array()
        try {
            keys.write(plain, signInId.toByteArray())
        } finally {
            plain.fill(0)
            secret.fill(0)
        }
    }

    /** The keys of the sign-in [signInId], or null when there are none. Throws [UnreadableRecord] for another's. */
    fun open(signInId: String): Stored? {
        val plain = keys.read(signInId.toByteArray()) ?: return null
        try {
            val length = if (plain.size < Short.SIZE_BYTES) -1 else ByteBuffer.wrap(plain).short.toInt()
            val end = Short.SIZE_BYTES + length
            if (length < 0 || end > plain.size) throw UnreadableRecord()
            return Stored(String(plain, Short.SIZE_BYTES, length), plain.copyOfRange(end, plain.size))
        } finally {
            plain.fill(0)
        }
    }

    /** [secret] is whoever's called [open] to zero; the core's `openKept` does. */
    class Stored(val safetyNumber: String, val secret: ByteArray)

    fun deleteKeys() = keys.delete()
    fun deleteFloor() = floor.delete()
}
