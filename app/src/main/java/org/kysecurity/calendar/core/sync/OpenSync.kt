package org.kysecurity.calendar.core.sync

import org.kysecurity.calendar.core.session.SessionKeeper

/**
 * The one open store and its [SyncRunner], for the sign-in it was opened for. A sign-in that ended
 * has raised [SessionKeeper.generation], and its runner does nothing any more: the next one, of the
 * same account too, gets its own.
 */
class OpenSync(private val keeper: SessionKeeper, private val open: (storeId: String, generation: Long) -> Opened?) {
    class Opened(val runner: SyncRunner, val close: () -> Unit)

    private class Current(val storeId: String, val generation: Long, val opened: Opened)

    /** Guards [current]: a wipe and a new store never overlap. */
    private val lock = Any()
    private var current: Current? = null

    /** The runner for the signed-in account. Null without one, or while its store can't be opened: the next call tries again. */
    fun runner(): SyncRunner? {
        keeper.load()
        return synchronized(lock) {
            val generation = keeper.generation.now
            // Read inside the lock: a wipe marks the session as ending before it takes the lock.
            val session = keeper.current() ?: return null
            current?.takeIf { it.storeId == session.storeId && it.generation == generation }?.let { return it.opened.runner }
            close()
            open(session.storeId, generation)?.also { current = Current(session.storeId, generation, it) }?.runner
        }
    }

    /** Runs [work] with no store open, and none can be opened meanwhile. */
    fun <T> whileClosed(work: () -> T): T = synchronized(lock) {
        close()
        work()
    }

    /** A pass still running on it ends as [SyncRunner.Outcome.SignedOut], as its sign-in has ended. */
    private fun close() {
        current?.opened?.close()
        current = null
    }
}
