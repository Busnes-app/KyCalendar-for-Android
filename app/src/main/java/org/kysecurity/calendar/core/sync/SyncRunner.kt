package org.kysecurity.calendar.core.sync

import java.util.concurrent.locks.ReentrantLock

/**
 * One background sync pass (design §5.1): pull the account's own live calendars and then its keys,
 * and verify what arrived if the phone is unlocked and those keys are complete. It never pushes:
 * what a person changes is sent while they look ([org.kysecurity.calendar.core.edit.EditSession]), and nothing uses the outbox yet.
 *
 * Passes never overlap: the scheduled job, an expedited wake and the foreground loop share one
 * runner, and a pass that finds another running skips rather than waits. Only one asked for after a change waits.
 */
class SyncRunner(
    private val api: SyncApi,
    private val engine: SyncEngine,
    private val store: LocalStore,
    /** False once the session this runner was made for has ended. */
    private val current: () -> Boolean = { true },
    /** Called before the keys are read; what it returns is called after them, with whether they are complete. */
    private val readingKeys: () -> (Boolean) -> Unit = { {} },
    /** Hears after each pass whether it got everything, but not after one that was skipped or whose session ended. */
    private val passed: (complete: Boolean) -> Unit = {},
) {
    enum class Outcome {
        /** Every calendar pulled, or another pass was already running. */
        Done,

        /** Something couldn't be reached or answered badly; try again later. */
        Retry,

        /** The session is gone; nothing to do until the person signs in again. */
        SignedOut,
    }

    private companion object {
        val ENDED = setOf(HttpSyncApi.SIGNED_OUT, "session_expired")
    }

    private val running = ReentrantLock()

    /** With [wait] a pass that is running ends first, and a whole one follows it: it then has what was there before the call. */
    fun run(wait: Boolean = false): Outcome {
        if (!current()) return Outcome.SignedOut
        if (wait) running.lock() else if (!running.tryLock()) return Outcome.Done
        try {
            val outcome = pass()
            if (outcome != Outcome.SignedOut && current()) passed(outcome == Outcome.Done)
            return outcome
        } catch (e: Exception) {
            // Ended in the middle of a pass: its writes are refused and its store may be closed.
            if (!current()) return Outcome.SignedOut
            passed(false)
            throw e
        } finally {
            running.unlock()
        }
    }

    private fun pass(): Outcome {
        val calendars = when (val list = api.calendars()) {
            is ApiResult.Ok -> list.value
            // Only an answer that says so ends the session's work: a proxy or a server fault can
            // send a plain 401 or 403, and those are tried again.
            is ApiResult.Failed -> return if (list.status == 401 && list.code in ENDED) Outcome.SignedOut else Outcome.Retry
            ApiResult.Unreachable -> return Outcome.Retry
        }
        store.putCalendars(calendars)
        // The first release shows the account's own calendars and tasks. Shared and group
        // calendars also need other people's chains, which nothing here reads yet.
        val own = calendars.filter { it.own }.map { it.id }
        var complete = true
        for (calendar in own) {
            if (!engine.pull(calendar)) complete = false
        }
        // After the objects: a key they were sealed with is then on the server already.
        val keysRead = readingKeys()
        val keys = engine.pullKeys(own)
        engine.verifyPending(keys.ready)
        keysRead(keys.complete)
        if (!keys.complete) complete = false
        return if (complete) Outcome.Done else Outcome.Retry
    }
}
