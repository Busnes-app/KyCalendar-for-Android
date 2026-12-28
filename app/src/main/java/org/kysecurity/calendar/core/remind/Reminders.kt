package org.kysecurity.calendar.core.remind

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.SealedFile
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.SkeletonExpander
import java.time.ZoneId

/** The phone's notifications and its one alarm. */
interface ReminderPhone {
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

    /** For the screen. Null while no account may remind. */
    val choices: StateFlow<ReminderChoices?> = mutableChoices

    /** Never throws: what fails is tried again at the next tick. */
    fun tick() = attempt { of, storeId ->
        val now = clock()
        val saved = read(storeId)
        var choices = saved
        // The clock was set back: what comes now is new. A small correction isn't that.
        if (choices.handled > now + CLOCK_STEP_MS) choices = choices.copy(handled = now)
        val store = if (choices.on) store() else null
        if (choices.on && store == null) {
            generation.commit(of) {
                mutableChoices.value = choices
                phone.wakeAt(now + RETRY_MS, exact = false)
            }
            return@attempt
        }
        if (store == null) {
            generation.commit(of) {
                mutableChoices.value = choices
                phone.clear()
            }
            return@attempt
        }
        choices = choices.copy(events = choices.events.filterKeys { !gone(store, it) })
        val plan = ReminderPlan.of(ReminderPlan.reminders(store, expander, choices, now, zone()), choices.handled, now)
        plan.ring.maxOfOrNull { it.atMs }?.let { choices = choices.copy(handled = it) }
        generation.commit(of) {
            // Before anything shows. With no room to write it, a reminder twice is better than none.
            runCatching { if (choices != saved) file(storeId).write(choices.encode()) }
            mutableChoices.value = choices
            (phone.shown() - plan.keep).forEach(phone::cancel)
            plan.ring.forEach { phone.show(it.slot, forMs = it.untilMs - now) }
            phone.wakeAt(plan.nextMs ?: (now + LOOK_AGAIN_MS), exact = plan.nextMs != null)
        }
    }

    /** The answer to the explaining screen. */
    fun answer(on: Boolean) = change { it.copy(answered = true, lead = if (on) it.lead ?: ReminderChoices.DEFAULT_LEAD else null) }

    /** The choice for every event without its own; null turns them off. */
    fun setLead(lead: Int?) = change { it.copy(answered = true, lead = lead) }

    fun setEvent(event: EventId, lead: Int?) = change { it.copy(answered = true, events = it.events + (event to lead)) }

    /** Back to what is set for every event. */
    fun followDefault(event: EventId) = change { it.copy(events = it.events - event) }

    /** After a sign-in. Its account's choices stay. */
    fun signedInAs(storeId: String, address: String) = attempt { of, current ->
        if (current == storeId) write(of, storeId, read(storeId).copy(address = address.ifEmpty { null }))
    }

    /** For a deletion, once [generation] was raised: takes no lock that a tick may hold. */
    fun clear() {
        mutableChoices.value = null
        phone.clear()
    }

    /** What is due at this moment was passed over with the old choice, and doesn't ring for the new one. */
    private fun change(to: (ReminderChoices) -> ReminderChoices) {
        attempt { of, storeId -> write(of, storeId, to(read(storeId)).copy(handled = clock())) }
        tick()
    }

    private fun write(of: Long, storeId: String, choices: ReminderChoices) = generation.commit(of) {
        file(storeId).write(choices.encode())
        mutableChoices.value = choices
    }

    /** A file that can't be read is as good as none: the person is asked again. */
    private fun read(storeId: String): ReminderChoices =
        runCatching { file(storeId).read()?.let(ReminderChoices::decode) }.getOrNull() ?: ReminderChoices()

    /** Only what the calendar surely no longer has: one the list leaves out may come back. */
    private fun gone(store: LocalStore, event: EventId) = store.calendars().any { it.id == event.calendar } &&
        store.get(event.calendar, event.name) == null && !store.restoring(event.calendar)

    /** With nobody who may remind, nothing is on screen and no alarm is set. */
    private fun attempt(work: (of: Long, storeId: String) -> Unit) = synchronized(ticking) {
        try {
            // Read before the account it belongs to.
            val of = generation.now
            val storeId = account()
            if (storeId == null) generation.commit(of) { clear() } else work(of, storeId)
        } catch (_: Exception) {
            // Ended meanwhile, or the store or file failed.
        }
    }

    companion object {
        const val LOOK_AGAIN_MS = 24 * 3_600_000L
        const val RETRY_MS = 15 * 60_000L
        const val CLOCK_STEP_MS = 60_000L
    }
}
