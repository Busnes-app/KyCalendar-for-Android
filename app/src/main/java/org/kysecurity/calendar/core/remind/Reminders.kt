package org.kysecurity.calendar.core.remind

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.kysecurity.calendar.core.session.EndedException
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.SealedFile
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.SkeletonExpander
import java.time.ZoneId

/** The phone's notifications and its one alarm. */
interface ReminderPhone {
    /** Whether what [show] is given appears. */
    val allowed: Boolean

    /** The [Slot.tag]s of the reminders on screen. */
    fun shown(): Set<String>
    fun show(slot: Slot, forMs: Long)
    fun cancel(tag: String)

    /** Replaces the alarm. [exact]: a reminder is due then, rather than only another look. */
    fun wakeAt(atMs: Long, exact: Boolean)

    /** Takes the alarm and every shown reminder away. */
    fun clear()
}

/**
 * The reminders of the signed-in account. Everything that may change them calls [tick], which works out
 * the present state from the store: what rings, what stays on screen and when to look again.
 *
 * What a tick writes or shows goes through [generation], so that nothing of it can come after the
 * sign-in it began with has ended. [ticking] is taken before the keeper's lock and never inside it:
 * a deletion, which runs under that one, calls only [clear].
 */
class Reminders(
    /** The store ID of the account that may remind, or null. */
    private val account: () -> String?,
    private val generation: Generation,
    private val file: (storeId: String) -> SealedFile,
    /** The account's offline store, or null while it doesn't open. */
    private val store: () -> LocalStore?,
    private val expander: SkeletonExpander,
    private val phone: ReminderPhone,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
) {
    private val ticking = Any()
    private val mutableChoices = MutableStateFlow<ReminderChoices?>(null)

    /** What the person has to know about their choices. */
    enum class Problem {
        /** The file can't be read at the moment. */
        UNREADABLE,

        /** The last choice wasn't saved, so the one before counts. */
        UNSAVED,
    }

    /** For the screen. Null while no account may remind, or its choices can't be read. */
    val choices: StateFlow<ReminderChoices?> = mutableChoices

    private val mutableProblem = MutableStateFlow<Problem?>(null)

    /** For the screen. */
    val problem: StateFlow<Problem?> = mutableProblem

    /** The address of the last sign-in and whose it is, until the file has it. */
    @Volatile
    private var heard: Pair<String, String>? = null

    /** Never throws: what fails is tried again at the next tick. */
    fun tick() = attempt { of, storeId ->
        val now = clock()
        val saved = try {
            stored(storeId)
        } catch (_: Exception) {
            // The file stays as it is, and so does what is on screen: it may open again soon.
            commit(of) {
                mutableChoices.value = null
                mutableProblem.value = Problem.UNREADABLE
                phone.wakeAt(now + RETRY_MS, exact = false)
            }
            return@attempt
        }
        var choices = saved.addressed(storeId)
        // The clock was set back: what comes now is new. A small correction isn't that.
        choices = choices.copy(
            rang = choices.rang.filterValues { it > now - REMEMBER_MS && it <= now + CLOCK_STEP_MS },
            passed = choices.passed.filterValues { it > now - REMEMBER_MS }.mapValues { (_, at) -> if (at > now + CLOCK_STEP_MS) now else at },
            changed = if (choices.changed > now + CLOCK_STEP_MS) now else choices.changed,
        )
        if (!choices.on) {
            commit(of) {
                keep(of, storeId, choices, saved)
                phone.clear()
            }
            return@attempt
        }
        // The look below can take long. If Android stops the app during it, this alarm starts another.
        commit(of) { phone.wakeAt(now + RETRY_MS, exact = false) }
        val store = store()
        if (store == null) {
            commit(of) { keep(of, storeId, choices, saved) }
            return@attempt
        }
        choices = choices.copy(events = choices.events.filterKeys { !gone(store, it) })
        val reminders = ReminderPlan.reminders(store, expander, choices, now, zone())
        val passed = reminders.filter { it.event !in choices.events && it.atMs <= choices.changed && now <= it.untilMs }
            .associate { it.event to maxOf(choices.changed, choices.passed[it.event] ?: 0) }
        choices = choices.copy(passed = choices.passed + passed, changed = 0)
        val plan = ReminderPlan.of(reminders, choices.rang, choices.passed, now)
        // What Android wouldn't show hasn't rung: it still may, once the person allows it.
        val ring = if (phone.allowed) plan.ring else emptyList()
        choices = choices.copy(rang = choices.rang + ring.map { it.slot.tag to it.atMs })
        commit(of) {
            keep(of, storeId, choices, saved)
            (phone.shown() - plan.keep).forEach(phone::cancel)
            ring.forEach { phone.show(it.slot, forMs = it.untilMs - now) }
            phone.wakeAt(plan.nextMs ?: (now + LOOK_AGAIN_MS), exact = plan.nextMs != null)
        }
    }

    /** The answer to the explaining screen. */
    fun answer(on: Boolean) = change { it, now ->
        it.copy(answered = true, lead = if (on) it.lead ?: ReminderChoices.DEFAULT_LEAD else null, changed = now)
    }

    /** The choice for every event without its own; null turns them off. */
    fun setLead(lead: Int?) = change { it, now -> it.copy(answered = true, lead = lead, changed = now) }

    /** Before any answer nothing rang, so this one turns the others on too. */
    fun setEvent(event: EventId, lead: Int?) = change { it, now ->
        it.copy(answered = true, events = it.events + (event to lead), passed = it.passed + (event to now), changed = if (it.answered) it.changed else now)
    }

    /** Back to what is set for every event. */
    fun followDefault(event: EventId) = change { it, now -> it.copy(events = it.events - event, passed = it.passed + (event to now)) }

    /** After a sign-in. Its account's choices stay. An address that can't be saved now is saved at a later tick. */
    fun signedInAs(storeId: String, address: String) {
        attempt { of, current -> if (current == storeId) commit(of) { heard = storeId to address } }
        tick()
    }

    /** For a deletion, once [generation] was raised: takes no lock that a tick may hold. */
    fun clear() {
        heard = null
        mutableChoices.value = null
        mutableProblem.value = null
        phone.clear()
    }

    /** What is due at this moment was passed over with the old choice, and doesn't ring for the new one. */
    private fun change(to: (ReminderChoices, now: Long) -> ReminderChoices) {
        attempt { of, storeId ->
            // One that can't be read is never replaced; the tick below says so.
            val choices = to(stored(storeId).addressed(storeId), clock())
            commit(of) {
                val written = runCatching { file(storeId).write(choices.encode()) }.isSuccess
                stillFor(of)
                if (written) mutableChoices.value = choices
                mutableProblem.value = if (written) null else Problem.UNSAVED
            }
        }
        tick()
    }

    /** Before anything shows. With no room to write it, a reminder twice is better than none. */
    private fun keep(of: Long, storeId: String, choices: ReminderChoices, saved: ReminderChoices) {
        if (choices != saved) runCatching { file(storeId).write(choices.encode()) }
        stillFor(of)
        mutableChoices.value = choices
        if (mutableProblem.value == Problem.UNREADABLE) mutableProblem.value = null
    }

    /** An ending waits for a write only so long: one that took longer finds the account's things already cleared. */
    private fun stillFor(of: Long) {
        if (generation.now != of) throw EndedException()
    }

    /** [Generation.commit], which leaves nothing on screen and no alarm when the sign-in ended during it. */
    private fun commit(of: Long, step: () -> Unit) = generation.commit(of) {
        try {
            step()
        } finally {
            if (generation.now != of) clear()
        }
    }

    /** Throws for a file that can't be read: it may hold choices, so it isn't the same as none. */
    private fun stored(storeId: String): ReminderChoices = file(storeId).read()?.let(ReminderChoices::decode) ?: ReminderChoices()

    private fun ReminderChoices.addressed(storeId: String): ReminderChoices =
        heard?.takeIf { it.first == storeId }?.let { copy(address = it.second.ifEmpty { null }) } ?: this

    /** Only what the calendar surely no longer has: one the list leaves out may come back. */
    private fun gone(store: LocalStore, event: EventId) = store.calendars().any { it.id == event.calendar } &&
        store.get(event.calendar, event.name) == null && !store.restoring(event.calendar)

    /** With nobody who may remind, nothing is on screen and no alarm is set. */
    private fun attempt(work: (of: Long, storeId: String) -> Unit) = synchronized(ticking) {
        try {
            // Read before the account it belongs to.
            val of = generation.now
            val storeId = account()
            if (storeId == null) commit(of) { clear() } else work(of, storeId)
        } catch (_: Exception) {
            // Ended meanwhile, or the store or file failed.
        }
    }

    companion object {
        const val LOOK_AGAIN_MS = 24 * 3_600_000L
        const val RETRY_MS = 15 * 60_000L
        const val CLOCK_STEP_MS = 60_000L

        /** Longer than any reminder stays of use. */
        const val REMEMBER_MS = 24 * 3_600_000L
    }
}
