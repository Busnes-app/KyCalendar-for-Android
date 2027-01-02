package org.kysecurity.calendar.core.sync

/**
 * The E2EE sync API, over the bearer session (design §5.1). A write carries a proof of this phone's
 * writer key, which the transport adds, and names exactly one version: none for a new object, or the
 * ETag and parts version it changes. Reads go without a proof.
 */
interface SyncApi {
    /** The calendars this account can read, its own and shared ones. */
    fun calendars(): ApiResult<List<ServerCalendar>>

    /**
     * The records of a chain that follow [after] (0 for the start), at most [CHAIN_PAGE]; fewer
     * mean the chain ends there. [calendar] is given for a per-calendar kind only.
     */
    fun chain(kind: ChainKind, calendar: String?, after: Long): ApiResult<List<ChainRecord>>

    /** Every calendar key wrapped to this account. */
    fun wraps(): ApiResult<List<CalendarWrap>>

    /** The account's key, wrapped for the keyring. Null when Calendar isn't set up for the account yet. */
    fun slot(): ApiResult<KeyringSlot?>
    fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage>

    /**
     * The names of the calendar's objects after [after] (null for the start), in the server's order.
     * The change feed forgets old changes; this list doesn't.
     */
    fun names(calendar: String, after: String?): ApiResult<NamesPage>
    fun getObject(calendar: String, name: String): ApiResult<ServerObject>
    fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<Written>
    fun deleteObject(calendar: String, name: String, ifMatch: String?, partsVersion: Long?): ApiResult<Unit>

    companion object {
        /** Records asked for in one chain request. */
        const val CHAIN_PAGE = 64
    }
}

/** Checks a served object against the signed chains (the Go core, design §3.1). */
fun interface Verifier {
    fun verify(obj: ServerObject): Verdict
}

/** What checking an object found. */
enum class Verdict {
    Good,

    /** Every key it needs is here and it still fails. The only answer that quarantines. */
    Bad,

    /** It names a key version this phone doesn't hold (yet), so it can't be judged. */
    KeyMissing,
}

/**
 * Re-applies a local change on top of the server's newer copy after a `412` (design §5.1: merge
 * with `MergeV2`; both sides changing one property keeps both copies). Returns the body to send
 * against the server copy's ETag, or null when the local change no longer applies.
 */
fun interface Merger {
    fun rebase(local: OutboxOp, server: ServerObject): ByteArray?
}

/** The device's lock state: proofs and opened content need it unlocked (design §3.3). */
fun interface LockState {
    fun unlocked(): Boolean
}

/** The offline store (Room in the app). Every call is one transaction. */
interface LocalStore {
    /**
     * Records the server's current list. A calendar the list leaves out is only marked unlisted:
     * its rows and keys stay, since one answer is no proof that access ended.
     */
    fun putCalendars(calendars: List<ServerCalendar>)

    /** The calendars of the latest list. */
    fun calendars(): List<ServerCalendar>

    /** Adds and updates wraps; one the server stops listing is kept. */
    fun putWraps(wraps: List<CalendarWrap>)
    /** Those the server listed last; one it stops listing is kept, but not given out. */
    fun wraps(calendar: String): List<CalendarWrap>

    /** The last stored record's number, 0 for none. */
    fun chainHead(kind: ChainKind, calendar: String?): Long

    /** Appends records; one already stored is never replaced. */
    fun appendChain(kind: ChainKind, calendar: String?, records: List<ChainRecord>)
    fun chain(kind: ChainKind, calendar: String?): List<ChainRecord>

    fun syncToken(calendar: String): String?

    /** The newest version of the calendar's key known before its objects were last read to the end; 0 before the first time. */
    fun newestKey(calendar: String): Long

    /** After a page with more behind it: leaves [restoring] and [newestKey] as they are. */
    fun setSyncToken(calendar: String, token: String)

    /**
     * The server's objects and the feed were read to the end: keeps the feed's last [token], deletes the rows still
     * stale if [restoring], which ends, and raises [newestKey] to [newest], never lowers it. All of it together: with
     * the token alone, the next reading would be compared with an older key.
     */
    fun readToEnd(calendar: String, token: String, newest: Long)

    /**
     * Keeps [token], leaves [newestKey] and marks every row of the calendar stale, together: the server's objects have to
     * be read again before the feed goes on from [token]. [restoring] until [readToEnd].
     */
    fun startOver(calendar: String, token: String)

    /** Kept across restarts. Also true from the moment a read finds a damaged row. */
    fun restoring(calendar: String): Boolean

    /** The stored version is still the server's: the row is no longer stale. */
    fun markCurrent(calendar: String, name: String)

    /** Marks the rows, damaged ones too, whose name isn't in [names] stale and starts [restoring], together. */
    fun markUnlisted(calendar: String, names: Set<String>)

    /** Stores an object as served, unverified until [markVerified] and not stale. */
    fun putServed(obj: ServerObject)
    fun delete(calendar: String, name: String)

    /**
     * Stores [now] like [putServed], or deletes the row when it is null, only while the row's version is still [was]
     * (null: no row), in one step. Returns true when the row matched [was] and was updated, false when another writer
     * changed it meanwhile.
     */
    fun replace(calendar: String, name: String, was: String?, now: ServerObject?): Boolean

    /**
     * Opens every row of the calendar, once for each time the store is opened: later calls do nothing.
     * A damaged row doesn't open. This, [get] and the lists leave it out and start [restoring].
     */
    fun checkRows(calendar: String)
    /** The stored row's version, including for a damaged row whose payload can't be opened; null when no row exists. */
    fun etag(calendar: String, name: String): String?
    fun get(calendar: String, name: String): StoredObject?
    fun unverified(): List<ServerObject>

    /** A calendar's verified rows: the only ones a view may show (design §5.1). */
    fun verified(calendar: String): List<ServerObject>
    fun markVerified(calendar: String, name: String, etag: String)

    /**
     * Every row of the calendar, verified or not, with its [ServerObject.sealed] left empty. Only a few are
     * in memory at once. Not one transaction: a row written meanwhile may be missed.
     */
    fun eachWithoutSealed(calendar: String, each: (ServerObject) -> Unit)

    /**
     * Moves the version that failed verification out of sight: never shown, never sent back. A
     * newer version of the same object stored since is kept.
     */
    fun quarantine(obj: ServerObject)
    fun isQuarantined(calendar: String, name: String, etag: String): Boolean

    fun enqueue(calendar: String, name: String, kind: OutboxOp.Kind, ifMatch: String?, body: ByteArray?): Long
    fun outbox(): List<OutboxOp>
    fun replaceOp(op: OutboxOp)
    fun dropOp(seq: Long)
}
