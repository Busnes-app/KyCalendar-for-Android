package org.kysecurity.calendar.core.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.SyncApi
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** One small secret on disk, sealed. Android implements it under Keystore. */
interface SealedFile {
    /** Null when there is none; throws when there is one that can't be read. */
    fun read(): ByteArray?
    fun write(bytes: ByteArray)

    /** Throws when the file is still there afterwards. */
    fun delete()
}

/** A durable note that needs no key, so it works while a [SealedFile] doesn't. */
interface DurableMark {
    /** Null when it isn't set; empty when it is but can't be read. */
    fun read(): String?

    /** Throws when it isn't set to [text] afterwards. */
    fun set(text: String)

    /** Throws when it is still set afterwards. */
    fun clear()
}

/** Everything synced to this device. */
fun interface LocalData {
    /**
     * Deletes what belongs to the account [storeId], or everything when null, and throws when any
     * of it is still there afterwards.
     */
    fun wipe(storeId: String?)
}

sealed class SessionState {
    /** Not read from disk yet. */
    data object Loading : SessionState()

    /**
     * [revoked]: the server confirmed that this device's access was ended. [untold]: this device
     * is signed out, but the server didn't confirm it and may accept the sign-in until it expires.
     */
    data class SignedOut(val revoked: Boolean = false, val untold: Boolean = false) : SessionState()
    data object Active : SessionState()

    /** Signed in, but nothing may be shown: [expired], [refused], or too long since the server accepted it. */
    data class Paused(val expired: Boolean, val refused: Boolean = false) : SessionState()

    /** There is a session this device can't read now. Nothing is deleted unless the person signs out. */
    data object Unreadable : SessionState()

    /** A sign-out is under way: the server is being told, for a few seconds at most. */
    data object SigningOut : SessionState()

    /** A sign-out or revocation has begun and couldn't be finished; it is tried again. */
    data object Ending : SessionState()
}

enum class SignOut {
    /** This device holds nothing any more; [SessionState.SignedOut.untold] says if the server was told. */
    DONE,

    /** Begun, but something on this device is left to delete. */
    UNFINISHED,

    /** It couldn't be recorded: nothing was deleted and the session goes on. */
    NOT_STARTED,
}

/**
 * Owns the hosted session: what is kept, when access pauses and the only two ways data is deleted.
 *
 * - **Deletion** needs the person's own [signOut], or [ACCOUNT_REVOKED] confirmed by two different
 *   routes ([checked]): the account was disabled or removed, or its organisation deleted. A `403`, a plain `401`, a `5xx`, no network or an unreadable answer never
 *   deletes anything.
 * - **A refusal** in the server's own format, and a revocation the second route didn't confirm,
 *   pause access at once. The token stays in use, so the next answer that accepts it ends the pause.
 *   A `401` that isn't the server's own, such as a proxy's page, is an outage.
 * - **Outages** are tolerated for [GRACE_MS] since the server last accepted the session; then
 *   access pauses until it does again ([SavedSession.confirmedWithin]).
 * - **A session the server ended** ([SESSION_REVOKED] from both routes, or [SESSION_EXPIRED]) is
 *   only signed out: its token isn't used again and the data waits, hidden, for the same account's
 *   next sign-in. It never deletes.
 * - **A suspended organisation** ([ORG_NOT_ACTIVE]) pauses access at once and never deletes.
 * - **Sign-out** is recorded in [endingMark] first, for this account and this sign-in. Then the server is told, for at most
 *   [tellLimitMs], and then everything goes, told or not. No token is kept to tell it later: the
 *   person hears that the sign-in may live on. A sign-out cut short is finished at the next start,
 *   without asking the server first. Nobody can sign in until it is, and only the account's own
 *   files are deleted.
 * - **[generation]** is raised when an ending begins, before anything is deleted.
 *
 * [current] never blocks. Everything else does disk or network work, off the main thread.
 */
class SessionKeeper(
    private val origin: String,
    private val sessionFile: SealedFile,
    private val endingMark: DurableMark,
    private val data: LocalData,
    private val logout: (token: String) -> Boolean,
    val generation: Generation = Generation(),
    private val tellLimitMs: Long = TELL_LIMIT_MS,
    private val clock: () -> PhoneTime,
) {
    private val lock = Any()

    @Volatile
    private var saved: SavedSession? = null

    /** What the session file holds; [saved] may be a few minutes ahead of it. */
    private var stored: SavedSession? = null

    /** A sign-out or confirmed revocation has begun and isn't finished. */
    @Volatile
    private var ending = false

    /** What the server knows about that ending; also in the mark, for the next start. */
    private var server = EndingMark.Server.UNTOLD
    private val mutableState = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = mutableState

    /** The session requests may use, or null: signed out, ending or expired. */
    fun current(): HostedSession? = saved?.takeIf { !ending && !it.expired }?.session

    /** Reads the session once; a failed read or an unfinished ending is tried again on each call. */
    fun load(): SessionState = synchronized(lock) {
        when (mutableState.value) {
            SessionState.Loading, SessionState.Unreadable -> read()
            SessionState.SigningOut -> Unit // [signOut] does the deleting
            SessionState.Ending -> end()
            else -> refresh()
        }
        mutableState.value
    }

    private fun read() {
        val mark = endingMark.read()
        server = mark?.let(EndingMark::parse)?.server ?: EndingMark.Server.UNTOLD
        val found = try {
            sessionFile.read()?.let(SavedSession::decode)
        } catch (_: Exception) {
            if (mark != null) return end()
            mutableState.value = SessionState.Unreadable
            return
        }
        when {
            mark != null && !stale(mark, found) -> {
                saved = found
                end()
            }
            found == null -> mutableState.value = SessionState.SignedOut()
            // Another build's account: its token must not reach this build's server.
            found.session.origin != origin -> mutableState.value = SessionState.Unreadable
            else -> {
                saved = found
                stored = found
                refresh()
            }
        }
    }

    /**
     * A mark about another sign-in than the stored one: what it was for is gone, so it ends nothing
     * here. A mark that doesn't say what it is for ends whatever is stored.
     */
    private fun stale(mark: String, found: SavedSession?): Boolean {
        val about = EndingMark.parse(mark) ?: return false
        if (found == null || about.session == found.id) return false
        runCatching {
            if (about.storeId != found.session.storeId) data.wipe(about.storeId)
            endingMark.clear()
        }
        return true
    }

    private fun refresh() {
        if (ending) return
        val now = clock()
        val before = saved ?: return
        val s = if (now.wallMs > before.seenWallMs) before.copy(seenWallMs = now.wallMs) else before
        saved = s
        if (s.seenWallMs - (stored?.seenWallMs ?: 0) >= WRITE_EVERY_MS) store(s)
        mutableState.value = when {
            s.expired -> SessionState.Paused(expired = true)
            s.refused -> SessionState.Paused(expired = false, refused = true)
            !s.confirmedWithin(GRACE_MS, now) -> SessionState.Paused(expired = false)
            else -> SessionState.Active
        }
    }

    /** Best effort: losing the latest write only pauses access sooner. A pause needs more, see [pause]. */
    private fun store(s: SavedSession): Boolean {
        val written = runCatching { sessionFile.write(s.encode()) }.isSuccess
        if (written) stored = s
        return written
    }

    /**
     * Keeps a completed sign-in. The same account's data stays, and the server is told to end its
     * earlier token. Another account's sign-in is refused: its data is never replaced without a sign-out.
     */
    fun signedIn(session: HostedSession) {
        load()
        val earlier = synchronized(lock) {
            val before = saved
            if (ending || mutableState.value == SessionState.Unreadable) throw SignInException(SignInFailure.OTHER_ACCOUNT)
            if (before != null && !before.session.sameAccount(session)) throw SignInException(SignInFailure.OTHER_ACCOUNT)
            val next = SavedSession(session, clock())
            try {
                sessionFile.write(next.encode())
            } catch (_: Exception) {
                throw SignInException(SignInFailure.STORAGE)
            }
            saved = next
            stored = next
            refresh()
            before?.takeIf { !it.expired }
        }
        if (earlier != null) tell(earlier.session.token)
    }

    /** Ends a session that was started but not kept. */
    fun discard(session: HostedSession) {
        tell(session.token)
    }

    /** Asks the server to end [token], for at most [tellLimitMs]. True once it says it has. */
    private fun tell(token: String): Boolean {
        val answer = CompletableFuture<Boolean>()
        // Its own thread: a name lookup, for one, can't be interrupted.
        thread(isDaemon = true, name = "calendar-logout") { answer.complete(runCatching { logout(token) }.getOrDefault(false)) }
        return try {
            answer.get(tellLimitMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            false
        }
    }

    /**
     * [api] with every calendar list read as a check of the session. A list the server gives
     * confirms it. One answer that it was revoked isn't enough to end it: a second route must agree.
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
                list.says(ACCOUNT_REVOKED) || list.says(SESSION_REVOKED) -> {
                    val second = api.wraps()
                    when {
                        list.says(ACCOUNT_REVOKED) && second.says(ACCOUNT_REVOKED) -> revoked(used)
                        list.says(SESSION_REVOKED) && second.says(SESSION_REVOKED) -> expired(used)
                        second is ApiResult.Ok -> confirmed(used)
                        else -> refused(used)
                    }
                }
                list.says(SESSION_EXPIRED) -> expired(used)
                list.says(HttpSyncApi.REFUSED) || list.says(ORG_NOT_ACTIVE, status = 403) -> refused(used)
                else -> synchronized(lock) { refresh() }
            }
            return if (current() == null) SIGNED_OUT else list
        }
    }

    private fun ApiResult<*>.says(code: String, status: Int = 401) = this is ApiResult.Failed && this.status == status && this.code == code

    /** Runs [change] unless the session [used] for the request has been replaced or ended since. */
    private fun ifStill(used: HostedSession, change: (SavedSession) -> Unit) = synchronized(lock) {
        saved?.takeIf { it.session === used && !ending }?.let(change)
        Unit
    }

    private fun confirmed(used: HostedSession) = ifStill(used) {
        val now = clock()
        val next = it.copy(confirmed = now, refused = false, seenWallMs = now.wallMs)
        saved = next
        // Written at most every few minutes, but always after a pause, a restart or a changed clock.
        val written = stored?.confirmed
        val recent = written != null && now.boot == written.boot && now.wallMs - written.wallMs in 0..WRITE_EVERY_MS
        if (it.refused || !recent) store(next)
        refresh()
    }

    private fun expired(used: HostedSession) = pause(used) { it.copy(expired = true) }

    private fun refused(used: HostedSession) = pause(used) { it.copy(refused = true) }

    private fun pause(used: HostedSession, change: (SavedSession) -> SavedSession) = ifStill(used) {
        val next = change(it)
        saved = next
        // The older copy doesn't know of the pause, and a restart in an outage would open it. Without
        // a session the next start needs a sign-in; the data stays.
        if (!store(next)) runCatching { sessionFile.delete() }
        refresh()
    }

    private fun revoked(used: HostedSession) = ifStill(used) {
        server = EndingMark.Server.REVOKED
        runCatching { endingMark.set(it.mark()) } // without it, the next answer confirms the revocation again
        beginEnding(SessionState.Ending)
        end()
    }

    /**
     * The person's own sign-out. It is recorded first; when even that fails nothing has begun, so
     * the session simply stays. Takes [tellLimitMs] at most before the deletion starts.
     */
    fun signOut(): SignOut {
        val leaving = synchronized(lock) {
            if (mutableState.value == SessionState.Loading) read()
            if (mutableState.value is SessionState.SignedOut) return SignOut.DONE
            if (mutableState.value == SessionState.SigningOut) return SignOut.UNFINISHED // the first tap is still at it
            if (!ending) server = EndingMark.Server.UNTOLD
            if (runCatching { endingMark.set(saved?.mark() ?: endingMark.read() ?: EndingMark.UNREADABLE) }.isFailure && !ending) return SignOut.NOT_STARTED
            beginEnding(SessionState.SigningOut)
            saved
        }
        // An expired session has ended by itself; one this device can't read stays untold.
        val told = leaving != null && server == EndingMark.Server.UNTOLD && (leaving.expired || tell(leaving.session.token))
        return synchronized(lock) {
            if (told) {
                server = EndingMark.Server.TOLD
                runCatching { endingMark.set(leaving.mark()) } // without it, a restart only says less than it knows
            }
            end()
            if (ending) SignOut.UNFINISHED else SignOut.DONE
        }
    }

    private fun SavedSession.mark() = EndingMark(session.storeId, id, server).toString()

    private fun beginEnding(shown: SessionState) {
        ending = true
        mutableState.value = shown
        generation.raise()
    }

    /**
     * Deletes everything. The mark goes last, so a crash or a failure on the way is finished later
     * and never brings the session back.
     */
    private fun end() {
        ending = true
        mutableState.value = try {
            data.wipe(saved?.session?.storeId ?: endingMark.read()?.let(EndingMark::parse)?.storeId)
            sessionFile.delete()
            endingMark.clear()
            saved = null
            ending = false
            SessionState.SignedOut(revoked = server == EndingMark.Server.REVOKED, untold = server == EndingMark.Server.UNTOLD)
        } catch (_: Exception) {
            SessionState.Ending
        }
    }

    companion object {
        /** How long an outage is tolerated before access pauses (owner rule). */
        const val GRACE_MS = 24L * 60 * 60 * 1000

        /** How long a sign-out waits for the server before it deletes. */
        const val TELL_LIMIT_MS = 5_000L
        const val WRITE_EVERY_MS = 5L * 60 * 1000

        /** The account was disabled or removed, or its organisation deleted: the only code that deletes. */
        const val ACCOUNT_REVOKED = "account_revoked"

        /** Signed out on the server, and all an older server says for any of these. */
        const val SESSION_REVOKED = "session_revoked"
        const val SESSION_EXPIRED = "session_expired"

        /** The server's `403` for a suspended organisation: the session goes on once it is active again. */
        const val ORG_NOT_ACTIVE = "org_not_active"
        private val SIGNED_OUT = ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT)
    }
}
