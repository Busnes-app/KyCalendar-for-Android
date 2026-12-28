package org.kysecurity.calendar.core.session

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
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
interface LocalData {
    /**
     * Deletes what belongs to the account [storeId], and throws when any of it is still there afterwards.
     * With [keepFloor] the record of what this phone last verified stays: it holds no content and no
     * key, and the account's next sign-in is checked against it.
     */
    fun wipe(storeId: String, keepFloor: Boolean)

    /**
     * Deletes the calendar keys of the account [storeId], and nothing else. Null means every account's:
     * for when no session is stored, or the one that ends doesn't say whose it is.
     */
    fun dropKeys(storeId: String?)

    /** Whether any account's data is here. */
    fun any(): Boolean

    /** Deletes every account's data, and throws when any of it is still there afterwards. */
    fun wipeAll()
}

/** A session and the ID of the sign-in that brought it. */
class SignedIn(val session: HostedSession, val id: String)

sealed class SessionState {
    /** Not read from disk yet. */
    data object Loading : SessionState()

    /**
     * [revoked]: the server confirmed that this device's access was ended. [untold]: this device
     * is signed out, but the server didn't confirm it and may accept the sign-in until it expires.
     * [leftovers]: calendar data is still here, hidden. Its account's next sign-in finds it again, and
     * only the person can say that it goes ([SessionKeeper.removeAll]).
     */
    data class SignedOut(val revoked: Boolean = false, val untold: Boolean = false, val leftovers: Boolean = false) : SessionState()
    data object Active : SessionState()

    /** Signed in, but nothing may be shown: [expired], [refused] ([suspended]: because of the organisation), or too long since the server accepted it. */
    data class Paused(val expired: Boolean, val refused: Boolean = false, val suspended: Boolean = false) : SessionState()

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
 * Owns the hosted session: what is kept, when access pauses and the only three ways data is deleted.
 *
 * - **Deletion** needs the person's own [signOut] or [removeAll], or the same final answer from two different
 *   routes ([checked]): [ACCOUNT_REVOKED], the account was disabled or removed, or its organisation deleted; or
 *   [DEVICE_REVOKED], this sign-in was ended on purpose or this phone removed. One of each is not enough. A
 *   `403`, a plain `401`, a `5xx`, no network or an unreadable answer never deletes anything.
 * - **A refusal** in the server's own format, and a revocation the second route didn't confirm,
 *   pause access at once. The token stays in use, so the next answer that accepts it ends the pause.
 *   A `401` that isn't the server's own, such as a proxy's page, is an outage.
 * - **Outages** are tolerated for [GRACE_MS] since the server last accepted the session, or until
 *   the phone restarts; then access pauses until it does again ([SavedSession.confirmedWithin]).
 * - **A session the server ended** ([SESSION_REVOKED] from both routes, or [SESSION_EXPIRED]) is
 *   only signed out: its token opens nothing again and the data waits, hidden, for the same account's
 *   next sign-in. It never deletes. For [ASK_AFTER_END_MS] the token is used for one question, whether
 *   the account or this phone was revoked since ([askAfterEnd]).
 * - **A suspended organisation** ([ORG_NOT_ACTIVE]) pauses access at once, says so and never deletes.
 * - **Sign-out** is recorded in [endingMark] first, for this account and this sign-in. Then the server is told, for at most
 *   [tellLimitMs], and then the account's files go, told or not. No token is kept to tell it later: the
 *   person hears that the sign-in may live on. A sign-out cut short is finished at the next start,
 *   without asking the server first. Nobody can sign in until it is, and only the account's own
 *   files are deleted: [account] names them even when the session can't be read. When nothing names
 *   them the sign-in ends and the files stay: whose they are is never guessed.
 * - **A mark that can't be read** says that something was to end, not what. Nothing is shown and
 *   nothing deleted while it is read again; the person's own [signOut] settles it.
 * - **Nothing is deleted before the mark is safely on disk**, for a revocation too ([record]).
 * - **[generation]** is raised when an ending begins, before anything is deleted.
 *
 * [current] never blocks. Everything else does disk or network work, off the main thread.
 */
class SessionKeeper(
    private val origin: String,
    private val sessionFile: SealedFile,
    private val endingMark: DurableMark,
    /** Names the signed-in account's store ([HostedSession.storeId]) without needing the session. */
    private val account: DurableMark,
    /** Set when a pause could be neither saved nor its older session removed: that one starts paused. */
    private val pausedMark: DurableMark,
    /** Set once the server's confirmed answer deleted an account here, so that the next start can still say why. */
    private val removedMark: DurableMark,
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

    /** What that ending is about; null while [ending] when the mark can't be read. */
    private var about: EndingMark? = null

    /** [about] is in [endingMark]. */
    private var recorded = false

    /** The account whose sign-in [undo] ended, so that a [signOut] at the same moment still deletes its files. */
    private var undone: EndingMark? = null

    /** A pause is only in memory: the file still holds a session that would open. */
    private var unsaved = false
    private val mutableState = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = mutableState

    fun phoneTime(): PhoneTime = clock()

    /** The session requests may use, or null: signed out, ending or expired. */
    fun current(): HostedSession? = saved?.takeIf { !ending && !it.expired }?.session

    /** The sign-in whose calendars may be shown, or null: also while access is paused. */
    fun shown(): SignedIn? = synchronized(lock) { saved?.takeIf { mutableState.value == SessionState.Active }?.let { SignedIn(it.session, it.id) } }

    /**
     * The store ID of the account whose reminders may ring, or null. A phone that was offline for long or
     * restarted still reminds: only what the server ended, refused or suspended, and a sign-out, stop it.
     */
    fun reminding(): String? = synchronized(lock) {
        load()
        saved?.takeIf { !it.expired && !it.refused && (state.value == SessionState.Active || state.value is SessionState.Paused) }?.session?.storeId
    }

    /** The session the server ended, while it is still asked about ([askAfterEnd]). */
    fun ended(): HostedSession? = saved?.takeIf { !ending && it.endedWithin(ASK_AFTER_END_MS, clock()) }?.session

    /**
     * Asks whether the account or the phone of the [ended] session was revoked since. Only that, confirmed by two
     * routes, changes anything: it deletes as in [checked]. No answer ends the pause. [apiFor] sends the
     * token of the session it is given, so both questions and what follows are about that one.
     */
    fun askAfterEnd(apiFor: (HostedSession) -> SyncApi) {
        val used = ended() ?: return
        val api = apiFor(used)
        val verdict = api.calendars().finalCode() ?: return
        if (api.wraps().says(verdict)) revoked(used)
    }

    /** Calendars may be on screen, on a confirmation older than [CONFIRM_EVERY_MS]. Never while paused or signed out. */
    fun isCheckDue(): Boolean = mutableState.value == SessionState.Active && saved?.confirmedWithin(CONFIRM_EVERY_MS, clock()) == false

    /**
     * Returns once no check is due any more, or [limitMs] after the session was loaded: before that nothing
     * can be asked. Only an answer that settles it ends the wait early: the account is confirmed, paused or
     * gone. Asks nothing itself.
     */
    suspend fun awaitCheck(limitMs: Long = COVER_LIMIT_MS) {
        mutableState.first { it != SessionState.Loading }
        withTimeoutOrNull(limitMs) {
            while (isCheckDue()) delay(COVER_POLL_MS)
        }
    }

    /** Reads the session once; a failed read or an unfinished ending is tried again on each call. */
    fun load(): SessionState = synchronized(lock) {
        when (mutableState.value) {
            SessionState.Loading, SessionState.Unreadable -> read()
            SessionState.SigningOut -> Unit // [signOut] does the deleting
            SessionState.Ending -> if (about == null) read() else end()
            else -> refresh()
        }
        dateEnd()
        mutableState.value
    }

    /**
     * An older version of the app didn't store when the session ended, and the last accepted request may
     * be long before that: the days of [askAfterEnd] start now. If that can't be saved, it holds for this
     * process and the next [load] tries again.
     */
    private fun dateEnd() {
        val ended = saved?.takeIf { !ending && it.expired } ?: return
        val dated = if (ended.expiredWallMs == null) ended.copy(expiredWallMs = clock().wallMs) else ended
        saved = dated
        if (stored?.let { it.expired && it.expiredWallMs == null } == true) {
            runCatching { sessionFile.write(dated.encode()) }.onSuccess { stored = dated }
        }
    }

    private fun read() {
        val mark = endingMark.read()
        val parsed = mark?.let(EndingMark::parse)
        var unreadable = false
        val found = try {
            sessionFile.read()?.let(SavedSession::decode)
        } catch (_: Exception) {
            unreadable = true
            null
        }
        when {
            mark != null && parsed == null -> {
                ending = true
                saved = found
                mutableState.value = SessionState.Ending
            }
            parsed != null && !stale(parsed, found) -> {
                ending = true
                saved = found
                about = parsed
                recorded = true
                end()
            }
            // Another build's account: its token must not reach this build's server.
            unreadable || (found != null && found.session.origin != origin) -> {
                saved = null
                ending = false
                mutableState.value = SessionState.Unreadable
            }
            else -> {
                unsaved = found != null && pausedMark.read() != null
                saved = if (unsaved) found?.copy(refused = true) else found
                stored = found
                ending = false
                // Left by a sign-in that was cut short: they open nothing.
                if (found == null) runCatching { data.dropKeys(null) }
                if (found == null) mutableState.value = SessionState.SignedOut(revoked = removedMark.read() != null, leftovers = data.any()) else refresh()
            }
        }
    }

    /** A mark about another sign-in than the stored one: what it was for is gone, so it ends nothing here. */
    private fun stale(mark: EndingMark, found: SavedSession?): Boolean {
        if (found == null) return false
        val sameStore = mark.storeId == null || mark.storeId == found.session.storeId
        if (sameStore && (mark.session == null || mark.session == found.id)) return false
        runCatching {
            if (!sameStore) data.wipe(mark.storeId, keepFloor = mark.server == EndingMark.Server.REVOKED)
            endingMark.clear()
        }
        return true
    }

    private fun refresh() {
        if (ending) return
        val s = saved ?: return
        if (unsaved) unsaved = !(store(s) || forget())
        mutableState.value = when {
            s.expired -> SessionState.Paused(expired = true)
            s.refused -> SessionState.Paused(expired = false, refused = true, suspended = s.suspended)
            !s.confirmedWithin(GRACE_MS, clock()) -> SessionState.Paused(expired = false)
            else -> SessionState.Active
        }
    }

    /** Best effort: losing the latest write only pauses access sooner. A pause needs more, see [pause]. */
    private fun store(s: SavedSession): Boolean {
        val written = runCatching { sessionFile.write(s.encode()) }.isSuccess
        if (written) {
            stored = s
            runCatching { pausedMark.clear() } // one that stays only asks the server first
        }
        return written
    }

    /**
     * Takes the session off the disk; the next start then needs a sign-in, and the data stays. If
     * it won't go, it is marked to start paused.
     */
    private fun forget(): Boolean {
        if (runCatching { sessionFile.delete() }.isSuccess) {
            stored = null
            return true
        }
        return runCatching { pausedMark.set("paused") }.isSuccess
    }

    /**
     * Keeps a completed sign-in. The same account's data stays, and the server is told to end its
     * earlier token. Another account's sign-in is refused: its data is never replaced without a sign-out.
     * [asked] is the [phoneTime] from before the server was asked for [session].
     * [wanted] is asked last, where a [signOut] can't come between the answer and the saving. Then
     * [keep] stores what opens the calendars, bound to the ID it is given, and the session goes last.
     */
    fun signedIn(session: HostedSession, asked: PhoneTime = phoneTime(), keep: (signInId: String) -> Unit = {}, wanted: () -> Boolean = { true }) {
        load()
        val earlier = synchronized(lock) {
            val before = saved
            if (ending || mutableState.value == SessionState.Unreadable) throw SignInException(SignInFailure.OTHER_ACCOUNT)
            if (before != null && !before.session.sameAccount(session)) throw SignInException(SignInFailure.OTHER_ACCOUNT)
            if (!wanted()) throw SignInException(SignInFailure.CANCELLED)
            val next = SavedSession(session, asked)
            keep(next.id)
            try {
                account.set(session.storeId)
                sessionFile.write(next.encode())
            } catch (_: Exception) {
                throw SignInException(SignInFailure.STORAGE)
            }
            saved = next
            stored = next
            undone = null
            unsaved = false
            runCatching { pausedMark.clear() }
            runCatching { removedMark.clear() }
            refresh()
            before?.takeIf { !it.expired }
        }
        if (earlier != null) tell(earlier.session.token)
    }

    /**
     * Ends [session], which the person cancelled while [signedIn] saved it, here and on the server.
     * It alone: no account's files go, unless the cancel was part of a [signOut].
     */
    fun undo(session: HostedSession) {
        synchronized(lock) {
            val kept = saved?.takeIf { !ending && it.session == session } ?: return
            about = EndingMark(storeId = null, session = kept.id)
            recorded = false
            beginEnding(SessionState.Ending)
            end()
            undone = EndingMark(session.storeId, session = null)
            untold(false) // not known yet
        }
        val told = tell(session.token)
        synchronized(lock) {
            if (told) undone = undone?.copy(server = EndingMark.Server.TOLD)
            untold(!told)
        }
    }

    private fun untold(value: Boolean) {
        mutableState.value = (mutableState.value as? SessionState.SignedOut)?.copy(untold = value) ?: return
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
     * Only a `401` counts: `403 device_revoked` changes nothing here, because this phone enrols no device.
     * TODO: decide what it must delete before phones enrol.
     */
    fun checked(api: SyncApi): SyncApi = object : SyncApi by api {
        override fun calendars(): ApiResult<List<ServerCalendar>> {
            val used = current() ?: return unlessUnsaved(SIGNED_OUT)
            // From before the request: the phone may sleep between the answer and its use here.
            val asked = clock()
            val list = api.calendars()
            val verdict = list.finalCode()
            when {
                list is ApiResult.Ok -> confirmed(used, asked)
                verdict != null || list.says(SESSION_REVOKED) -> {
                    val second = api.wraps()
                    when {
                        verdict != null && second.says(verdict) -> revoked(used)
                        list.says(SESSION_REVOKED) && second.says(SESSION_REVOKED) -> expired(used)
                        second is ApiResult.Ok -> confirmed(used, asked)
                        else -> refused(used)
                    }
                }
                list.says(SESSION_EXPIRED) -> expired(used)
                list.says(HttpSyncApi.REFUSED) -> refused(used)
                list.says(ORG_NOT_ACTIVE, status = 403) -> refused(used, suspended = true)
                else -> synchronized(lock) { refresh() }
            }
            return unlessUnsaved(if (current() == null) SIGNED_OUT else list)
        }

        /** While a pause isn't on disk the pass counts as failed, so that it is tried again soon. */
        private fun unlessUnsaved(answer: ApiResult<List<ServerCalendar>>) = synchronized(lock) {
            if (unsaved) refresh()
            if (unsaved) ApiResult.Unreachable else answer
        }
    }

    private fun ApiResult<*>.says(code: String, status: Int = 401) = this is ApiResult.Failed && this.status == status && this.code == code

    /** Which of the two answers that delete this is, once a second route gives the same one. */
    private fun ApiResult<*>.finalCode() = listOf(ACCOUNT_REVOKED, DEVICE_REVOKED).firstOrNull { says(it) }

    /** Runs [change] unless the session [used] for the request has been replaced or ended since. */
    private fun ifStill(used: HostedSession, change: (SavedSession) -> Unit) = synchronized(lock) {
        saved?.takeIf { it.session === used && !ending }?.let(change)
        Unit
    }

    private fun confirmed(used: HostedSession, asked: PhoneTime) = ifStill(used) {
        val next = it.copy(confirmed = asked, refused = false, suspended = false)
        saved = next
        unsaved = false // an older copy may open again
        // Written at most every few minutes, but always after a pause or a restart.
        if (it.refused || stored?.confirmedWithin(WRITE_EVERY_MS, asked) != true) store(next)
        refresh()
    }

    private fun expired(used: HostedSession) = pause(used) { it.copy(expired = true, expiredWallMs = clock().wallMs) }

    /** The latest refusal gives the reason: one that doesn't name the organisation says nothing about it. */
    private fun refused(used: HostedSession, suspended: Boolean = false) = pause(used) { it.copy(refused = true, suspended = suspended) }

    private fun pause(used: HostedSession, change: (SavedSession) -> SavedSession) = ifStill(used) {
        saved = change(it)
        // The older copy doesn't know of the pause, and a restart in an outage would open it: it is
        // replaced or removed, now or on a later try.
        unsaved = true
        refresh()
    }

    private fun revoked(used: HostedSession) = ifStill(used) {
        about = it.mark(EndingMark.Server.REVOKED)
        recorded = false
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
            val cancelled = undone
            if (mutableState.value is SessionState.SignedOut && cancelled == null) return SignOut.DONE
            if (mutableState.value == SessionState.SigningOut) return SignOut.UNFINISHED // the first tap is still at it
            if (!recorded || cancelled != null) {
                val next = cancelled ?: about ?: saved?.mark(EndingMark.Server.UNTOLD) ?: EndingMark(account.read()?.takeIf(STORE_ID::matches), null)
                if (runCatching { endingMark.set(next.toString()) }.isFailure) return if (ending) SignOut.UNFINISHED else SignOut.NOT_STARTED
                about = next
                recorded = true
            }
            beginEnding(SessionState.SigningOut)
            saved
        }
        // An expired session has ended by itself; one this device can't read stays untold.
        val told = leaving != null && about?.server == EndingMark.Server.UNTOLD && (leaving.expired || tell(leaving.session.token))
        return synchronized(lock) {
            if (told) {
                about = about?.copy(server = EndingMark.Server.TOLD)
                runCatching { endingMark.set(about.toString()) } // without it, a restart only says less than it knows
            }
            end()
            if (ending) SignOut.UNFINISHED else SignOut.DONE
        }
    }

    /**
     * The person's own removal of every calendar on this device, whoever they belong to. Only while
     * signed out. False when something is left; then it is offered again.
     */
    fun removeAll(): Boolean = synchronized(lock) {
        val signedOut = mutableState.value as? SessionState.SignedOut ?: return false
        generation.raise()
        val settled = generation.settled()
        val gone = runCatching { data.wipeAll() }.isSuccess && settled
        if (gone) runCatching { account.clear() }
        mutableState.value = signedOut.copy(leftovers = !settled || data.any()) // The late write may still leave something.
        gone
    }

    private fun SavedSession.mark(server: EndingMark.Server) = EndingMark(session.storeId, id, server)

    private fun beginEnding(shown: SessionState) {
        ending = true
        mutableState.value = shown
        generation.raise()
    }

    /**
     * Deletes the account's files. The mark goes last, so a crash or a failure on the way is
     * finished later and never brings the session back. So is an ending during which a write from
     * before it hung: that write may still come, and what it leaves is deleted then.
     */
    private fun end() {
        ending = true
        mutableState.value = try {
            val ended = about!!
            if (!recorded) record(ended)
            val settled = generation.settled()
            // Only the person's own ending lets go of what the phone knows about the account.
            ended.storeId?.let { data.wipe(it, keepFloor = ended.server == EndingMark.Server.REVOKED) }
            if (ended.storeId == null) data.dropKeys(saved?.session?.storeId)
            check(settled) { "a write from before the ending is still under way" }
            sessionFile.delete()
            pausedMark.clear()
            account.clear()
            // Only the reason on screen hangs on it.
            runCatching { if (ended.server == EndingMark.Server.REVOKED) removedMark.set("removed") else removedMark.clear() }
            endingMark.clear()
            saved = null
            stored = null
            unsaved = false
            about = null
            if (ended.storeId != null) undone = null
            recorded = false
            ending = false
            SessionState.SignedOut(ended.server == EndingMark.Server.REVOKED, ended.server == EndingMark.Server.UNTOLD, leftovers = data.any())
        } catch (_: Exception) {
            SessionState.Ending
        }
    }

    /**
     * Puts a revocation's mark on disk, or throws. If that fails, the stored session is closed
     * first, paused, removed or marked, so that a restart doesn't open it: paused, the server confirms the
     * revocation again. Removing it needs no room and may make some, so the mark is tried once more.
     */
    private fun record(mark: EndingMark) {
        if (runCatching { endingMark.set(mark.toString()) }.isFailure) {
            if (saved?.let { store(it.copy(refused = true)) } != true) forget()
            endingMark.set(mark.toString())
        }
        recorded = true
    }

    companion object {
        /** How long an outage is tolerated before access pauses (owner rule). */
        const val GRACE_MS = 24L * 60 * 60 * 1000

        /**
         * How long an ended session is still asked about: the servers know a removed account's
         * sign-ins for at least that long.
         */
        const val ASK_AFTER_END_MS = 100L * 24 * 60 * 60 * 1000

        /** Calendars are shown on a confirmation at most this old; an older one waits for the server, see [awaitCheck]. */
        const val CONFIRM_EVERY_MS = 15L * 60 * 1000

        /** How long calendars stay covered at a return while the server doesn't answer. */
        const val COVER_LIMIT_MS = 3_000L
        private const val COVER_POLL_MS = 50L

        /** How long a sign-out waits for the server before it deletes. */
        const val TELL_LIMIT_MS = 5_000L
        const val WRITE_EVERY_MS = 5L * 60 * 1000

        /** The account was disabled or removed, or its organisation deleted. Only this and [DEVICE_REVOKED] delete. */
        const val ACCOUNT_REVOKED = "account_revoked"

        /** With `401` only: somebody ended this sign-in on purpose, or removed this phone. */
        const val DEVICE_REVOKED = "device_revoked"

        /** Signed out on the server, and all an older server says for any of these. */
        const val SESSION_REVOKED = "session_revoked"
        const val SESSION_EXPIRED = "session_expired"

        /** The server's `403` for a suspended organisation: the session goes on once it is active again. */
        const val ORG_NOT_ACTIVE = "org_not_active"
        private val STORE_ID = Regex("[0-9a-f]{32}")
        private val SIGNED_OUT = ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT)
    }
}
