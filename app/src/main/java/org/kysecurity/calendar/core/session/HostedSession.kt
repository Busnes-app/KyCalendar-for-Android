package org.kysecurity.calendar.core.session

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.strictBoolean
import org.kysecurity.calendar.core.sync.strictLong
import org.kysecurity.calendar.core.sync.strictString
import java.security.MessageDigest
import java.security.SecureRandom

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
    /**
     * Counts the phone's starts. Below zero when the phone doesn't say: a number of this process
     * only, so [elapsedMs] still counts until the app stops and nothing does after that.
     */
    val boot: Int,
) {
    companion object {
        /** Stands for a time that couldn't be read: no moment is close to it. */
        val NEVER = PhoneTime(0, 0, Int.MIN_VALUE)
    }
}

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
    /** Names this one sign-in, so that an [EndingMark] can't end a later one. */
    val id: String = newId(),
) {
    fun copy(
        confirmed: PhoneTime = this.confirmed,
        expired: Boolean = this.expired,
        refused: Boolean = this.refused,
        seenWallMs: Long = this.seenWallMs,
    ) = SavedSession(session, confirmed, expired, refused, seenWallMs, id)

    /**
     * Whether the server accepted the session within [limitMs]. Until the phone restarts, setting
     * its clock changes nothing. After that only the wall clock is left, and one before
     * [seenWallMs] is refused. Without a boot count on either side nothing can be said: false.
     */
    fun confirmedWithin(limitMs: Long, now: PhoneTime): Boolean =
        when {
            now.boot == confirmed.boot -> now.elapsedMs - confirmed.elapsedMs in 0..limitMs
            now.boot < 0 || confirmed.boot < 0 -> false
            else -> now.wallMs >= seenWallMs && now.wallMs - confirmed.wallMs in 0..limitMs
        }

    fun encode(): ByteArray = JSONObject()
        .put("v", 2).put("id", id).put("origin", session.origin).put("token", session.token).put("user_id", session.userId)
        .put("org_id", session.orgId).put("subject", session.subject)
        .put("confirmed_wall_ms", confirmed.wallMs).put("confirmed_elapsed_ms", confirmed.elapsedMs).put("confirmed_boot", confirmed.boot)
        .put("seen_wall_ms", seenWallMs).put("expired", expired).put("refused", refused)
        .toString().toByteArray(Charsets.UTF_8)

    override fun toString() = "SavedSession(redacted)"

    companion object {
        private val random = SecureRandom()
        private fun newId() = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        fun decode(bytes: ByteArray): SavedSession {
            val j = JSONObject(String(bytes, Charsets.UTF_8))
            if (j.strictLong("v") != 2L) throw JSONException("unknown session version")
            // The three times belong together: if one is missing, access waits for the server's next answer.
            val times = runCatching {
                PhoneTime(j.strictLong("confirmed_wall_ms"), j.strictLong("confirmed_elapsed_ms"), Math.toIntExact(j.strictLong("confirmed_boot"))) to
                    j.strictLong("seen_wall_ms")
            }.getOrDefault(PhoneTime.NEVER to 0L)
            return SavedSession(
                HostedSession(
                    j.strictString("origin"), j.strictString("token"), j.strictString("user_id"),
                    j.strictString("org_id"), j.strictString("subject"),
                ),
                times.first, j.strictBoolean("expired"), j.strictBoolean("refused"), times.second, j.strictString("id"),
            )
        }
    }
}

/**
 * What an ending is about: one sign-in ([session]) and its account's files ([storeId], which covers
 * origin, organisation and user). Neither says who it is. When the session couldn't be read,
 * [session] is null: whichever sign-in of that account is here is ended. [storeId] is null only if
 * the account's name couldn't be read either. [server] is what the server knew when this was
 * written, so an ending finished after a restart still says the right thing.
 */
data class EndingMark(val storeId: String?, val session: String?, val server: Server = Server.UNTOLD) {
    enum class Server {
        /** It may still accept the sign-in. */
        UNTOLD,

        /** It has ended the sign-in because the person signed out. */
        TOLD,

        /** It ended this device's access itself, and two routes said so. */
        REVOKED,
    }

    override fun toString() = "${storeId ?: "-"}/${session ?: "-"}/$server"

    companion object {
        private val FORMAT = Regex("([0-9a-f]{32}|-)/([0-9a-f]{32}|-)/(${Server.entries.joinToString("|")})")

        /** Null when [text] doesn't say. */
        fun parse(text: String): EndingMark? = FORMAT.matchEntire(text)?.destructured?.let { (store, session, server) ->
            EndingMark(store.takeIf { it != "-" }, session.takeIf { it != "-" }, Server.valueOf(server))
        }
    }
}
