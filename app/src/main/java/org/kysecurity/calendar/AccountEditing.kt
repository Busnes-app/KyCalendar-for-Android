package org.kysecurity.calendar

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.kysecurity.calendar.core.edit.DraftKeeper
import org.kysecurity.calendar.core.edit.EditSession
import org.kysecurity.calendar.core.edit.LocalCopy
import org.kysecurity.calendar.core.edit.SealedWrite
import org.kysecurity.calendar.core.edit.Sealer
import org.kysecurity.calendar.core.edit.Step
import org.kysecurity.calendar.core.open.CalendarOpener
import org.kysecurity.calendar.core.open.CalendarOpener.State
import org.kysecurity.calendar.core.session.SignedIn
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.LateParts
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.TokenSource
import org.kysecurity.calendar.core.sync.checked
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.StoredTask
import org.kysecurity.calendar.core.view.TaskItem
import org.kysecurity.calendar.ui.Editing
import org.kysecurity.calendar.ui.OpenedEntry
import org.kysecurity.calendar.ui.Place
import org.kysecurity.calendar.ui.QuickWork
import org.kysecurity.calendar.ui.Work
import org.kysecurity.calendar.ui.WorkDraft
import java.time.ZoneId

/**
 * Changes the signed-in account's own calendars with the keys [opened] holds, one work at a time. [show] says what
 * can be changed and brings back a text that was left unfinished.
 *
 * An entry the server gives is checked against the stored one ([checked]) before it is opened or sealed over.
 */
internal class AccountEditing(
    private val opened: () -> State.Open?,
    private val shown: () -> SignedIn?,
    private val store: () -> LocalStore?,
    private val api: (TokenSource) -> SyncApi,
    private val token: TokenSource,
    private val late: LateParts,
    private val newName: () -> String,
    /** Whether this sign-in has a key to sign changes with. */
    private val signs: (SignedIn) -> Boolean,
    private val drafts: DraftKeeper,
    /** Reads everything from the server once and plans the reminders again. */
    private val sync: () -> Unit,
    /** Plans the reminders again from what is stored. Doesn't throw. */
    private val replan: () -> Unit,
    /** Runs off the main thread, whether or not a screen is still there. */
    private val soon: (() -> Unit) -> Unit,
    private val nowMs: () -> Long,
) : Editing {
    private class View(val home: DraftKeeper.Home, val open: State.Open, val zone: ZoneId, val places: List<Place>, val locks: Map<String, EditLock?>, val tasks: Map<EventId, Pair<String, TaskItem?>>, val signIn: Boolean)

    private val showing = Any()
    private var view by mutableStateOf<View?>(null)

    /** Guards what [work] is, and with it the order of what is written about it. */
    private val desk = Any()
    private var current by mutableStateOf<Work?>(null)

    /** Whose [current] is. It stays when the sign-in pauses. */
    private var home: DraftKeeper.Home? = null
    override var keeping by mutableStateOf(true)
        private set

    /** [show] has said what can be changed. */
    val ready get() = view != null
    override val places get() = view?.places.orEmpty()
    override val tasks get() = view?.tasks?.values?.mapNotNull { it.second }
    override val signInAgain get() = view?.signIn == true
    override val work get() = current

    /** Off the main thread. */
    fun show(open: State.Open?, unnamed: String, zone: ZoneId) {
        val left = synchronized(showing) {
            var found: SignedIn? = null
            val home = drafts.home { shown().also { found = it }?.let { it.session.storeId to it.id } }
            val signedIn = found
            val store = open?.let { store() }
            if (open == null || signedIn == null || home == null || store == null || opened() !== open) {
                view = null
                return
            }
            leaveEnded(signedIn.id)
            val signs = signs(signedIn)
            val readable = open.calendars.filter { it.refusal == null }
            val locks = open.calendars.associate { it.id to (open.lock(it.id) ?: EditLock.SIGN_IN.takeUnless { signs }) }
            val before = view?.takeIf { it.zone == zone && open.continues(it.open) }?.tasks.orEmpty()
            val waiting = store.unverified().groupBy { it.calendar }
            val tasks = readable.flatMap { cal ->
                (store.verified(cal.id) + waiting[cal.id].orEmpty()).filter { it.component == WorkDraft.TASK && !store.isQuarantined(cal.id, it.name, it.etag) }.map { obj ->
                    val id = EventId(cal.id, obj.name)
                    val name = cal.name ?: unnamed
                    val was = before[id]?.takeIf { it.first == obj.etag && it.second?.calendar == name }
                    id to (was ?: (obj.etag to (open.entry(obj, zone) as? StoredTask)?.let { TaskItem(id, name, it) }))
                }
            }.toMap()
            val left = if (current == null) restore(open, home, zone) else null
            view = View(home, open, zone, readable.filter { locks[it.id] == null }.map { Place(it.id, it.name ?: unnamed) }, locks, tasks, readable.isNotEmpty() && !signs)
            // Closed meanwhile: nothing that was read stays.
            if (opened() !== open || !drafts.stands(home)) view = null
            left
        }
        // What became of a save whose answer never came. Sends nothing.
        left?.session?.check()
    }

    /** At once, as the screen goes. What is being written stays. */
    fun hide() { view = null }

    /** The sign-in has ended, and with it what is open here, also while it is being sent. Called after the ending began. */
    fun forget() {
        hide()
        synchronized(desk) { current = null }
    }

    /** Nothing of a sign-in that has ended or been replaced is open in the next one, whether or not it could be kept. */
    private fun leaveEnded(signInId: String) = synchronized(desk) {
        if (home?.let { !drafts.sameSignIn(it, signInId) } == true) current = null
    }

    private fun restore(open: State.Open, home: DraftKeeper.Home, zone: ZoneId): Work? {
        val bytes = drafts.read(home) ?: return null
        val work = runCatching {
            WorkDraft.decode(bytes, open.safetyNumber, home.signInId, { open.entry(it, zone) }) { calendar, base, component, name -> make(home, calendar, base, component, name) }
        }.getOrNull() ?: return null
        synchronized(desk) {
            if (current != null || !drafts.stands(home) || shown()?.id != home.signInId) return null
            current = work
            this.home = home
        }
        return work
    }

    override fun lock(calendar: String): EditLock? = view?.locks.let { if (it == null || calendar !in it) EditLock.GONE else it[calendar] }

    override suspend fun entry(id: EventId): OpenedEntry? = quiet {
        val obj = store()?.get(id.calendar, id.name)?.obj ?: return@quiet null
        OpenedEntry(obj, opened()?.entry(obj, ZoneId.systemDefault()))
    }

    override suspend fun open(served: ServerObject): OpenedEntry {
        val obj = quiet { store()?.checked(served, late) } ?: served
        return OpenedEntry(served, opened()?.entry(obj, ZoneId.systemDefault()))
    }

    /** The store may be closed under it, by a sign-in that ends. */
    private fun <T> quiet(read: () -> T?): T? = runCatching(read).getOrNull()

    override fun session(calendar: String, base: ServerObject?, component: String): EditSession = make(view?.home, calendar, base, component, null)

    /** Its requests go only with a token of the sign-in of [home]: the token is read first, so one of a later sign-in is never sent. */
    private fun make(home: DraftKeeper.Home?, calendar: String, base: ServerObject?, component: String, name: String?) =
        EditSession(api { token.token()?.takeIf { home != null && drafts.stands(home) && shown()?.id == home.signInId } }, sealer(component), calendar, base, { store()?.syncToken(calendar) }, newName, name, copy(calendar, component))

    /**
     * A write that worked is stored here at once, so that the reminders follow it also when the connection goes right
     * after. The next pass reads it again like any other. A failure here is none of the write's: that pass brings it.
     */
    private fun copy(calendar: String, component: String) = LocalCopy { name ->
        val store = quiet { store() }
        val row = runCatching { store?.get(calendar, name)?.obj?.etag }
        ({ attempt, base, version ->
            quiet {
                val was = row.getOrThrow()
                val now = attempt.sealed?.let { sealed ->
                    val uid = base?.uid ?: name.removeSuffix(CalendarOpener.NAME_END)
                    val written = version!!
                    store!!.checked(ServerObject(calendar, name, written.etag, written.partsVersion, HttpSyncApi.skeletonOf(attempt.body!!), sealed, uid, component, base?.workerKeys.orEmpty()), late)
                }
                if (now == null || now.etag != was) store!!.replace(calendar, name, was, now)
                replan()
            }
        })
    }

    private fun sealer(component: String) = Sealer { edit, calendar, name, current ->
        val open = opened() ?: error("closed")
        val store = store() ?: error("closed")
        open.seal(edit, calendar, component, name, current?.let { store.checked(it, late) }, ZoneId.systemDefault(), nowMs())
            ?.let { SealedWrite(HttpSyncApi.putBody(it.skeleton, it.sealed, current?.partsVersion ?: 0), it.sealed) }
    }

    override fun begin(work: Work): Boolean = synchronized(desk) {
        if (current != null) return false
        home = view?.home?.takeIf(drafts::stands) ?: return false
        current = work
        keeping = true
        true
    }

    override fun keep(work: Work): Boolean {
        val turn = synchronized(desk) {
            // Left already, or about to be: its text has ended.
            if (work !== current || work.ending || work is QuickWork) return true
            drafts.next(home!!)
        }
        val kept = drafts.write(turn) { WorkDraft.encode(work, turn.home.signInId)!! }
        keeping = kept
        return kept
    }

    override fun keepSoon(work: Work) = soon { keep(work) }

    override fun end(work: Work) {
        val turn = synchronized(desk) {
            if (work !== current || work.ending) return
            if (work is QuickWork) {
                current = null
                return
            }
            work.leave()
            drafts.next(home!!)
        }
        drafts.end(turn)
        soon {
            val gone = drafts.clear(turn)
            synchronized(desk) {
                if (work === current) {
                    // A saved one never comes back as text to save: it is marked, and known by what was sent.
                    if (gone || work.session.step.value == Step.Saved) current = null else work.stay()
                }
            }
        }
    }

    override fun refresh() = soon(sync)
}
