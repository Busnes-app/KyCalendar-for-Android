package org.kysecurity.calendar.core.sync

import org.kysecurity.calendar.core.session.EndedException
import org.kysecurity.calendar.core.session.Generation

/**
 * [store] for work that began at [mine]: once [generation] has moved on, every write throws
 * [EndedException]. Read [mine] before the session it belongs to. Reads pass through, with the mark
 * they leave when a row doesn't open: it holds nothing of the server's and goes with the store.
 */
class GenerationStore(private val store: LocalStore, private val generation: Generation, private val mine: Long) : LocalStore by store {

    val current: Boolean get() = generation.now == mine

    private fun <T> commit(write: () -> T): T = generation.commit(mine, write)

    /** Runs [say] unless the session has ended: what this work found out says nothing about the next one. */
    fun whileCurrent(say: () -> Unit) {
        try {
            commit(say)
        } catch (_: EndedException) {
        }
    }

    override fun putCalendars(calendars: List<ServerCalendar>) = commit { store.putCalendars(calendars) }
    override fun putWraps(wraps: List<CalendarWrap>) = commit { store.putWraps(wraps) }
    override fun appendChain(kind: ChainKind, calendar: String?, records: List<ChainRecord>) = commit { store.appendChain(kind, calendar, records) }
    override fun setSyncToken(calendar: String, token: String) = commit { store.setSyncToken(calendar, token) }
    override fun setNewestKey(calendar: String, version: Long) = commit { store.setNewestKey(calendar, version) }
    override fun startOver(calendar: String, token: String) = commit { store.startOver(calendar, token) }
    override fun markCurrent(calendar: String, name: String) = commit { store.markCurrent(calendar, name) }
    override fun markUnlisted(calendar: String, names: Set<String>) = commit { store.markUnlisted(calendar, names) }
    override fun restored(calendar: String) = commit { store.restored(calendar) }
    override fun putServed(obj: ServerObject) = commit { store.putServed(obj) }
    override fun delete(calendar: String, name: String) = commit { store.delete(calendar, name) }
    override fun replace(calendar: String, name: String, was: String?, now: ServerObject?) = commit { store.replace(calendar, name, was, now) }
    override fun markVerified(calendar: String, name: String, etag: String) = commit { store.markVerified(calendar, name, etag) }
    override fun quarantine(obj: ServerObject) = commit { store.quarantine(obj) }
    override fun enqueue(calendar: String, name: String, kind: OutboxOp.Kind, ifMatch: String?, body: ByteArray?) =
        commit { store.enqueue(calendar, name, kind, ifMatch, body) }
    override fun replaceOp(op: OutboxOp) = commit { store.replaceOp(op) }
    override fun dropOp(seq: Long) = commit { store.dropOp(seq) }
}
