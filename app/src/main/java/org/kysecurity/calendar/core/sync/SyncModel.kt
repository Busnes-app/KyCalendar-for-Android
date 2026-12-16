package org.kysecurity.calendar.core.sync

/** One entry of a calendar's change feed (`GET /api/e2ee/v1/calendars/{id}/changes`). */
data class Change(val seq: Long, val name: String, val deleted: Boolean)

/** A page of the change feed; continue with [syncToken] while [hasMore]. */
data class ChangesPage(val changes: List<Change>, val syncToken: String, val hasMore: Boolean)

/**
 * A sealed object exactly as the server serves it (design §5.2: rows kept "as served"). The
 * skeleton is the readable part (EE3); [sealed] is opened only in memory, only after verification.
 */
data class ServerObject(
    val calendar: String,
    val name: String,
    val etag: String,
    val partsVersion: Long,
    val skeleton: String,
    val sealed: ByteArray,
)

/** A stored object: as served, plus whether this device has verified it (design §5.1). */
data class StoredObject(val obj: ServerObject, val verified: Boolean)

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
