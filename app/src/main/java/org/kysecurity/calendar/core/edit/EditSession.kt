package org.kysecurity.calendar.core.edit

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.Written
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EditScope
import java.util.concurrent.atomic.AtomicBoolean

/** What the person wants done to one entry. */
sealed interface Edit {
    /** The entry's fields as the Go core takes them. [scope] is null for a new entry and for a task. */
    data class Write(val fields: String, val scope: EditScope? = null, val recurrenceId: String = "") : Edit

    /** One date of a repeating event. */
    data class DropOccurrence(val recurrenceId: String) : Edit

    data object Delete : Edit
}

/** The request to send and the sealed bytes in it. */
class SealedWrite(val body: ByteArray, val sealed: ByteArray)

/**
 * Applies an [Edit] and seals the result for the server (the Go core). [current] is the entry as the
 * server has it now, null for a new one named [name]. Null when nothing of the entry is left, so
 * that it is to be deleted. Throws when it can't.
 */
fun interface Sealer {
    fun seal(edit: Edit, calendar: String, name: String, current: ServerObject?): SealedWrite?
}

/** Where one edit stands. The person's text stays in the editor until [Saved]. */
sealed interface Step {
    data class Editing(val problem: Problem? = null) : Step
    data object Working : Step

    /** Another version is there; nothing was overwritten. */
    data class Conflict(val theirs: ServerObject) : Step
    data object Deleted : Step

    /** A new entry that isn't there, and nothing says whether it ever was. */
    data object CannotTell : Step

    /** No clear answer yet. Only [EditSession.check] goes on from here. */
    data object Unknown : Step
    data object Saved : Step
}

/** Why it isn't saved. In each case the server has nothing of it. */
enum class Problem { OFFLINE, NOT_SAVED, KEYS_CHANGED, CALENDAR_GONE, READ_ONLY, GUESTS, TOO_BIG, TOO_MANY, SESSION, REFUSED, NOT_SEALED, NOT_KEPT }

/** Why nothing in this calendar can be changed here; null when it can. */
fun ServerCalendar?.editLock(): EditLock? = when {
    this == null || archived -> EditLock.GONE
    !own -> EditLock.SHARED
    subscribed -> EditLock.SUBSCRIBED
    else -> null
}

/**
 * Brings what is stored here up to a write that worked, without asking the server again. [before] is called right
 * before a request, and what it returns only when the write turned out to have worked: the attempt, the version it
 * was made from, and the one it made ([Outcome.Done.version]). Neither may throw.
 */
fun interface LocalCopy {
    fun before(name: String): (Attempt, ServerObject?, Written?) -> Unit
}

/**
 * One entry being edited, from opening it until it is saved or left. Its calls block, so they run off the
 * main thread, and only one runs at a time: another one meanwhile does nothing. Nothing is sent
 * without the person asking for it, and an entry read here is sealed over only in the version they saw.
 */
class EditSession(
    private val api: SyncApi,
    private val sealer: Sealer,
    private val calendar: String,
    /** The entry as it was opened; null for a new one. */
    @Volatile private var base: ServerObject?,
    private val syncToken: () -> String?,
    private val newName: () -> String,
    /** The name a new entry already had, when this goes on from [kept]. */
    name: String? = null,
    private val copy: LocalCopy = LocalCopy { { _, _, _ -> } },
) {
    data class Sent(val edit: Edit, val attempt: Attempt)

    /** What another session of the same edit needs. */
    class Kept(val name: String, val base: ServerObject?, val sent: Sent?)

    private val saver = EntrySaver(api)
    private val busy = AtomicBoolean()
    private val steps = MutableStateFlow<Step>(Step.Editing())
    val step: StateFlow<Step> = steps
    @Volatile
    private var name = base?.name ?: name ?: newName()

    /**
     * Called with [kept] as it is about to be sent. False when it couldn't be kept: then nothing is sent, for a lost
     * answer could not be told from none after the app ended.
     */
    @Volatile
    var keep: () -> Boolean = { true }

    /** The last try, until its outcome is clear, or while it can be sent again as it is. One that worked stays: text kept late is known by it. */
    @Volatile
    private var sent: Sent? = null

    fun kept() = Kept(name, base, sent)

    /** Goes on from a try whose answer isn't known. [check] says what became of it. */
    fun resume(edit: Edit, attempt: Attempt) = once({ it is Step.Editing }) {
        sent = Sent(edit, attempt.unanswered())
        Step.Unknown
    }

    /** Saves or deletes. After an unclear outcome it does nothing: that is looked up first. */
    fun save(edit: Edit) = once({ it is Step.Editing }) { run(edit) }

    /** Asks the server again what became of the last try. Sends nothing. */
    fun check() = once({ it == Step.Unknown }) { sent?.let { settle(it, saver::look) } ?: Step.Editing() }

    /** Puts [edit] over the version of the conflict, and only over that one. */
    fun saveOver(edit: Edit) = once({ it is Step.Conflict }) { step ->
        base = (step as Step.Conflict).theirs
        sent = null
        run(edit)
    }

    /** Saves the text as an entry of its own, beside whatever became of the first one. */
    fun saveAsNew(edit: Edit.Write) = once({ it == Step.Deleted || it == Step.CannotTell }) {
        base = null
        sent = null
        name = newName()
        run(edit)
    }

    private fun once(from: (Step) -> Boolean, work: (Step) -> Step) {
        if (!busy.compareAndSet(false, true)) return
        try {
            val step = steps.value
            if (!from(step)) return
            steps.value = Step.Working
            steps.value = work(step)
        } finally {
            busy.set(false)
        }
    }

    private fun run(edit: Edit): Step {
        // The same text again is the same try again: a first one still on its way can't make two of it.
        sent?.takeIf { it.edit == edit }?.let { return send(Sent(edit, it.attempt.unanswered())) }
        sent = null
        // From before the entry is read, so that the feed tells everything that happens after.
        val token = syncToken()
        val opened = base
        // Asked for a new entry too: without a connection it is clear that nothing was sent.
        val current = when (val there = api.getObject(calendar, name)) {
            is ApiResult.Ok -> there.value.also { if (it.etag != opened?.etag) return Step.Conflict(it) }
            is ApiResult.Unreachable -> return Step.Editing(Problem.OFFLINE)
            is ApiResult.Failed -> if (opened == null && there.status == 404) null else return unread(there, opened, edit, token)
        }
        val write = if (edit == Edit.Delete) {
            null
        } else {
            runCatching { sealer.seal(edit, calendar, name, current) }.getOrElse { return Step.Editing(Problem.NOT_SEALED) }
        }
        if (write == null && current == null) return Step.Editing(Problem.NOT_SEALED)
        return send(Sent(edit, Attempt(calendar, name, current?.etag, current?.partsVersion, write?.body, write?.sealed, token)))
    }

    /** The entry couldn't be read before a save. Nothing was sent. */
    private fun unread(no: ApiResult.Failed, opened: ServerObject?, edit: Edit, token: String?): Step {
        if (opened == null || no.status != 404) return Step.Editing(if (no.status in 400..499) refusal(no.status, no.code) else Problem.NOT_SAVED)
        // The saver tells an entry that is gone from a calendar that is. These bytes were never sent.
        val probe = if (edit is Edit.Write) Attempt(calendar, name, opened.etag, opened.partsVersion, NONE, NONE, token) else Attempt(calendar, name, opened.etag, opened.partsVersion, null, null, token)
        return when (val outcome = saver.look(probe)) {
            Outcome.Unknown, Outcome.NotSaved -> Step.Editing(Problem.NOT_SAVED)
            else -> settle(Sent(edit, probe)) { outcome }
        }
    }

    private fun send(next: Sent): Step {
        val before = sent
        sent = next
        if (!keep()) {
            sent = before
            return Step.Editing(Problem.NOT_KEPT)
        }
        return settle(next, saver::send)
    }

    private fun settle(from: Sent, ask: (Attempt) -> Outcome): Step {
        val worked = copy.before(from.attempt.name)
        val outcome = ask(from.attempt)
        sent = from.takeIf { outcome == Outcome.Unknown || outcome == Outcome.NotSaved || outcome is Outcome.Done }
        return when (outcome) {
            is Outcome.Done -> {
                worked(from.attempt, base, outcome.version)
                Step.Saved
            }
            Outcome.NotSaved -> Step.Editing(Problem.NOT_SAVED)
            Outcome.Unknown -> Step.Unknown
            Outcome.CannotTell -> Step.CannotTell
            Outcome.DeletedElsewhere -> {
                worked(from.attempt, base, null)
                Step.Deleted
            }
            Outcome.CalendarGone -> Step.Editing(Problem.CALENDAR_GONE)
            Outcome.KeysChanged -> Step.Editing(Problem.KEYS_CHANGED)
            is Outcome.Conflict -> Step.Conflict(outcome.theirs)
            is Outcome.Refused -> {
                if (outcome.code == "uid_conflict" && base == null) {
                    name = newName()
                    Step.Editing(Problem.NOT_SAVED)
                } else {
                    Step.Editing(refusal(outcome.status, outcome.code))
                }
            }
        }
    }

    private fun refusal(status: Int, code: String?): Problem = when {
        status == 401 || code == "device_revoked" || code == "verified_device_required" || code in WRITER_GONE -> Problem.SESSION
        status == 403 -> Problem.READ_ONLY
        code == "event_has_guests" || code == "meetings_off" -> Problem.GUESTS
        status == 413 -> Problem.TOO_BIG
        status == 429 -> Problem.TOO_MANY
        status == 0 -> Problem.NOT_SEALED // it has no proof, so it never left the phone
        else -> Problem.REFUSED
    }

    private companion object {
        val NONE = ByteArray(0)

        /** This sign-in's writer key can't be used any more, or never could. A new sign-in brings a new one. */
        val WRITER_GONE = setOf("phone_writer_inactive", "phone_writer_late", "phone_writer_taken", "bad_writer_proof")
    }
}
