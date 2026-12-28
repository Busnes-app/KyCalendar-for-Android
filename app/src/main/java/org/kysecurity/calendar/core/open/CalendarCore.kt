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
    /** Opens the account with the keys a sign-in brought. Zeroes [payload], whatever happens. */
    fun unlock(served: ByteArray, payload: ByteArray): FreshAccount

    /** Opens the account's kept calendar keys, checked against [floor]. Zeroes [keys], whatever happens. */
    fun openKept(served: ByteArray, floor: ByteArray, keys: ByteArray): KeptAccount
}

/** An account opened by a sign-in. It never outlives that sign-in. */
interface FreshAccount : AutoCloseable {
    /** The account's own address; empty when the core has none. */
    val address: String

    /** The number a person compares between their devices. */
    val safetyNumber: String
    fun openCalendar(served: ByteArray): OpenCalendar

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

interface OpenCalendar : AutoCloseable {
    /** Empty when nobody with the authority vouches for it. */
    fun name(): String

    /** The opened object as JSON: plaintext, for memory only. */
    fun openObject(served: ByteArray): ByteArray
}
