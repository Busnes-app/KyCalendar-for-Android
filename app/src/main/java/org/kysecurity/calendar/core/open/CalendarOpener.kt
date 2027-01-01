package org.kysecurity.calendar.core.open

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import org.kysecurity.calendar.core.edit.Edit
import org.kysecurity.calendar.core.edit.editLock
import org.kysecurity.calendar.core.session.EndedException
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.SignedIn
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EditScope
import org.kysecurity.calendar.core.view.EventView
import org.kysecurity.calendar.core.view.StoredEntry
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Opens the signed-in account's calendars from the keys this phone keeps, with what was last synced,
 * and holds them open only while somebody looks at them: [want] to [close].
 *
 * The floor ([CalendarKeys]) is raised before anything opened is handed out. A state is published
 * only if neither [close] nor an ending came meanwhile.
 *
 * [opening] is held during a whole [refresh], and taken before every other lock. [close] never takes it,
 * so an ending or a screen going away waits for no opening.
 */
class CalendarOpener(
    private val core: CalendarCore,
    private val phone: PhoneLock,
    private val keysOf: (storeId: String) -> CalendarKeys,
    private val shown: () -> SignedIn?,
    private val generation: Generation,
    private val opening: Any,
    /** The signed-in account's store, or null while it can't be opened. */
    private val store: () -> LocalStore?,
) {
    sealed interface State {
        /** Nobody is looking, or nobody is signed in. */
        data object Closed : State
        data object Opening : State

        /** Nothing opens yet, and the server hasn't been read in full since: no reason to complain. */
        data object WaitingForSync : State
        data object NoScreenLock : State
        data object PhoneLocked : State

        /** The kept keys are missing or don't open: the next sign-in stores new ones. */
        data object SignInAgain : State

        /** Not the account this phone kept, or an older state of it. Nothing opens and nothing is deleted. */
        data object AccountChanged : State
        data object Failed : State

        /** A new one after each sync, also when only the rows have changed. */
        class Open internal constructor(val safetyNumber: String, val calendars: List<ShownCalendar>, private val handles: Handles) : State {
            /** Opens a stored event; null when it doesn't open. Never written anywhere. */
            fun read(obj: ServerObject, zone: ZoneId): EventView? = handles.read(obj, zone)

            /** Why nothing can be written in [calendar] with these keys; null when it can. */
            fun lock(calendar: String): EditLock? = handles.lock(calendar)

            /** An entry as the editor needs it; null when it doesn't open. For memory only. */
            fun entry(obj: ServerObject, zone: ZoneId): StoredEntry? = handles.entry(obj, zone)

            /**
             * [edit] done to [current], or a new [component] called [name], sealed under the calendar's newest key.
             * Null when nothing of the entry is left. Throws when it can't.
             */
            fun seal(edit: Edit, calendar: String, component: String, name: String, current: ServerObject?, zone: ZoneId, nowMs: Long): SealedParts? =
                handles.seal(edit, calendar, component, name, current, zone, nowMs)

            /** The same keys as [other], never closed between: what was read from it may stay in sight. */
            fun continues(other: Open): Boolean = handles === other.handles
        }
    }

    /**
     * [name] is null when nobody vouches for one. With a [refusal] nothing of the calendar opens;
     * [waiting] means that the next complete sync may still change that.
     */
    class ShownCalendar(val id: String, val name: String?, val refusal: Refusal?, val waiting: Boolean)

    private val mutableState = MutableStateFlow<State>(State.Closed)
    val state: StateFlow<State> = mutableState

    /** Guards the fields below. Held for moments only, with no other lock taken inside. */
    private val lock = Any()
    private var wanted = false
    private var epoch = 0L
    private var handles: Handles? = null

    /** The sign-in for which this process has read every key the server lists. */
    @Volatile
    private var synced: String? = null

    /**
     * Somebody is looking: [refresh], which the caller runs next, and each sync open what there is, until
     * [close]. Never waits, so the screen calls both in the order in which it comes and goes.
     */
    fun want() = synchronized(lock) {
        wanted = true
        if (mutableState.value == State.Closed) mutableState.value = State.Opening
    }

    /** Lets go of every key and opened text at once. */
    fun close() {
        synchronized(lock) {
            wanted = false
            epoch++
            replace(State.Closed, null)
        }
    }

    /** For [org.kysecurity.calendar.core.sync.SyncRunner]: called before the keys are read, and what it returns after. */
    fun readingKeys(): (complete: Boolean) -> Unit {
        // A sign-in that is replaced meanwhile isn't the one these keys were read for.
        val id = shown()?.id
        return { complete ->
            if (complete && id != null) synced = id
            refresh()
        }
    }

    /** Opens or looks again, if somebody is looking. Reads files, so never on the main thread. */
    fun refresh(): Unit = synchronized(opening) {
        val (at, old) = synchronized(lock) {
            if (!wanted) return@synchronized null
            epoch to handles
        } ?: return@synchronized
        val now = generation.now
        var made: Handles? = null
        val state = try {
            look(now, old) { made = it }
        } catch (_: EndedException) {
            State.Closed
        } catch (_: Exception) {
            State.Failed
        }
        val current = made ?: old
        val published = synchronized(lock) {
            if (epoch != at) return@synchronized false
            if (generation.now != now) {
                replace(State.Closed, null)
                return@synchronized false
            }
            replace(state, current.takeIf { state is State.Open })
            true
        }
        if (!published || state !is State.Open) made?.close()
    }

    /** Inside [lock]. */
    private fun replace(state: State, next: Handles?) {
        mutableState.value = state
        handles?.takeIf { it !== next }?.close()
        handles = next
    }

    private fun look(now: Long, old: Handles?, made: (Handles) -> Unit): State {
        val signedIn = shown() ?: return State.Closed
        if (!phone.secure) return State.NoScreenLock
        if (phone.locked) return State.PhoneLocked
        val store = store() ?: return State.WaitingForSync
        val served = Served.account(signedIn.session.orgId, signedIn.session.userId) { store.chain(it, null) }
        val synced = synced == signedIn.id
        val calendars = store.calendars().filter { !it.archived }.map { cal ->
            val wraps = store.wraps(cal.id)
            // Before a complete sync a calendar without a wrap may only not have been read yet: it waits.
            // After one, the server lists none, and the core decides what that is worth.
            val snapshot = if (cal.own && (synced || Served.isWrapped(cal, wraps))) Served.calendar(cal, wraps, store.chain(ChainKind.CALENDAR, cal.id), store.chain(ChainKind.GRANT, cal.id)) else null
            cal to snapshot
        }
        val digest = digest(served, calendars)
        if (old != null && old.signInId == signedIn.id && old.digest.contentEquals(digest)) return old.shown(synced)

        val files = keysOf(signedIn.session.storeId)
        val floor = try {
            twice { files.floor() }
        } catch (_: AccountChanged) {
            return if (phone.locked) State.PhoneLocked else State.AccountChanged
        }
        val stored = try {
            twice { files.open(signedIn.id) }
        } catch (_: UnreadableRecord) {
            null
        } ?: return if (phone.locked) State.PhoneLocked else State.SignInAgain

        val account = try {
            core.openKept(served, floor, stored.secret)
        } catch (e: CoreRefused) {
            return when {
                // What was synced may be older than what a sign-in verified.
                !synced -> State.WaitingForSync
                e.reason == Refusal.ACCOUNT -> State.AccountChanged
                else -> State.Failed
            }
        } finally {
            stored.secret.fill(0)
        }
        val fresh = Handles(signedIn.id, digest, stored.safetyNumber, account, calendars.map { (cal, snapshot) -> account.opened(cal, snapshot) })
        made(fresh)
        // Also what is refused now has been seen, and nothing older is taken again.
        val next = account.floor()
        generation.commit(now) { files.raise(next, floor) }
        return fresh.shown(synced)
    }

    private fun KeptAccount.opened(cal: ServerCalendar, snapshot: ByteArray?): Calendar {
        if (!cal.own) return Calendar(cal, null, null, Refusal.SHARED)
        if (snapshot == null) return Calendar(cal, null, null, Refusal.FAILED)
        return try {
            val handle = openCalendar(snapshot)
            Calendar(cal, handle, runCatching { handle.name() }.getOrNull()?.ifBlank { null }, null)
        } catch (e: CoreRefused) {
            Calendar(cal, null, null, e.reason)
        }
    }

    /** Keystore can fail once for no lasting reason. */
    private fun <T> twice(read: () -> T): T = try {
        read()
    } catch (_: Exception) {
        read()
    }

    private fun digest(account: ByteArray, calendars: List<Pair<ServerCalendar, ByteArray?>>): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        fun add(part: ByteArray) {
            sha.update("${part.size}:".toByteArray())
            sha.update(part)
        }
        add(account)
        for ((cal, snapshot) in calendars) {
            add("${cal.id} ${cal.own} ${cal.subscribed}".toByteArray())
            add(snapshot ?: ByteArray(0))
        }
        return sha.digest()
    }

    companion object {
        /** What ends an entry's name after its UID. The web names its entries the same way. */
        const val NAME_END = ".ics"
        private const val TASK = "VTODO"
    }

    internal class Calendar(val served: ServerCalendar, val handle: OpenCalendar?, val name: String?, val refusal: Refusal?)

    /** One opening of the account. What it read goes with it. */
    internal class Handles(
        val signInId: String, val digest: ByteArray, private val safetyNumber: String,
        private val account: KeptAccount, private val calendars: List<Calendar>,
    ) {
        /** [served] is the digest of all the core was given, so a view only ever stands for the very bytes it was checked with. */
        private data class Row(val calendar: String, val served: ByteBuffer)

        private val byId = calendars.associateBy { it.served.id }
        private val read = ConcurrentHashMap<Row, Optional<EventView>>()

        @Volatile
        private var closed = false

        fun shown(synced: Boolean) = State.Open(
            safetyNumber,
            calendars.map { ShownCalendar(it.served.id, it.name, it.refusal, waiting = !synced && it.refusal != null && it.refusal !in LASTING) },
            this,
        )

        fun read(obj: ServerObject, zone: ZoneId): EventView? {
            if (closed) return null
            val calendar = byId[obj.calendar]
            val handle = calendar?.handle ?: return null
            val served = Served.item(obj, obj.late ?: return null, calendar.served.subscribed, zone)
            val row = Row(obj.calendar, ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(served)))
            read[row]?.let { return it.orElse(null) }
            val view = runCatching { EventView.parse(String(handle.openObject(served))) }.getOrNull()
            if (closed) return null
            read[row] = Optional.ofNullable(view)
            return view
        }

        fun lock(calendar: String): EditLock? {
            val there = byId[calendar]
            if (there == null || closed) return EditLock.GONE
            return there.served.editLock() ?: when (there.handle?.writeRefusal()) {
                "" -> null
                null -> if (there.refusal == Refusal.SHARED) EditLock.SHARED else EditLock.UNREADABLE
                "shared" -> EditLock.SHARED
                "read-only" -> EditLock.SUBSCRIBED
                "due" -> EditLock.KEY_DUE
                else -> EditLock.UNREADABLE
            }
        }

        fun entry(obj: ServerObject, zone: ZoneId): StoredEntry? {
            val calendar = byId[obj.calendar]?.takeUnless { closed } ?: return null
            val served = Served.item(obj, obj.late ?: return null, calendar.served.subscribed, zone)
            return runCatching { StoredEntry.parse(obj.component, String(calendar.handle!!.openObject(served))) }.getOrNull()
        }

        fun seal(edit: Edit, calendar: String, component: String, name: String, current: ServerObject?, zone: ZoneId, nowMs: Long): SealedParts? {
            val into = byId[calendar]?.takeUnless { closed } ?: throw CoreRefused(Refusal.FAILED)
            val handle = into.handle ?: throw CoreRefused(into.refusal ?: Refusal.FAILED)
            if (current == null) {
                require(edit is Edit.Write && name.endsWith(NAME_END)) { "only a new entry has nothing before it" }
                return handle.sealNew(component, name.removeSuffix(NAME_END), edit.fields.toByteArray(), nowMs)
            }
            // Late parts not checked are never "nothing late".
            val served = Served.item(current, current.late ?: throw CoreRefused(Refusal.FAILED), into.served.subscribed, zone)
            return when (edit) {
                Edit.Delete -> null
                is Edit.DropOccurrence -> handle.sealWithout(served, edit.recurrenceId, nowMs)
                is Edit.Write -> {
                    val change = if (current.component == TASK) edit.fields else JSONObject().put("fields", JSONObject(edit.fields))
                        .put("scope", (edit.scope ?: EditScope.ALL).wire).put("recurrence_id", edit.recurrenceId).toString()
                    handle.sealEdit(current.component, served, change.toByteArray(), zone.id, nowMs)
                }
            }
        }

        fun close() {
            closed = true
            account.close()
            read.clear()
        }

        private companion object {
            /** No sync changes these; a sign-in or a later version of the app does. */
            val LASTING = setOf(Refusal.NEW_KEY, Refusal.SHARED)
        }
    }
}
