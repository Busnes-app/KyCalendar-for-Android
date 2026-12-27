package org.kysecurity.calendar.core.session

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** The work was started for a session that has been ended since. */
class EndedException : IllegalStateException("the session this work belongs to has ended")

/**
 * One number shared by everything that works for the signed-in account. Ending the session raises
 * it, and from then on nothing started before can write: [commit] checks the number and writes
 * under one lock, and [raise] returns once a write already under way is over. One that takes longer
 * is still there for [settled]: what it was started for hasn't ended until it is over.
 */
class Generation(private val waitMs: Long = 5_000) {
    private val lock = ReentrantLock()

    @Volatile
    var now = 0L
        private set

    /** Waits [waitMs] at most: a write that hangs must not hold up a deletion. */
    fun raise() {
        synchronized(this) { now++ }
        if (lock.tryLock(waitMs, TimeUnit.MILLISECONDS)) lock.unlock()
    }

    /** After [raise]: whether no write from before it is still under way, so that none can come after a deletion. */
    fun settled(): Boolean = lock.tryLock(SETTLED_MS, TimeUnit.MILLISECONDS).also { if (it) lock.unlock() }

    fun <T> commit(of: Long, write: () -> T): T {
        lock.lock()
        try {
            if (now != of) throw EndedException()
            return write()
        } finally {
            lock.unlock()
        }
    }

    private companion object {
        /** For a write that is only being refused. */
        const val SETTLED_MS = 100L
    }
}
