package org.kysecurity.calendar.core.edit

import org.kysecurity.calendar.core.open.SealedRecord
import org.kysecurity.calendar.core.session.Generation
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps one account's unfinished text in its [SealedRecord]. Writes and deletions carry a [Turn] from [next], taken
 * when they were asked for, before the account is looked up: whatever order they get to the disk in, the newest one
 * decides, and nothing is written for a sign-in that ended since.
 */
class DraftKeeper(private val record: (storeId: String) -> SealedRecord, private val generation: Generation) {
    class Turn internal constructor(internal val number: Long, internal val of: Long)

    private val numbers = AtomicLong()

    /** Guards the file and [newest]. Taken before the [generation]'s lock, never inside it. */
    private val writing = Any()
    private var newest = 0L

    /** The last deletion asked for: until it is done, what is on disk isn't offered any more. */
    @Volatile
    private var ended: Turn? = null

    fun next() = Turn(numbers.incrementAndGet(), generation.now)

    /** False when it couldn't be kept. */
    fun write(storeId: String, turn: Turn, text: () -> ByteArray): Boolean = change(turn) { record(storeId).write(text()) }

    /** The text ends at once; [clear], off the main thread, takes it off the disk. */
    fun end(turn: Turn) { ended = turn }

    fun clear(storeId: String, turn: Turn): Boolean = change(turn) { record(storeId).delete() }

    /** Null when there is none, or it can't be opened. A deletion that failed before is tried again. */
    fun read(storeId: String): ByteArray? = synchronized(writing) {
        val left = ended
        if (left != null && left.number > newest) {
            clear(storeId, left)
            return null
        }
        runCatching { record(storeId).read() }.getOrNull()
    }

    private fun change(turn: Turn, step: () -> Unit): Boolean = synchronized(writing) {
        if (turn.number <= newest) return true
        runCatching { generation.commit(turn.of, step) }.onSuccess { newest = turn.number }.isSuccess
    }
}
