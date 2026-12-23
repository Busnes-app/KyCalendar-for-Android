package org.kysecurity.calendar.core.session

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.objects
import org.kysecurity.calendar.core.sync.strictBoolean
import org.kysecurity.calendar.core.sync.strictLong
import org.kysecurity.calendar.core.sync.strictString
import java.security.MessageDigest

/** One signed-in hosted account. [token] is the bearer secret: it is never printed. */
class HostedSession(
    val origin: String,
    val token: String,
    val userId: String,
    val orgId: String,
    /** The account at the issuer, as the keyring handoff names it. */
    val subject: String,
) {
    fun sameAccount(other: HostedSession): Boolean =
        origin == other.origin && orgId == other.orgId && userId == other.userId && subject == other.subject

    /** Names this account's store on disk without spelling out who it is. */
    val storeId: String
        get() = MessageDigest.getInstance("SHA-256").digest(JSONArray(listOf(origin, orgId, userId)).toString().toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }

    override fun toString() = "HostedSession(redacted)"
}

/** The session as kept on disk, sealed. */
class SavedSession(
    val session: HostedSession,
    /** When the server last accepted the session. */
    val confirmedAtMs: Long,
    /** The server said this session has expired: the data stays, the token is no longer used. */
    val expired: Boolean = false,
    /** The server refused the session without saying it is over: nothing is shown until it accepts it again. */
    val refused: Boolean = false,
    /** The same account's earlier tokens that the server has yet to end. */
    val replaced: List<PendingLogout> = emptyList(),
) {
    fun copy(
        confirmedAtMs: Long = this.confirmedAtMs,
        expired: Boolean = this.expired,
        refused: Boolean = this.refused,
        replaced: List<PendingLogout> = this.replaced,
    ) = SavedSession(session, confirmedAtMs, expired, refused, replaced)

    fun encode(): ByteArray = JSONObject()
        .put("v", 1).put("origin", session.origin).put("token", session.token).put("user_id", session.userId)
        .put("org_id", session.orgId).put("subject", session.subject)
        .put("confirmed_at_ms", confirmedAtMs).put("expired", expired).put("refused", refused)
        .put("replaced", PendingLogout.toJson(replaced))
        .toString().toByteArray(Charsets.UTF_8)

    override fun toString() = "SavedSession(redacted)"

    companion object {
        fun decode(bytes: ByteArray): SavedSession {
            val j = JSONObject(String(bytes, Charsets.UTF_8))
            if (j.strictLong("v") != 1L) throw JSONException("unknown session version")
            return SavedSession(
                HostedSession(
                    j.strictString("origin"), j.strictString("token"), j.strictString("user_id"),
                    j.strictString("org_id"), j.strictString("subject"),
                ),
                j.strictLong("confirmed_at_ms"), j.strictBoolean("expired"),
                refused = j.has("refused") && j.strictBoolean("refused"),
                replaced = if (j.has("replaced")) PendingLogout.fromJson(j, "replaced") else emptyList(),
            )
        }
    }
}

/** A token this device has given up and the server has yet to end. */
class PendingLogout(val origin: String, val token: String, val sinceMs: Long) {
    override fun toString() = "PendingLogout(redacted)"

    companion object {
        fun encode(all: List<PendingLogout>): ByteArray = JSONObject().put("logouts", toJson(all)).toString().toByteArray(Charsets.UTF_8)

        fun decode(bytes: ByteArray): List<PendingLogout> = fromJson(JSONObject(String(bytes, Charsets.UTF_8)), "logouts")

        internal fun toJson(all: List<PendingLogout>) =
            JSONArray(all.map { JSONObject().put("origin", it.origin).put("token", it.token).put("since_ms", it.sinceMs) })

        internal fun fromJson(from: JSONObject, key: String): List<PendingLogout> = from.objects(key)
            .map { PendingLogout(it.strictString("origin"), it.strictString("token"), it.strictLong("since_ms")) }
    }
}
