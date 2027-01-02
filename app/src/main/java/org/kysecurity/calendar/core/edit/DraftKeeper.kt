package org.kysecurity.calendar.core.edit

import org.kysecurity.calendar.core.open.SealedRecord
import org.kysecurity.calendar.core.session.DurableMark
import org.kysecurity.calendar.core.session.Generation
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps one account's unfinished text in its [SealedRecord]. Writes and deletions carry a [Turn] from [next], taken
 * when they were asked for: whatever order they get to the disk in, the newest one decides. Each is for one [Home],
 * and nothing is written there once that sign-in's data was to go.
 *
 * [over] is set while the text on disk has ended and is still to be deleted. It holds no text and needs no key.
 */
class DraftKeeper(
    private val record: (storeId: String) -> SealedRecord,
    private val over: (storeId: String) -> DurableMark,
    private val generation: Generation,
) {
    /** Whose text it is, also while the sign-in is paused. */
    class Home internal constructor(internal val storeId: String, internal val of: Long)
    class Turn internal constructor(internal val number: Long, internal val home: Home)

    private val numbers = AtomicLong()

    /** Guards the file and [newest]. Taken before the [generation]'s lock, never inside it. */
    private val writing = Any()
    private var newest = 0L

    /** Guards [ended] and [over]. Held for one small file at most, so that [end] can wait for it on the main thread. The innermost lock. */
    private val marking = Any()

    /** The last deletion asked for: until it is done, what is on disk isn't offered any more. */
    private var ended: Turn? = null

    /** [storeId] is asked after the generation is read: a sign-out in between leaves a home nothing is written to. */
    fun home(storeId: () -> String?): Home? = generation.now.let { of -> storeId()?.let { Home(it, of) } }

    /** Whether no ending has begun since the sign-in of [home]. A pause isn't one. */
    fun stands(home: Home) = generation.now == home.of

    fun next(home: Home) = Turn(numbers.incrementAndGet(), home)

    /** False when it couldn't be kept. */
    fun write(turn: Turn, text: () -> ByteArray): Boolean = change(turn) {
        val record = record(turn.home.storeId)
        val over = over(turn.home.storeId)
        // What ended before goes first: the mark is about all that is on disk.
        if (over.read() != null) record.delete()
        val old = synchronized(marking) {
            (ended?.number ?: 0L).let { it > turn.number }.also { if (!it && over.read() != null) over.clear() }
        }
        if (!old) {
            val plain = text()
            val written = record.write(plain) { writeFile ->
                synchronized(marking) {
                    if ((ended?.number ?: 0L) > turn.number) false else { writeFile(); true }
                }
            }
            if (!written) record.delete()
        }
    }

    /**
     * The text ends at once, also for the next start of the app: only one small file is written, without a key.
     * [clear], off the main thread, takes the text off the disk. Never waits for the [generation]'s lock, which is held
     * while text is sealed.
     */
    fun end(turn: Turn) = synchronized(marking) {
        ended = turn
        val mark = over(turn.home.storeId)
        if (generation.now == turn.home.of) {
            // If the mark can't be written (e.g. disk full), unlink the draft file itself so the text ends at once.
            if (runCatching { mark.set("over") }.isFailure) runCatching { record(turn.home.storeId).dropFile() }
        }
        // A sign-out that began before this line may have deleted already; one that begins after it still will.
        if (generation.now != turn.home.of) runCatching { mark.clear() }
        Unit
    }

    fun clear(turn: Turn): Boolean = change(turn) {
        record(turn.home.storeId).delete()
        // One that stays only has the next write delete nothing.
        synchronized(marking) { if ((ended?.number ?: 0L) <= turn.number) runCatching { over(turn.home.storeId).clear() } }
    }

    /** Null when there is none, or it can't be opened. A deletion that didn't happen is made up for. */
    fun read(home: Home): ByteArray? = synchronized(writing) {
        val left = synchronized(marking) { ended }?.takeIf { it.home.storeId == home.storeId && it.number > newest }
        if (left != null || over(home.storeId).read() != null) {
            clear(left ?: next(home))
            return null
        }
        runCatching { record(home.storeId).read() }.getOrNull()
    }

    private fun change(turn: Turn, step: () -> Unit): Boolean = synchronized(writing) {
        if (turn.number <= newest) return true
        runCatching { generation.commit(turn.home.of, step) }.onSuccess { newest = turn.number }.isSuccess
    }
}
