package org.kysecurity.calendar.core.sync

/**
 * The offline sync loop (Calendar Android design §5.1, work item A-4).
 *
 * - **Keys** ([pullKeys]) are read like rows, locked or not, and stored as served.
 * - **Pull** works whether or not the phone is locked: it only reads, storing rows exactly as
 *   served and unverified. The sync token moves only once every change on a page is applied. A
 *   `410 sync_token_expired` starts again. The feed only reaches back so far, so a start without a
 *   usable token reads every object the server lists ([startOver], [restore]). The stored rows stay
 *   meanwhile; what the server no longer has goes only once the feed was read to its end as well.
 * - **Verify** runs only while unlocked, and only on calendars whose keys were all read after their
 *   rows ([pullKeys]). A row that fails with its keys present goes to quarantine and is never shown
 *   or sent back. A row whose key version isn't here ([Verdict.KeyMissing]) stays unverified and
 *   hidden, and every later pass checks it again.
 * - **Push** runs only while unlocked (every write needs a proof signed by the phone): the outbox replays in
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
    private val late: LateParts,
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
     * Pulls every page of [calendar]'s change feed. False when the server can't be reached, or keeps
     * promising more changes: behind a token it already gave, or for [MAX_PAGES] pages.
     */
    fun pull(calendar: String): Boolean {
        // What is new after this whole reading was added when this key was known to be there. What this reading
        // brings may be from before the key, so it is still compared with the one known at the last reading, and
        // a stored row isn't compared again: it would only be compared with itself.
        val newest = store.wraps(calendar).filter { !it.former }.maxOfOrNull { it.version } ?: 0
        if (store.syncToken(calendar) == null && !startOver(calendar)) return false
        if (!restore(calendar)) return false
        var restarted = false
        val seen = mutableSetOf(store.syncToken(calendar))
        repeat(MAX_PAGES) {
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
                    if (!page.value.hasMore) {
                        // Only now: an object the list missed, as it changed meanwhile, came with the feed.
                        store.readToEnd(calendar, page.value.syncToken, newest)
                        return true
                    }
                    store.setSyncToken(calendar, page.value.syncToken)
                    if (!seen.add(page.value.syncToken)) return false
                }
                is ApiResult.Failed -> {
                    // The feed can't continue from our token.
                    if (page.status != 410 || restarted) return false
                    if (!startOver(calendar) || !restore(calendar)) return false
                    seen.clear()
                    restarted = true
                }
                ApiResult.Unreachable -> return false
            }
        }
        return false
    }

    /**
     * Finds the feed's newest token, applying nothing, and marks every stored row for [restore] to
     * read again. The feed goes on from that token afterwards, so a change made meanwhile isn't
     * missed. Until the token is known, nothing stored changes.
     */
    private fun startOver(calendar: String): Boolean {
        val seen = mutableSetOf<String>()
        var token: String? = null
        repeat(MAX_PAGES) {
            val page = (api.changes(calendar, token) as? ApiResult.Ok ?: return false).value
            if (!page.hasMore) {
                store.startOver(calendar, page.syncToken)
                return true
            }
            if (!seen.add(page.syncToken)) return false
            token = page.syncToken
        }
        return false
    }

    /**
     * Stores one object as served, or deletes one that is gone. If a concurrent local save changed the row while
     * the read was in flight, re-reads once so neither an older version overwrites the save nor a newer server
     * version is dropped. False when the read failed or kept racing so the sync token does not move past it.
     */
    private fun fetch(calendar: String, name: String): Boolean {
        repeat(2) {
            val before = store.etag(calendar, name)
            val applied = when (val obj = api.getObject(calendar, name)) {
                // The older row that stays for a quarantined version is no leftover to delete.
                is ApiResult.Ok -> if (store.isQuarantined(calendar, name, obj.value.etag)) {
                    store.markCurrent(calendar, name)
                    true
                } else {
                    store.replace(calendar, name, before, store.checked(obj.value, late))
                }
                is ApiResult.Failed -> if (obj.status == 404) store.replace(calendar, name, before, null) else return false
                ApiResult.Unreachable -> return false
            }
            if (applied) return true
        }
        return false
    }

    /**
     * After [startOver], or with a damaged row: reads every object the server lists whose row is
     * missing, damaged or marked. A row read is no longer marked, so a run cut short goes on where it
     * stopped. Rows not listed are marked, not deleted: the list comes in pages, and an object renamed
     * between two of them is in neither. [pull] deletes what is still marked at the feed's end.
     */
    private fun restore(calendar: String): Boolean {
        store.checkRows(calendar)
        if (!store.restoring(calendar)) return true
        val names = names(calendar) ?: return false
        store.markUnlisted(calendar, names)
        for (name in names) {
            var done = false
            repeat(2) {
                if (done) return@repeat
                val row = store.get(calendar, name)
                if (row != null && !row.stale) {
                    done = true
                    return@repeat
                }
                val before = row?.obj?.etag ?: store.etag(calendar, name)
                val served = when (val obj = api.getObject(calendar, name)) {
                    is ApiResult.Ok -> obj.value
                    is ApiResult.Failed -> if (obj.status == 404) null else return false
                    ApiResult.Unreachable -> return false
                }
                done = when {
                    served == null -> store.replace(calendar, name, before, null)
                    store.isQuarantined(calendar, name, served.etag) ->
                        // A damaged row has nothing to be replaced with; a good older one stays, as in the feed.
                        if (row == null) store.replace(calendar, name, before, null) else { store.markCurrent(calendar, name); true }
                    // Unchanged and verified: it stays in sight.
                    row != null && row.verified && row.obj.etag == served.etag -> { store.markCurrent(calendar, name); true }
                    else -> store.replace(calendar, name, before, store.checked(served, late))
                }
            }
            if (!done) return false
        }
        return true
    }

    /**
     * Every name the server lists. Null when a page can't be read, or when the list doesn't end: a
     * name given twice, more promised behind an empty page, or over [MAX_NAMES] or [MAX_PAGES]. The
     * order isn't checked: it is the server's database's own, not that of the characters.
     */
    private fun names(calendar: String): Set<String>? {
        val names = mutableSetOf<String>()
        var after: String? = null
        repeat(MAX_PAGES) {
            val page = (api.names(calendar, after) as? ApiResult.Ok ?: return null).value
            if (!page.names.all(names::add) || names.size > MAX_NAMES) return null
            if (!page.hasMore) return names
            after = page.names.lastOrNull() ?: return null
        }
        return null
    }

    /**
     * Verifies the stored rows of [calendars] while unlocked; returns how many were quarantined.
     * Only for [KeyPull.ready] calendars, read after the rows: quarantine is for good. A row without
     * a UID was stored by the first store version and lacks what opening needs, so it can't be judged
     * either: it waits, hidden, until it is read again.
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
                OutboxOp.Kind.DELETE -> api.deleteObject(
                    op.calendar, op.name, op.ifMatch,
                    store.get(op.calendar, op.name)?.obj?.takeIf { it.etag == op.ifMatch }?.partsVersion,
                )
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
        if (!store.isQuarantined(calendar, obj.name, obj.etag)) store.putServed(store.checked(obj, late))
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
                store.putServed(store.checked(server.value, late))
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

        /** The most pages followed in one go: far more than a calendar fills. */
        const val MAX_PAGES = 2_048

        /** The most objects read for one calendar: five times what the server lets an account have. */
        const val MAX_NAMES = 100_000

        /** Conflicts in a row on one op before a push gives up on it for now. */
        const val MAX_REBASES = 3
    }
}
