package org.kysecurity.calendar.core.open

/** Why the core opens nothing, in its own fixed words. */
enum class Refusal(val word: String) {
    /** The account isn't the one this phone kept, or the server shows an older or different one. */
    ACCOUNT("account"),

    /** The calendar has a newer key than the kept ones: a sign-in brings it. */
    NEW_KEY("new-key"),

    /** Shared with somebody: not opened from kept keys. */
    SHARED("shared"),

    /** The server shows an older state of the calendar than this phone has seen. */
    OLDER("older"),
    FAILED("failed"),
    ;

    companion object {
        fun of(word: String?) = entries.firstOrNull { it.word == word } ?: FAILED
    }
}

class CoreRefused(val reason: Refusal) : Exception(reason.word)

/**
 * The Go core's calls for opening calendars. Every call throws [CoreRefused]. What goes in is JSON
 * from [Served]; the handles hold keys, so each is closed as soon as it is done with.
 */
interface CalendarCore {
    /**
     * Opens the account with the keys a sign-in brought. Zeroes [payload], whatever happens. With [writer] the
     * account also vouches for this phone's key ([FreshAccount.registration]); a key it can't take changes nothing else.
     */
    fun unlock(served: ByteArray, payload: ByteArray, writer: NewWriter? = null): FreshAccount

    /** What the phone's key signs for one request: [request] is JSON, [body] exactly as sent. */
    fun writeToSign(request: ByteArray, body: ByteArray, nowMs: Long): ToSign

    /** Opens the account's kept calendar keys, checked against [floor]. Zeroes [keys], whatever happens. */
    fun openKept(served: ByteArray, floor: ByteArray, keys: ByteArray): KeptAccount
}

/** A phone's own key for the session [binding] names; [publicKey] is the uncompressed P-256 point. */
class NewWriter(val binding: String, val publicKey: ByteArray, val nowMs: Long)

/** Signed in two steps, because the key never leaves the Keystore. */
interface ToSign {
    val message: ByteArray

    /** What goes to the server, with [signature] (SHA256withECDSA) over [message]. */
    fun signed(signature: ByteArray): ByteArray
}

/** An account opened by a sign-in. It never outlives that sign-in. */
interface FreshAccount : AutoCloseable {
    /** The account's own address; empty when the core has none. */
    val address: String

    /** The number a person compares between their devices. */
    val safetyNumber: String
    fun openCalendar(served: ByteArray): OpenCalendar

    /** Asks the server to take the phone's key. Refused when the account was opened without one it could use. */
    fun registration(): ToSign

    /** The records that open the calendars now open again later. [floor] is the one kept so far, empty only when there is none. */
    fun keep(floor: ByteArray): KeptRecords
}

/** [keys] are secret: whoever takes them zeroes them. */
class KeptRecords(val floor: ByteArray, val keys: ByteArray)

interface KeptAccount : AutoCloseable {
    fun openCalendar(served: ByteArray): OpenCalendar

    /** The account and calendars as verified now, also those refused since. */
    fun floor(): ByteArray
}

/** An entry ready for the server: what it reads, and what it can't. */
class SealedParts(val skeleton: String, val sealed: ByteArray)

interface OpenCalendar : AutoCloseable {
    /** Empty when nobody with the authority vouches for it. */
    fun name(): String

    /** The opened object as JSON: plaintext, for memory only. */
    fun openObject(served: ByteArray): ByteArray

    /** Why this phone's key can't write here, in one of the core's words; empty when it can. */
    fun writeRefusal(): String

    /** [fields] is what the editor filled in, as JSON. */
    fun sealNew(component: String, uid: String, fields: ByteArray, nowMs: Long): SealedParts

    /** [edit] is `clientcore.EventEdit` for an event and the changed fields for a task. */
    fun sealEdit(component: String, served: ByteArray, edit: ByteArray, zone: String, nowMs: Long): SealedParts

    /** Without one date of a repeating event; null when nothing of the event would be left. */
    fun sealWithout(served: ByteArray, recurrenceId: String, nowMs: Long): SealedParts?
}
