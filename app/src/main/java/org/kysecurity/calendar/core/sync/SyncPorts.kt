package org.kysecurity.calendar.core.sync

/**
 * The E2EE sync API, over the bearer session (design §5.1). Writes carry the device proof; the
 * transport adds it. Reads while the phone is locked go without one.
 */
interface SyncApi {
    /** The IDs of the calendars this account can read. */
    fun calendars(): ApiResult<List<String>>
    fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage>
    fun getObject(calendar: String, name: String): ApiResult<ServerObject>
    fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<ServerObject>
    fun deleteObject(calendar: String, name: String, ifMatch: String?): ApiResult<Unit>
}

/** Checks a served object against the signed chains (the Go core, design §3.1). */
fun interface Verifier {
    fun verify(obj: ServerObject): Boolean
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
    fun syncToken(calendar: String): String?
    fun setSyncToken(calendar: String, token: String?)

    /** Stores an object as served, unverified until [markVerified]. */
    fun putServed(obj: ServerObject)
    fun delete(calendar: String, name: String)
    fun clearCalendar(calendar: String)
    fun get(calendar: String, name: String): StoredObject?
    fun unverified(): List<ServerObject>

    /** A calendar's verified rows: the only ones a view may show (design §5.1). */
    fun verified(calendar: String): List<ServerObject>
    fun markVerified(calendar: String, name: String, etag: String)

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
