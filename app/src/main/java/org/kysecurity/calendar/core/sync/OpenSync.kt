package org.kysecurity.calendar.core.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.kysecurity.calendar.core.session.SessionKeeper

/**
 * The one open store and its [SyncRunner], for the sign-in it was opened for. A sign-in that ended
 * has raised [SessionKeeper.generation], and its runner does nothing any more: the next one, of the
 * same account too, gets its own.
 */
class OpenSync(
    private val keeper: SessionKeeper,
    /** Milliseconds, counted while asleep too. */
    private val clock: () -> Long,
    /** False while a failure proves nothing about a saved store, as on a locked phone. */
    private val telling: () -> Boolean = { true },
    private val open: (storeId: String, generation: Long) -> Opened?,
) {
    class Opened(val runner: SyncRunner, val store: LocalStore, val close: () -> Unit)

    private class Current(val storeId: String, val generation: Long, val opened: Opened)

    /** Guards [current]: a wipe and a new store never overlap. */
    private val lock = Any()
    private var current: Current? = null

    /** When the store first failed to open, with nothing but failures since. */
    private var failedSince: Long? = null
    private val mutableUnopenable = MutableStateFlow(false)

    /** The signed-in account's store keeps failing to open. Never after one failure, which may pass. */
    val unopenable: StateFlow<Boolean> = mutableUnopenable

    /** The runner for the signed-in account. Null without one, or while its store can't be opened: the next call tries again. */
    fun runner(): SyncRunner? = opened()?.runner

    /** Its store, on the same terms. Writes to it, and reads once it is closed, throw after the sign-in ended. */
    fun store(): LocalStore? = opened()?.store

    private fun opened(): Opened? {
        keeper.load()
        return synchronized(lock) {
            val generation = keeper.generation.now
            // Read inside the lock: a wipe marks the session as ending before it takes the lock.
            val session = keeper.current() ?: run { opens(); return null }
            current?.takeIf { it.storeId == session.storeId && it.generation == generation }?.let { return it.opened }
            close()
            val opened = open(session.storeId, generation)
            if (opened == null) {
                fails()
                return null
            }
            opens()
            current = Current(session.storeId, generation, opened)
            opened
        }
    }

    private fun opens() {
        failedSince = null
        mutableUnopenable.value = false
    }

    private fun fails() {
        if (!telling()) return
        val since = failedSince ?: clock().also { failedSince = it }
        if (clock() - since >= UNOPENABLE_AFTER_MS) mutableUnopenable.value = true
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

    companion object {
        /** Under the foreground loop's interval, so that its second try in a row can say so. */
        const val UNOPENABLE_AFTER_MS = 30_000L
    }
}
