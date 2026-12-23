package org.kysecurity.calendar.core.session

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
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

/** The phone's clocks, read together. */
data class PhoneTime(
    /** The wall clock, which the person can set. */
    val wallMs: Long,
    /** Since the phone started, asleep or not; nobody can set it. */
    val elapsedMs: Long,
    /** Counts the phone's starts; null when unknown. */
    val boot: Int?,
)

/** The session as kept on disk, sealed. */
class SavedSession(
    val session: HostedSession,
    /** When the server last accepted the session. */
    val confirmed: PhoneTime,
    /** The server said this session has expired: the data stays, the token is no longer used. */
    val expired: Boolean = false,
    /** The server refused the session without saying it is over: nothing is shown until it accepts it again. */
    val refused: Boolean = false,
    /** The latest wall clock the app has seen: after a restart, an earlier one was set back. */
    val seenWallMs: Long = confirmed.wallMs,
) {
    fun copy(
        confirmed: PhoneTime = this.confirmed,
        expired: Boolean = this.expired,
        refused: Boolean = this.refused,
        seenWallMs: Long = this.seenWallMs,
    ) = SavedSession(session, confirmed, expired, refused, seenWallMs)

    /**
     * Whether the server accepted the session within [limitMs]. Until the phone restarts, setting
     * its clock changes nothing. After that only the wall clock is left, and one before
     * [seenWallMs] is refused.
     */
    fun confirmedWithin(limitMs: Long, now: PhoneTime): Boolean =
        if (now.boot != null && now.boot == confirmed.boot) {
            now.elapsedMs - confirmed.elapsedMs in 0..limitMs
        } else {
            now.wallMs >= seenWallMs && now.wallMs - confirmed.wallMs in 0..limitMs
        }

    fun encode(): ByteArray = JSONObject()
        .put("v", 2).put("origin", session.origin).put("token", session.token).put("user_id", session.userId)
        .put("org_id", session.orgId).put("subject", session.subject)
        .put("confirmed_wall_ms", confirmed.wallMs).put("confirmed_elapsed_ms", confirmed.elapsedMs).put("confirmed_boot", confirmed.boot ?: NO_BOOT)
        .put("seen_wall_ms", seenWallMs).put("expired", expired).put("refused", refused)
        .toString().toByteArray(Charsets.UTF_8)

    override fun toString() = "SavedSession(redacted)"

    companion object {
        private const val NO_BOOT = -1

        fun decode(bytes: ByteArray): SavedSession {
            val j = JSONObject(String(bytes, Charsets.UTF_8))
            if (j.strictLong("v") != 2L) throw JSONException("unknown session version")
            return SavedSession(
                HostedSession(
                    j.strictString("origin"), j.strictString("token"), j.strictString("user_id"),
                    j.strictString("org_id"), j.strictString("subject"),
                ),
                PhoneTime(
                    j.strictLong("confirmed_wall_ms"), j.strictLong("confirmed_elapsed_ms"),
                    j.strictLong("confirmed_boot").toInt().takeIf { it != NO_BOOT },
                ),
                j.strictBoolean("expired"), j.strictBoolean("refused"), j.strictLong("seen_wall_ms"),
            )
        }
    }
}
