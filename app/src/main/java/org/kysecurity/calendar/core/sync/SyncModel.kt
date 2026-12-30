package org.kysecurity.calendar.core.sync

/** One entry of a calendar's change feed (`GET /api/e2ee/v1/calendars/{id}/changes`). */
data class Change(val seq: Long, val name: String, val deleted: Boolean)

/** A page of the change feed; continue with [syncToken] while [hasMore]. */
data class ChangesPage(val changes: List<Change>, val syncToken: String, val hasMore: Boolean)

/** A page of a calendar's object names; continue after the last while [hasMore]. */
data class NamesPage(val names: List<String>, val hasMore: Boolean)

/**
 * One calendar as the server lists it (`GET /api/e2ee/v1/calendars`). [sealedMetadata] holds its
 * name, sealed; null when the server has none. [kind], [role] and [components] keep the server's
 * own words, so a value this app doesn't know is stored rather than guessed at.
 */
data class ServerCalendar(
    val id: String,
    val kind: String,
    val role: String,
    val color: String,
    val components: List<String>,
    val sealedMetadata: ByteArray?,
    val rotateRequired: Boolean,
    val subscribed: Boolean,
    val archived: Boolean,
) {
    /** The account's own live calendar: the only kind the first release reads. */
    val own: Boolean get() = role == "owner" && kind == "personal" && !archived
}

/** A signed append-only chain: the account's own, or ([perCalendar]) one of a calendar's. */
enum class ChainKind(val wire: String, val perCalendar: Boolean) {
    BUNDLE("bundle", false),
    DEVICE("device", false),
    SLOT("slot", false),

    /** The keys this account has confirmed; each record carries a sealed copy of the pins. */
    PINS("pins", false),
    CALENDAR("calendar", true),
    GRANT("grant", true),
}

/** One signed chain record as served. [seal] is present on [ChainKind.PINS] only. */
data class ChainRecord(val seq: Long, val record: ByteArray, val seal: PinSeal? = null)

/** The pins as sealed under version [accountKeyVersion] of the account key. */
data class PinSeal(val sealed: ByteArray, val accountKeyVersion: Long)

/**
 * A calendar key version wrapped to this account: ciphertext plus the signed record of who
 * wrapped it. [former] marks a wrap kept from a membership that has ended.
 */
data class CalendarWrap(
    val calendar: String,
    val version: Long,
    val wrapRecord: ByteArray,
    val wrappedSeed: ByteArray,
    val former: Boolean,
)

/**
 * How the keyring opens this account: [wrapped] holds the account's keys under the app key that a
 * sign-in brings. The other three are what the Go core checks and opens with them.
 */
class KeyringSlot(val wrapped: ByteArray, val inboxWrap: ByteArray, val accountWrap: ByteArray, val accountWrapRecord: ByteArray)

/** A server worker's key, wrapped to version [keyVersion] of the calendar key (feeds, rooms, bookings). */
data class WorkerKey(val id: String, val keyVersion: Long, val wrapped: ByteArray)

/**
 * A sealed object exactly as the server serves it (design §5.2: rows kept "as served"). The
 * skeleton is the readable part (EE3); [sealed] is opened only in memory, only after verification.
 * [uid], [component] and [workerKeys] are inputs to opening it.
 */
data class ServerObject(
    val calendar: String,
    val name: String,
    val etag: String,
    val partsVersion: Long,
    val skeleton: String,
    val sealed: ByteArray,
    val uid: String,
    val component: String,
    val workerKeys: List<WorkerKey> = emptyList(),
    /**
     * The places in [sealed] of what came late: added under a key that was already replaced ([LateParts]). Null
     * while that wasn't checked, or couldn't be: such an entry isn't opened, for null is not "nothing late".
     */
    val late: List<Int>? = null,
)

/**
 * Compares an object with its last reading (`clientcore.LateParts`): [before] is empty and [late] too when there was
 * none; [newest] is [LocalStore.newestKey]. Null when it can't tell.
 */
fun interface LateParts {
    fun of(sealed: ByteArray, before: ByteArray, late: List<Int>, newest: Long): List<Int>?
}

/** [obj] as just served, checked against what this store has of it. Store it only after. */
fun LocalStore.checked(obj: ServerObject, parts: LateParts): ServerObject {
    // A reading that couldn't be checked says nothing about what came later.
    val before = get(obj.calendar, obj.name)?.obj?.takeIf { it.late != null }
    return obj.copy(late = parts.of(obj.sealed, before?.sealed ?: ByteArray(0), before?.late.orEmpty(), newestKey(obj.calendar)))
}

/** What a write answers: the version now stored. The server sends nothing else back. */
data class Written(val etag: String, val partsVersion: Long)

/**
 * A stored object: as served, plus whether this device has verified it (design §5.1). [stale] marks
 * one stored before the feed had to start over: a newer version may exist that no feed will name.
 */
data class StoredObject(val obj: ServerObject, val verified: Boolean, val stale: Boolean = false)

/** A queued write, replayed in [seq] order (design §5.1). [ifMatch] is the ETag it was made against. */
data class OutboxOp(
    val seq: Long,
    val calendar: String,
    val name: String,
    val kind: Kind,
    val ifMatch: String?,
    val body: ByteArray?,
) {
    enum class Kind { PUT, DELETE }
}

/** What the server answered a request. [code] is the JSON error code, when there is one. */
sealed class ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>()
    data class Failed(val status: Int, val code: String? = null) : ApiResult<Nothing>()

    /** The request never got an answer (no network, timeout). */
    data object Unreachable : ApiResult<Nothing>()
}
