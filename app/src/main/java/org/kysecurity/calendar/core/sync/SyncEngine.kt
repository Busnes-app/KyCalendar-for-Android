package org.kysecurity.calendar.core.sync

/**
 * The offline sync loop (Calendar Android design §5.1, work item A-4).
 *
 * - **Keys** ([pullKeys]) are read like rows, locked or not, and stored as served.
 * - **Pull** works whether or not the phone is locked: it only reads, storing rows exactly as
 *   served and unverified. The sync token moves only once every change on a page is applied. A
 *   `410 sync_token_expired` drops the calendar's rows and token and starts again. The feed only
 *   reaches back so far, so a start without a token, or with a damaged row, reads the server's list
 *   of objects first ([restore]).
 * - **Verify** runs only while unlocked, and only on calendars whose keys were all read after their
 *   rows ([pullKeys]). A row that fails with its keys present goes to quarantine and is never shown
 *   or sent back. A row whose key version isn't here ([Verdict.KeyMissing]) stays unverified and
 *   hidden, and every later pass checks it again.
 * - **Push** runs only while unlocked (every write needs the device proof): the outbox replays in
 *   order with `If-Match`. A `412` rebases the change on the server's copy once that copy verifies
 *   (a quarantined or unverifiable copy stops the push and keeps the edit); a
 *   `409 reset_in_progress` holds the whole outbox, in order, until the reset resolves (§4.4).
 * - **Edits** are refused while locked, so nothing is queued that the phone could not sign.
 */
class SyncEngine(
    private val api: SyncApi,
    private val store: LocalStore,
    private val verifier: Verifier,
    private val merger: Merger,
    private val lock: LockState,
) {
    /** Why a push stopped before the outbox was empty, or [Done]. */
    enum class PushOutcome { Done, Locked, Held, Unreachable, Failed }

    /**
     * Pulls what opening the account and [calendars] needs: the account's signed chains, the
     * calendars' chains and the wrapped calendar keys. Only ciphertext and signed records; nothing
     * is checked or opened here. One read failing doesn't stop the others.
     */
    fun pullKeys(calendars: List<String>): KeyPull {
        var account = true
        val missing = mutableSetOf<String>()
        for (kind in ChainKind.entries) {
            for (calendar in if (kind.perCalendar) calendars else listOf(null)) {
                if (pullChain(kind, calendar)) continue
                if (calendar == null) account = false else missing += calendar
            }
        }
        when (val wraps = api.wraps()) {
            is ApiResult.Ok -> store.putWraps(wraps.value)
            else -> account = false
        }
        return KeyPull(account && missing.isEmpty(), if (account) calendars.toSet() - missing else emptySet())
    }

    /** [ready]: the calendars whose rows can be judged now, because every key read they need succeeded. */
    class KeyPull(val complete: Boolean, val ready: Set<String>)

    /** Appends what the server has beyond the stored head, page by page. */
    private fun pullChain(kind: ChainKind, calendar: String?): Boolean {
        while (true) {
            val head = store.chainHead(kind, calendar)
            val page = (api.chain(kind, calendar, head) as? ApiResult.Ok ?: return false).value
            // The Go core refuses a longer chain, so a server can't make this one grow for ever.
            if (head + page.size > MAX_CHAIN) return false
            store.appendChain(kind, calendar, page)
            if (page.size < SyncApi.CHAIN_PAGE) return true
        }
    }

    /**
     * Pulls every page of [calendar]'s change feed. False when the server can't be reached, or
     * promises more changes behind a token it already gave: following that would never end.
     */
    fun pull(calendar: String): Boolean {
        var restarted = false
        if ((store.syncToken(calendar) == null || store.damaged(calendar)) && !restore(calendar)) return false
        val seen = mutableSetOf(store.syncToken(calendar))
        while (true) {
            when (val page = api.changes(calendar, store.syncToken(calendar))) {
                is ApiResult.Ok -> {
                    for (change in page.value.changes) {
                        if (change.deleted) {
                            store.delete(calendar, change.name)
                            continue
                        }
                        // A failure stops the pull before the token moves, so the feed delivers this
                        // change again next time.
                        if (!fetch(calendar, change.name)) return false
                    }
                    store.setSyncToken(calendar, page.value.syncToken)
                    if (!page.value.hasMore) return true
                    if (!seen.add(page.value.syncToken)) return false
                }
                is ApiResult.Failed -> {
                    if (page.status == 410 && !restarted) {
                        // The feed can't continue from our token: start it again from nothing.
                        store.clearCalendar(calendar)
                        if (!restore(calendar)) return false
                        seen.clear()
                        restarted = true
                        continue
                    }
                    return false
                }
                ApiResult.Unreachable -> return false
            }
        }
    }

    /** Stores one object as served, or deletes one that is gone. False when it couldn't be read. */
    private fun fetch(calendar: String, name: String): Boolean {
        when (val obj = api.getObject(calendar, name)) {
            is ApiResult.Ok -> if (!store.isQuarantined(calendar, obj.value.name, obj.value.etag)) store.putServed(obj.value)
            is ApiResult.Failed -> if (obj.status == 404) store.delete(calendar, name) else return false
            ApiResult.Unreachable -> return false
        }
        return true
    }

    /**
     * Makes the stored rows the ones the server lists: fetches those that are missing or damaged and
     * deletes the rest, once every read has worked. Good rows stay as they are; the feed, read next,
     * brings what changed. Cut short, it goes on where it stopped at the next pass. No damaged row is
     * left afterwards, so it runs once.
     *
     * ponytail: a new phone reads recently changed objects twice, here and from the feed. Skip the
     * names in the feed's first walk if the first sync proves slow.
     */
    private fun restore(calendar: String): Boolean {
        val names = mutableSetOf<String>()
        var after: String? = null
        while (true) {
            val page = (api.names(calendar, after) as? ApiResult.Ok ?: return false).value
            // A name given twice, or more promised behind an empty page, would never end.
            if (!page.names.all(names::add)) return false
            if (!page.hasMore) break
            after = page.names.lastOrNull() ?: return false
        }
        for (name in names) {
            if (store.get(calendar, name) != null) continue
            if (!fetch(calendar, name)) return false
            // The server's version is quarantined: the damaged row has nothing to be replaced with.
            if (store.get(calendar, name) == null) store.delete(calendar, name)
        }
        store.retain(calendar, names)
        return true
    }

    /**
     * Verifies the stored rows of [calendars] while unlocked; returns how many were quarantined.
     * Only for [KeyPull.ready] calendars, read after the rows: quarantine is for good. A row without
     * a UID was stored by the first store version and lacks what opening needs, so it can't be judged
     * either: it waits, hidden, until the feed delivers it again.
     */
    fun verifyPending(calendars: Set<String>): Int {
        if (!lock.unlocked()) return 0
        var quarantined = 0
        for (obj in store.unverified()) {
            if (obj.calendar !in calendars || obj.uid.isEmpty()) continue
            when (verifier.verify(obj)) {
                Verdict.Good -> store.markVerified(obj.calendar, obj.name, obj.etag)
                Verdict.Bad -> {
                    store.quarantine(obj)
                    quarantined++
                }
                Verdict.KeyMissing -> Unit
            }
        }
        return quarantined
    }

    /** Queues a write made against [ifMatch]. Refused while locked: it could never be signed. */
    fun edit(calendar: String, name: String, kind: OutboxOp.Kind, ifMatch: String?, body: ByteArray?): Boolean {
        if (!lock.unlocked()) return false
        require((kind == OutboxOp.Kind.PUT) == (body != null)) { "a PUT carries a body; a DELETE doesn't" }
        store.enqueue(calendar, name, kind, ifMatch, body)
        return true
    }

    /**
     * Replays the outbox strictly in order, always from its head, until it is empty or something
     * stops it. A rebased op is retried in place before anything behind it; an op that keeps
     * conflicting stops the push ([PushOutcome.Failed]) rather than loop.
     */
    fun push(): PushOutcome {
        var rebases = 0
        var head: Long? = null
        while (true) {
            if (!lock.unlocked()) return PushOutcome.Locked
            val op = store.outbox().firstOrNull() ?: return PushOutcome.Done
            if (op.seq != head) {
                head = op.seq
                rebases = 0
            }
            val result: ApiResult<*> = when (op.kind) {
                OutboxOp.Kind.PUT -> api.putObject(op.calendar, op.name, op.ifMatch, op.body!!)
                OutboxOp.Kind.DELETE -> api.deleteObject(op.calendar, op.name, op.ifMatch)
            }
            when (result) {
                is ApiResult.Ok -> {
                    store.dropOp(op.seq)
                    if (op.kind == OutboxOp.Kind.DELETE) store.delete(op.calendar, op.name) else refresh(op.calendar, op.name)
                }
                is ApiResult.Failed -> when {
                    result.status == 409 && result.code == RESET_IN_PROGRESS -> return PushOutcome.Held
                    result.status == 412 -> {
                        if (++rebases > MAX_REBASES) return PushOutcome.Failed
                        when (rebase(op)) {
                            Rebase.Done -> Unit
                            Rebase.Unreachable -> return PushOutcome.Unreachable
                            // The server's copy failed verification: nothing is merged onto it and
                            // the queued edit stays as it was.
                            Rebase.Rejected -> return PushOutcome.Failed
                        }
                    }
                    result.status == 404 && op.kind == OutboxOp.Kind.DELETE -> {
                        store.delete(op.calendar, op.name)
                        store.dropOp(op.seq)
                    }
                    else -> return PushOutcome.Failed
                }
                ApiResult.Unreachable -> return PushOutcome.Unreachable
            }
        }
    }

    /**
     * Stores a just-written object as served: the write itself answers with its new version only.
     * If this read fails, the change feed delivers the object at the next pull.
     */
    private fun refresh(calendar: String, name: String) {
        val obj = (api.getObject(calendar, name) as? ApiResult.Ok ?: return).value
        if (!store.isQuarantined(calendar, obj.name, obj.etag)) store.putServed(obj)
    }

    private enum class Rebase { Done, Unreachable, Rejected }

    /**
     * After a `412`: fetch the server's copy and re-apply the change on top of it, keeping the op's
     * place in the queue. A change that no longer applies is dropped. The server's copy is checked
     * first, like any served row: a quarantined or unverifiable version is never merged onto or
     * written against ([Rebase.Rejected]), and the queued op is left untouched.
     */
    private fun rebase(op: OutboxOp): Rebase {
        when (val server = api.getObject(op.calendar, op.name)) {
            is ApiResult.Ok -> {
                if (store.isQuarantined(op.calendar, server.value.name, server.value.etag)) return Rebase.Rejected
                if (verifier.verify(server.value) != Verdict.Good) {
                    // It may need a key newer than the stored ones: only a full read makes this final.
                    if (op.calendar !in pullKeys(listOf(op.calendar)).ready) return Rebase.Unreachable
                    when (verifier.verify(server.value)) {
                        Verdict.Good -> Unit
                        Verdict.Bad -> {
                            store.quarantine(server.value)
                            return Rebase.Rejected
                        }
                        // The key isn't published yet: the edit waits, as when a read fails.
                        Verdict.KeyMissing -> return Rebase.Unreachable
                    }
                }
                store.putServed(server.value)
                store.markVerified(server.value.calendar, server.value.name, server.value.etag)
                val body = if (op.kind == OutboxOp.Kind.PUT) merger.rebase(op, server.value) else null
                if (op.kind == OutboxOp.Kind.PUT && body == null) {
                    store.dropOp(op.seq)
                } else {
                    store.replaceOp(op.copy(ifMatch = server.value.etag, body = body))
                }
                return Rebase.Done
            }
            is ApiResult.Failed -> {
                if (server.status == 404) {
                    // Deleted on the server: a delete is done; an edit is re-created from scratch.
                    if (op.kind == OutboxOp.Kind.DELETE) store.dropOp(op.seq) else store.replaceOp(op.copy(ifMatch = null))
                    return Rebase.Done
                }
                return Rebase.Unreachable
            }
            ApiResult.Unreachable -> return Rebase.Unreachable
        }
    }

    companion object {
        /** The code the server uses while an identity reset freezes this account's writes (§4.4). */
        const val RESET_IN_PROGRESS = "reset_in_progress"

        /** The most records the Go core accepts in one chain. */
        const val MAX_CHAIN = 1024

        /** Conflicts in a row on one op before a push gives up on it for now. */
        const val MAX_REBASES = 3
    }
}
