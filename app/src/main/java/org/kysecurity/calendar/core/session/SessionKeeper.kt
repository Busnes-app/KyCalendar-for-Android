package org.kysecurity.calendar.core.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.SyncApi

/** One small secret on disk, sealed. Android implements it under Keystore. */
interface SealedFile {
    /** Null when there is none; throws when there is one that can't be read. */
    fun read(): ByteArray?
    fun write(bytes: ByteArray)

    /** Throws when the file is still there afterwards. */
    fun delete()
}

/** A durable yes or no that needs no key, so it works while a [SealedFile] doesn't. */
interface DurableMark {
    fun isSet(): Boolean

    /** Throws when it isn't set afterwards. */
    fun set()

    /** Throws when it is still set afterwards. */
    fun clear()
}

/** Everything synced to this device. */
fun interface LocalData {
    /** Deletes it, and throws when any of it is still there afterwards. */
    fun wipe()
}

sealed class SessionState {
    /** Not read from disk yet. */
    data object Loading : SessionState()

    /** [revoked]: the server confirmed that this device's access was ended. */
    data class SignedOut(val revoked: Boolean = false) : SessionState()
    data object Active : SessionState()

    /** Signed in, but nothing may be shown: [expired], [refused], or too long since the server accepted it. */
    data class Paused(val expired: Boolean, val refused: Boolean = false) : SessionState()

    /** There is a session this device can't read now. Nothing is deleted unless the person signs out. */
    data object Unreadable : SessionState()

    /** A sign-out or revocation has begun and couldn't be finished; it is tried again. */
    data object Ending : SessionState()
}

enum class SignOut {
    /** Done on this device and on the server. */
    DONE,

    /** Begun: the server hasn't been told yet, or something on this device is left to delete. */
    UNFINISHED,

    /** It couldn't be recorded: nothing was deleted and the session goes on. */
    NOT_STARTED,
}

/**
 * Owns the hosted session: what is kept, when access pauses and the only two ways data is deleted.
 *
 * - **Deletion** needs the person's own [signOut] or a revocation confirmed by two different
 *   routes ([checked]). A `403`, a plain `401`, a `5xx`, no network or an unreadable answer never
 *   deletes anything.
 * - **A refusal** in the server's own format, and a revocation the second route didn't confirm,
 *   pause access at once. The token stays in use, so the next answer that accepts it ends the pause.
 *   A `401` that isn't the server's own, such as a proxy's page, is an outage.
 * - **Outages** are tolerated for [GRACE_MS] since the server last accepted the session; then
 *   access pauses until it does again. A clock set back pauses too.
 * - **Sign-out** works offline. It is recorded in [endingMark] before anything is deleted. The local
 *   data goes first; the token waits in its own sealed file until the server has ended it, for at
 *   most [LOGOUT_KEEP_MS].
 *
 * [current] never blocks. Everything else does disk or network work, off the main thread.
 */
class SessionKeeper(
    private val origin: String,
    private val sessionFile: SealedFile,
    private val logoutFile: SealedFile,
    private val endingMark: DurableMark,
    private val data: LocalData,
    private val logout: (token: String) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val logoutLock = Any()

    @Volatile
    private var saved: SavedSession? = null
    private var savedAtMs = 0L

    /** A sign-out or confirmed revocation has begun and isn't finished. */
    @Volatile
    private var ending = false
    private val mutableState = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = mutableState

    /** The session requests may use, or null: signed out, ending or expired. */
    fun current(): HostedSession? = saved?.takeIf { !ending && !it.expired }?.session

    /** Reads the session once; a failed read or an unfinished ending is tried again on each call. */
    fun load(): SessionState = synchronized(lock) {
        when (mutableState.value) {
            SessionState.Loading, SessionState.Unreadable -> read()
            SessionState.Ending -> end(revoked = false)
            else -> refresh()
        }
        mutableState.value
    }

    private fun read() {
        val found = try {
            sessionFile.read()?.let(SavedSession::decode)
        } catch (_: Exception) {
            if (endingMark.isSet()) return end(revoked = false)
            mutableState.value = SessionState.Unreadable
            return
        }
        when {
            endingMark.isSet() -> {
                saved = found
                end(revoked = false)
            }
            found == null -> mutableState.value = SessionState.SignedOut()
            // Another build's account: its token must not reach this build's server.
            found.session.origin != origin -> mutableState.value = SessionState.Unreadable
            else -> {
                saved = found
                savedAtMs = found.confirmedAtMs
                refresh()
            }
        }
    }

    private fun refresh() {
        val s = saved ?: return
        val age = clock() - s.confirmedAtMs
        mutableState.value = when {
            s.expired -> SessionState.Paused(expired = true)
            s.refused -> SessionState.Paused(expired = false, refused = true)
            age !in 0..GRACE_MS -> SessionState.Paused(expired = false)
            else -> SessionState.Active
        }
    }

    /**
     * Keeps a completed sign-in. The same account's data stays and its earlier token is ended.
     * Another account's sign-in is refused: its data is never replaced without a sign-out.
     */
    fun signedIn(session: HostedSession) {
        load()
        synchronized(lock) {
            val before = saved
            if (mutableState.value == SessionState.Unreadable || mutableState.value == SessionState.Ending) throw SignInException(SignInFailure.OTHER_ACCOUNT)
            if (before != null && !before.session.sameAccount(session)) throw SignInException(SignInFailure.OTHER_ACCOUNT)
            // One write replaces the token and keeps the earlier one, until the server has ended it.
            val replaced = before?.let { it.replaced + PendingLogout(it.session.origin, it.session.token, it.confirmedAtMs) }.orEmpty()
            val next = SavedSession(session, clock(), replaced = replaced)
            try {
                sessionFile.write(next.encode())
            } catch (_: Exception) {
                throw SignInException(SignInFailure.STORAGE)
            }
            saved = next
            savedAtMs = next.confirmedAtMs
            refresh()
        }
    }

    /** Ends a session that was started but not kept. */
    fun discard(session: HostedSession) {
        runCatching { queueLogouts(listOf(PendingLogout(session.origin, session.token, clock()))) }.onFailure { logout(session.token) }
        flushLogouts()
    }

    /**
     * [api] with every calendar list read as a check of the session. A list the server gives
     * confirms it. One `session_revoked` answer isn't enough to end it: a second route must agree.
     *
     * `403 device_revoked` changes nothing here, because this phone enrols no device.
     * TODO: decide what it must delete before phones enrol.
     */
    fun checked(api: SyncApi): SyncApi = object : SyncApi by api {
        override fun calendars(): ApiResult<List<ServerCalendar>> {
            val used = current() ?: return SIGNED_OUT
            val list = api.calendars()
            when {
                list is ApiResult.Ok -> confirmed(used)
                list.says(SESSION_REVOKED) -> {
                    val second = api.wraps()
                    when {
                        second.says(SESSION_REVOKED) -> revoked(used)
                        second is ApiResult.Ok -> confirmed(used)
                        else -> refused(used)
                    }
                }
                list.says(SESSION_EXPIRED) -> expired(used)
                list.says(HttpSyncApi.REFUSED) -> refused(used)
                else -> synchronized(lock) { refresh() }
            }
            return if (current() == null) SIGNED_OUT else list
        }
    }

    private fun ApiResult<*>.says(code: String) = this is ApiResult.Failed && status == 401 && this.code == code

    /** Runs [change] unless the session [used] for the request has been replaced or ended since. */
    private fun ifStill(used: HostedSession, change: (SavedSession) -> Unit) = synchronized(lock) {
        saved?.takeIf { it.session === used && !ending }?.let(change)
        Unit
    }

    private fun confirmed(used: HostedSession) = ifStill(used) {
        val now = clock()
        val next = it.copy(confirmedAtMs = now, refused = false)
        saved = next
        // Written at most every few minutes: losing the last one only pauses access sooner.
        if ((it.refused || now - savedAtMs !in 0..WRITE_EVERY_MS) && runCatching { sessionFile.write(next.encode()) }.isSuccess) savedAtMs = now
        refresh()
    }

    private fun expired(used: HostedSession) = pause(used) { it.copy(expired = true) }

    private fun refused(used: HostedSession) = pause(used) { it.copy(refused = true) }

    private fun pause(used: HostedSession, change: (SavedSession) -> SavedSession) = ifStill(used) {
        val next = change(it)
        saved = next
        runCatching { sessionFile.write(next.encode()) }
        refresh()
    }

    private fun revoked(used: HostedSession) = ifStill(used) {
        runCatching { endingMark.set() } // without it, the next answer confirms the revocation again
        end(revoked = true, told = setOf(used.token))
    }

    /**
     * The person's own sign-out: this device's data goes now, whatever the network does. It is
     * recorded first; when even that fails nothing has begun, so the session simply stays.
     */
    fun signOut(): SignOut {
        synchronized(lock) {
            if (mutableState.value == SessionState.Loading) read()
            if (runCatching { endingMark.set() }.isFailure && !ending) return SignOut.NOT_STARTED
            end(revoked = false)
        }
        return if (flushLogouts()) SignOut.DONE else SignOut.UNFINISHED
    }

    /**
     * Deletes everything. The mark goes last, so a crash or a failure on the way is finished later
     * and never brings the session back. The session goes only once each token the server hasn't
     * ended ([told] has been) waits in the logout queue: until then this file is their only record.
     */
    private fun end(revoked: Boolean, told: Set<String> = emptySet()) {
        ending = true
        mutableState.value = try {
            data.wipe()
            val waiting = tokensToEnd().filter { it.token !in told }
            if (waiting.isNotEmpty()) queueLogouts(waiting)
            sessionFile.delete()
            endingMark.clear()
            saved = null
            ending = false
            SessionState.SignedOut(revoked)
        } catch (_: Exception) {
            SessionState.Ending
        }
    }

    /** The tokens in the session file that this device has given up. */
    private fun tokensToEnd(): List<PendingLogout> = saved?.let {
        // The server ends a session at most LOGOUT_KEEP_MS after it last accepted it.
        if (ending) it.replaced + PendingLogout(it.session.origin, it.session.token, it.confirmedAtMs) else it.replaced
    }.orEmpty()

    private fun queueLogouts(added: List<PendingLogout>) = synchronized(logoutLock) {
        // An unreadable queue is replaced: its tokens are lost either way, and these aren't yet.
        val queued = runCatching { queuedLogouts() }.getOrDefault(emptyList())
        val known = queued.map { it.token }.toSet()
        logoutFile.write(PendingLogout.encode(queued + added.filter { it.token !in known }))
    }

    /**
     * Finishes what can be finished of a sign-out, and tells the server about every token this
     * device has given up. True when nothing is left to do.
     */
    fun flushLogouts(): Boolean {
        load()
        val queued = runCatching { queuedLogouts() }.getOrNull()
        val held = synchronized(lock) { tokensToEnd() }
        // The requests run outside the locks: a slow server never holds up a sign-out.
        val told = (queued.orEmpty() + held).distinctBy { it.token }
            .filter { clock() - it.sinceMs > LOGOUT_KEEP_MS || (it.origin == origin && logout(it.token)) }
            .map { it.token }.toSet()
        val queueEmpty = queued != null && runCatching { dropQueued(told) }.getOrDefault(false)
        return synchronized(lock) {
            if (ending) end(revoked = false, told) else dropReplaced(told)
            queueEmpty && !ending && tokensToEnd().isEmpty()
        }
    }

    /** True when the queue is empty afterwards. */
    private fun dropQueued(told: Set<String>): Boolean = synchronized(logoutLock) {
        val queued = queuedLogouts()
        val left = queued.filter { it.token !in told }
        if (left.isEmpty()) logoutFile.delete() else if (left.size < queued.size) logoutFile.write(PendingLogout.encode(left))
        left.isEmpty()
    }

    private fun dropReplaced(told: Set<String>) {
        val s = saved ?: return
        if (s.replaced.none { it.token in told }) return
        val next = s.copy(replaced = s.replaced.filter { it.token !in told })
        saved = next
        // If this fails the server is only told once more after a restart.
        if (runCatching { sessionFile.write(next.encode()) }.isSuccess) savedAtMs = next.confirmedAtMs
    }

    private fun queuedLogouts() = synchronized(logoutLock) { logoutFile.read()?.let(PendingLogout::decode).orEmpty() }

    companion object {
        /** How long an outage is tolerated before access pauses (owner rule). */
        const val GRACE_MS = 24L * 60 * 60 * 1000

        /** The server's own cap on a native session's life: an older token has ended by itself. */
        const val LOGOUT_KEEP_MS = 30L * 24 * 60 * 60 * 1000
        const val WRITE_EVERY_MS = 5L * 60 * 1000

        const val SESSION_REVOKED = "session_revoked"
        const val SESSION_EXPIRED = "session_expired"
        private val SIGNED_OUT = ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT)
    }
}
