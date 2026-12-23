package org.kysecurity.calendar.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** An in-memory [LocalStore]: the contract the Room store implements. */
class MemoryStore : LocalStore {
    val tokens = mutableMapOf<String, String>()
    val rows = linkedMapOf<Pair<String, String>, StoredObject>()
    val quarantined = mutableSetOf<Triple<String, String, String>>()
    val ops = mutableListOf<OutboxOp>()
    private var nextSeq = 1L

    val calendarRows = linkedMapOf<String, ServerCalendar>()
    var listed = emptySet<String>()
    val wrapRows = linkedMapOf<Pair<String, Long>, CalendarWrap>()
    val chains = mutableMapOf<Pair<ChainKind, String?>, List<ChainRecord>>()

    override fun putCalendars(calendars: List<ServerCalendar>) {
        calendars.associateByTo(calendarRows) { it.id }
        listed = calendars.map { it.id }.toSet()
    }
    override fun calendars() = calendarRows.values.filter { it.id in listed }
    override fun putWraps(wraps: List<CalendarWrap>) {
        wraps.associateByTo(wrapRows) { it.calendar to it.version }
    }
    override fun wraps(calendar: String) = wrapRows.values.filter { it.calendar == calendar }
    override fun chainHead(kind: ChainKind, calendar: String?) = chain(kind, calendar).lastOrNull()?.seq ?: 0
    override fun appendChain(kind: ChainKind, calendar: String?, records: List<ChainRecord>) {
        chains[kind to calendar] = (chain(kind, calendar) + records).distinctBy { it.seq }
    }
    override fun chain(kind: ChainKind, calendar: String?) = chains[kind to calendar].orEmpty()
    override fun syncToken(calendar: String) = tokens[calendar]
    override fun setSyncToken(calendar: String, token: String?) {
        if (token == null) tokens.remove(calendar) else tokens[calendar] = token
    }
    override fun putServed(obj: ServerObject) {
        rows[obj.calendar to obj.name] = StoredObject(obj, verified = false)
        broken -= obj.calendar to obj.name
    }
    override fun delete(calendar: String, name: String) {
        rows.remove(calendar to name)
    }
    /** Names whose row doesn't open; writing or deleting the row mends it. */
    val broken = mutableSetOf<Pair<String, String>>()
    override fun damaged(calendar: String) = broken.any { it.first == calendar && it in rows }
    override fun retain(calendar: String, names: Set<String>) {
        rows.keys.removeAll { it.first == calendar && it.second !in names }
    }
    override fun clearCalendar(calendar: String) {
        rows.keys.removeAll { it.first == calendar }
        tokens.remove(calendar)
    }
    override fun get(calendar: String, name: String) = rows[calendar to name]?.takeIf { calendar to name !in broken }
    override fun unverified() = rows.values.filter { !it.verified }.map { it.obj }
    override fun verified(calendar: String) = rows.values.filter { it.verified && it.obj.calendar == calendar }.map { it.obj }
    override fun markVerified(calendar: String, name: String, etag: String) {
        rows[calendar to name]?.takeIf { it.obj.etag == etag }?.let { rows[calendar to name] = it.copy(verified = true) }
    }
    override fun quarantine(obj: ServerObject) {
        if (rows[obj.calendar to obj.name]?.obj?.etag == obj.etag) rows.remove(obj.calendar to obj.name)
        quarantined += Triple(obj.calendar, obj.name, obj.etag)
    }
    override fun isQuarantined(calendar: String, name: String, etag: String) = Triple(calendar, name, etag) in quarantined
    override fun enqueue(calendar: String, name: String, kind: OutboxOp.Kind, ifMatch: String?, body: ByteArray?): Long {
        val seq = nextSeq++
        ops += OutboxOp(seq, calendar, name, kind, ifMatch, body)
        return seq
    }
    override fun outbox() = ops.sortedBy { it.seq }
    override fun replaceOp(op: OutboxOp) {
        ops.replaceAll { if (it.seq == op.seq) op else it }
    }
    override fun dropOp(seq: Long) {
        ops.removeAll { it.seq == seq }
    }
}

/** A scripted [SyncApi] that records every write in order. */
class FakeApi : SyncApi {
    val pages = ArrayDeque<ApiResult<ChangesPage>>()
    val objects = mutableMapOf<String, ServerObject>()
    val writes = mutableListOf<String>()
    var writeAnswer: (OutboxOp.Kind, String, String?) -> ApiResult.Failed? = { _, _, _ -> null }
    private var etag = 100
    var calendarList: ApiResult<List<ServerCalendar>> = ApiResult.Ok(listOf(calendar("cal")))
    val chains = mutableMapOf<Pair<ChainKind, String?>, List<ChainRecord>>()
    var wrapList: ApiResult<List<CalendarWrap>> = ApiResult.Ok(emptyList())
    val chainReads = mutableListOf<String>()
    var chainAnswer: (ChainKind, String?) -> ApiResult<List<ChainRecord>>? = { _, _ -> null }
    val pulled = mutableListOf<String>()

    override fun calendars() = calendarList
    override fun wraps() = wrapList
    override fun chain(kind: ChainKind, calendar: String?, after: Long): ApiResult<List<ChainRecord>> {
        chainReads += "${calendar ?: "me"}/${kind.wire}>$after"
        chainAnswer(kind, calendar)?.let { return it }
        return ApiResult.Ok(chains[kind to calendar].orEmpty().filter { it.seq > after }.take(SyncApi.CHAIN_PAGE))
    }

    fun obj(name: String, etag: String = "e-$name") = ServerObject("cal", name, etag, 1, "skel-$name", byteArrayOf(1), "uid-$name", "VEVENT")

    override fun changes(calendar: String, syncToken: String?) = pulled.add(calendar).let { pages.removeFirstOrNull() } ?: ApiResult.Ok(ChangesPage(emptyList(), syncToken ?: "t0", false))
    /** The whole list, or [namePages] one by one. */
    val namePages = ArrayDeque<ApiResult<NamesPage>>()
    val listed = mutableListOf<String?>()
    val fetched = mutableListOf<String>()
    override fun names(calendar: String, after: String?): ApiResult<NamesPage> {
        listed += after
        return namePages.removeFirstOrNull() ?: ApiResult.Ok(NamesPage(if (calendar == "cal") objects.keys.sorted() else emptyList(), false))
    }
    override fun getObject(calendar: String, name: String): ApiResult<ServerObject> = fetched.add(name).let { objects[name] }
        ?.let { ApiResult.Ok(it) } ?: ApiResult.Failed(404)
    override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<Written> {
        writes += "PUT $name if=$ifMatch body=${String(body)}"
        writeAnswer(OutboxOp.Kind.PUT, name, ifMatch)?.let { return it }
        val o = obj(name, "e${etag++}")
        objects[name] = o
        return ApiResult.Ok(Written(o.etag, o.partsVersion))
    }
    override fun deleteObject(calendar: String, name: String, ifMatch: String?): ApiResult<Unit> {
        writes += "DELETE $name if=$ifMatch"
        writeAnswer(OutboxOp.Kind.DELETE, name, ifMatch)?.let { return it }
        objects.remove(name)
        return ApiResult.Ok(Unit)
    }
}

fun calendar(id: String, role: String = "owner", kind: String = "personal", archived: Boolean = false) =
    ServerCalendar(id, kind, role, "", listOf("VEVENT"), byteArrayOf(5), rotateRequired = false, subscribed = false, archived = archived)

fun verdict(good: Boolean) = if (good) Verdict.Good else Verdict.Bad

fun records(seqs: LongRange) = seqs.map { ChainRecord(it, "r$it".toByteArray()) }

class SyncEngineTest {
    private val store = MemoryStore()
    private val api = FakeApi()
    private var unlocked = true
    private var bad = setOf<String>()
    private val engine = SyncEngine(api, store, { verdict(it.name !in bad) }, { local, server -> "${String(local.body!!)}+on-${server.etag}".toByteArray() }, { unlocked })

    @Test
    fun lockedSyncOnlyReads() {
        unlocked = false
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        assertTrue(engine.pull("cal"))
        assertFalse(store.get("cal", "a")!!.verified, "a locked pull verified a row")
        assertEquals(0, engine.verifyPending(setOf("cal")))
        assertFalse(engine.edit("cal", "b", OutboxOp.Kind.PUT, null, "x".toByteArray()), "an edit was queued while locked")
        store.enqueue("cal", "c", OutboxOp.Kind.PUT, null, "y".toByteArray())
        assertEquals(SyncEngine.PushOutcome.Locked, engine.push())
        assertTrue(api.writes.isEmpty(), "a locked push wrote: ${api.writes}")
    }

    @Test
    fun failedVerificationQuarantinesForGood() {
        api.objects["good"] = api.obj("good")
        api.objects["bad"] = api.obj("bad")
        bad = setOf("bad")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "good", false), Change(2, "bad", false)), "t1", false))
        engine.pull("cal")
        assertEquals(1, engine.verifyPending(setOf("cal")))
        assertTrue(store.get("cal", "good")!!.verified)
        assertNull(store.get("cal", "bad"), "a quarantined row is still shown")
        // The same bytes served again stay out.
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(3, "bad", false)), "t2", false))
        engine.pull("cal")
        assertNull(store.get("cal", "bad"))
    }

    @Test
    fun pagesAndDeletionsAndAnExpiredToken() {
        api.objects["a"] = api.obj("a")
        api.objects["b"] = api.obj("b")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", true))
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(2, "b", false)), "t2", false))
        assertTrue(engine.pull("cal"))
        assertEquals("t2", store.syncToken("cal"))
        assertEquals(setOf("a", "b"), store.rows.keys.map { it.second }.toSet())

        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(3, "a", true)), "t3", false))
        engine.pull("cal")
        assertNull(store.get("cal", "a"))

        api.objects.remove("a")
        // 410: the token is no good; drop the calendar's rows and read the feed from the start.
        api.pages += ApiResult.Failed(410, "sync_token_expired")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(9, "b", false)), "fresh", false))
        assertTrue(engine.pull("cal"))
        assertEquals("fresh", store.syncToken("cal"))
        assertEquals(listOf("b"), store.rows.keys.map { it.second })
    }

    @Test
    fun anExpiredTokenClearsRowsAndTokenInOneStep() {
        var steps = 0
        val counting = object : LocalStore by store {
            override fun setSyncToken(calendar: String, token: String?) {
                assertTrue(token != null, "the token was dropped apart from the rows")
                store.setSyncToken(calendar, token)
            }
            override fun clearCalendar(calendar: String) {
                steps++
                store.clearCalendar(calendar)
            }
        }
        store.setSyncToken("cal", "old")
        store.putServed(api.obj("a"))
        api.pages += ApiResult.Failed(410, "sync_token_expired")
        api.pages += ApiResult.Unreachable
        assertFalse(SyncEngine(api, counting, { Verdict.Good }, { _, _ -> null }, { unlocked }).pull("cal"))
        assertEquals(1, steps)
        assertTrue(store.rows.isEmpty())
        assertNull(store.syncToken("cal"), "the old token outlived the rows")
    }

    @Test
    fun aFeedThatRepeatsATokenIsNotFollowedForEver() {
        for (tokens in listOf(listOf("t0", "t0"), listOf("t1", "t1"), listOf("t1", "t2", "t1"))) {
            store.setSyncToken("cal", "t0")
            api.pages.clear()
            api.pulled.clear()
            repeat(20) { n -> api.pages += ApiResult.Ok(ChangesPage(emptyList(), tokens[n % tokens.size], true)) }
            assertFalse(engine.pull("cal"), "$tokens")
            assertTrue(api.pulled.size <= 3, "$tokens: ${api.pulled.size} pages were read")
        }
    }

    @Test
    fun aRestartedFeedMayGiveTheOldTokensAgain() {
        store.setSyncToken("cal", "t1")
        api.pages += ApiResult.Failed(410, "sync_token_expired")
        api.pages += ApiResult.Ok(ChangesPage(emptyList(), "t1", true))
        api.pages += ApiResult.Ok(ChangesPage(emptyList(), "t2", false))
        assertTrue(engine.pull("cal"))
        assertEquals("t2", store.syncToken("cal"))
    }

    @Test
    fun aRowWhoseKeyVersionIsMissingWaitsAndIsCheckedAgain() {
        var answer = Verdict.KeyMissing
        val e = SyncEngine(api, store, { answer }, { _, _ -> null }, { unlocked })
        store.putServed(api.obj("a"))
        assertEquals(0, e.verifyPending(setOf("cal")))
        assertFalse(store.get("cal", "a")!!.verified)
        assertTrue(store.quarantined.isEmpty(), "a row was quarantined for want of its key")
        answer = Verdict.Good
        e.verifyPending(setOf("cal"))
        assertTrue(store.get("cal", "a")!!.verified)
    }

    @Test
    fun aConflictCopyWhoseKeyVersionIsMissingKeepsTheEditWaiting() {
        var answer = Verdict.KeyMissing
        val e = SyncEngine(api, store, { answer }, { _, _ -> "merged".toByteArray() }, { unlocked })
        api.objects["a"] = api.obj("a", "new-key")
        e.edit("cal", "a", OutboxOp.Kind.PUT, "old", "mine".toByteArray())
        api.writeAnswer = { _, _, ifMatch -> if (ifMatch == "old") ApiResult.Failed(412) else null }
        assertEquals(SyncEngine.PushOutcome.Unreachable, e.push())
        assertTrue(store.quarantined.isEmpty(), "a copy was quarantined for want of its key")
        assertEquals("mine", String(store.outbox().single().body!!))
        answer = Verdict.Good
        assertEquals(SyncEngine.PushOutcome.Done, e.push())
    }

    @Test
    fun resetInProgressHoldsTheWholeOutboxInOrder() {
        for (n in listOf("a", "b", "c")) assertTrue(engine.edit("cal", n, OutboxOp.Kind.PUT, null, n.toByteArray()))
        api.writeAnswer = { _, _, _ -> ApiResult.Failed(409, SyncEngine.RESET_IN_PROGRESS) }
        assertEquals(SyncEngine.PushOutcome.Held, engine.push())
        assertEquals(listOf("PUT a if=null body=a"), api.writes, "a held outbox sent past its head")
        assertEquals(listOf("a", "b", "c"), store.outbox().map { it.name })

        api.writeAnswer = { _, _, _ -> null }
        api.writes.clear()
        assertEquals(SyncEngine.PushOutcome.Done, engine.push())
        assertEquals(listOf("a", "b", "c"), api.writes.map { it.split(" ")[1] })
        assertTrue(store.outbox().isEmpty())
    }

    @Test
    fun aConflictIsRebasedAndSentBeforeAnythingBehindIt() {
        api.objects["a"] = api.obj("a", "server-etag")
        assertTrue(engine.edit("cal", "a", OutboxOp.Kind.PUT, "old-etag", "mine".toByteArray()))
        assertTrue(engine.edit("cal", "b", OutboxOp.Kind.PUT, null, "b".toByteArray()))
        var first = true
        api.writeAnswer = { _, name, _ -> if (name == "a" && first) { first = false; ApiResult.Failed(412) } else null }
        assertEquals(SyncEngine.PushOutcome.Done, engine.push())
        assertEquals(
            listOf("PUT a if=old-etag body=mine", "PUT a if=server-etag body=mine+on-server-etag", "PUT b if=null body=b"),
            api.writes,
        )
    }

    @Test
    fun aConflictThatKeepsComingBackStopsThePush() {
        api.objects["a"] = api.obj("a", "server-etag")
        engine.edit("cal", "a", OutboxOp.Kind.PUT, "old", "mine".toByteArray())
        engine.edit("cal", "b", OutboxOp.Kind.PUT, null, "b".toByteArray())
        api.writeAnswer = { _, name, _ -> if (name == "a") ApiResult.Failed(412) else null }
        assertEquals(SyncEngine.PushOutcome.Failed, engine.push())
        assertFalse(api.writes.any { it.startsWith("PUT b") }, "an op behind a conflict was sent")
        assertEquals(listOf("a", "b"), store.outbox().map { it.name })
    }

    @Test
    fun aConflictCopyThatFailsVerificationIsNeverMergedOrWrittenAgainst() {
        var merged = 0
        val e = SyncEngine(api, store, { verdict(it.name !in bad) }, { _, _ -> merged++; "merged".toByteArray() }, { unlocked })
        api.objects["a"] = api.obj("a", "forged-etag")
        bad = setOf("a")
        e.edit("cal", "a", OutboxOp.Kind.PUT, "old", "mine".toByteArray())
        api.writeAnswer = { _, _, _ -> ApiResult.Failed(412) }
        assertEquals(SyncEngine.PushOutcome.Failed, e.push())
        assertEquals(0, merged, "an unverified server copy reached the merger")
        assertEquals(listOf("PUT a if=old body=mine"), api.writes, "a write went out against an unverified copy")
        val op = store.outbox().single()
        assertEquals("old", op.ifMatch)
        assertEquals("mine", String(op.body!!))
        assertTrue(store.isQuarantined("cal", "a", "forged-etag"))
        assertNull(store.get("cal", "a"), "the unverified copy is shown")

        // Once quarantined, that version is refused again without asking the verifier.
        bad = emptySet()
        api.writes.clear()
        assertEquals(SyncEngine.PushOutcome.Failed, e.push())
        assertEquals(0, merged, "a quarantined copy reached the merger")
        assertEquals(listOf("PUT a if=old body=mine"), api.writes)
    }

    @Test
    fun aConflictCopySealedWithANewKeyIsCheckedAgainOnceTheKeyIsRead() {
        val e = SyncEngine(api, store, { verdict(store.chain(ChainKind.CALENDAR, "cal").size == 2) }, { _, _ -> "merged".toByteArray() }, { unlocked })
        api.chains[ChainKind.CALENDAR to "cal"] = records(1L..1L)
        e.pullKeys(listOf("cal"))
        api.chains[ChainKind.CALENDAR to "cal"] = records(1L..2L)
        api.objects["a"] = api.obj("a", "new-key")
        e.edit("cal", "a", OutboxOp.Kind.PUT, "old", "mine".toByteArray())
        api.writeAnswer = { _, _, ifMatch -> if (ifMatch == "old") ApiResult.Failed(412) else null }
        api.chainAnswer = { _, _ -> ApiResult.Failed(503) }
        assertEquals(SyncEngine.PushOutcome.Unreachable, e.push())
        assertFalse(store.isQuarantined("cal", "a", "new-key"), "a good copy was quarantined without its key")
        assertEquals("old", store.outbox().single().ifMatch)
        api.chainAnswer = { _, _ -> null }
        assertEquals(SyncEngine.PushOutcome.Done, e.push())
    }

    @Test
    fun aWrittenObjectIsStoredAsTheServerServesIt() {
        engine.edit("cal", "a", OutboxOp.Kind.PUT, null, "x".toByteArray())
        assertEquals(SyncEngine.PushOutcome.Done, engine.push())
        val stored = store.get("cal", "a")!!
        assertEquals(api.objects["a"], stored.obj)
        assertFalse(stored.verified, "a row was trusted because this device wrote it")
    }

    @Test
    fun keysArePulledPageByPageFromTheStoredHead() {
        api.chains[ChainKind.CALENDAR to "cal"] = records(1L..130L)
        api.chains[ChainKind.DEVICE to null] = records(1L..2L)
        api.wrapList = ApiResult.Ok(listOf(CalendarWrap("cal", 1, byteArrayOf(1), byteArrayOf(2), former = false)))
        assertEquals(setOf("cal"), engine.pullKeys(listOf("cal")).also { assertTrue(it.complete) }.ready)
        assertEquals((1L..130L).toList(), store.chain(ChainKind.CALENDAR, "cal").map { it.seq })
        assertEquals(listOf("cal/calendar>0", "cal/calendar>64", "cal/calendar>128"), api.chainReads.filter { "calendar>" in it })
        assertEquals(1, store.wraps("cal").size)
        assertEquals(setOf("me/bundle", "me/device", "me/slot", "me/pins", "cal/calendar", "cal/grant"), api.chainReads.map { it.substringBefore('>') }.toSet())

        api.chainReads.clear()
        api.chains[ChainKind.DEVICE to null] = records(1L..3L)
        assertEquals(setOf("cal"), engine.pullKeys(listOf("cal")).also { assertTrue(it.complete) }.ready)
        assertTrue("me/device>2" in api.chainReads && "cal/calendar>130" in api.chainReads, "${api.chainReads}")
        assertEquals(listOf(1L, 2L, 3L), store.chain(ChainKind.DEVICE, null).map { it.seq })
    }

    @Test
    fun oneFailedKeyReadKeepsTheRestAndEverythingStored() {
        api.chains[ChainKind.DEVICE to null] = records(1L..2L)
        api.chains[ChainKind.GRANT to "cal"] = records(1L..1L)
        assertEquals(setOf("cal"), engine.pullKeys(listOf("cal")).also { assertTrue(it.complete) }.ready)
        api.chains[ChainKind.GRANT to "cal"] = records(1L..2L)
        api.chainAnswer = { kind, _ -> if (kind == ChainKind.DEVICE) ApiResult.Failed(403) else null }
        api.wrapList = ApiResult.Unreachable
        assertTrue(engine.pullKeys(listOf("cal")).let { !it.complete && it.ready.isEmpty() })
        assertEquals(2, store.chain(ChainKind.DEVICE, null).size, "a refused read dropped stored records")
        assertEquals(2, store.chain(ChainKind.GRANT, "cal").size, "one failure stopped the other chains")
    }

    @Test
    fun aChainLongerThanTheCoreAcceptsIsNotFollowed() {
        api.chains[ChainKind.SLOT to null] = records(1L..5000L)
        assertFalse(engine.pullKeys(emptyList()).complete)
        assertEquals(SyncEngine.MAX_CHAIN, store.chain(ChainKind.SLOT, null).size)
    }

    @Test
    fun aDeleteOfSomethingAlreadyGoneIsDone() {
        engine.edit("cal", "gone", OutboxOp.Kind.DELETE, "e", null)
        api.writeAnswer = { kind, _, _ -> if (kind == OutboxOp.Kind.DELETE) ApiResult.Failed(404) else null }
        assertEquals(SyncEngine.PushOutcome.Done, engine.push())
        assertTrue(store.outbox().isEmpty())
    }

    @Test
    fun aFailedFetchStopsThePullBeforeTheTokenMoves() {
        api.objects["a"] = api.obj("a")
        store.setSyncToken("cal", "t0")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "missing-on-500", false), Change(2, "a", false)), "t1", false))
        val failing = object : SyncApi by api {
            override fun getObject(calendar: String, name: String): ApiResult<ServerObject> =
                if (name == "missing-on-500") ApiResult.Failed(503) else api.getObject(calendar, name)
        }
        val e = SyncEngine(failing, store, { Verdict.Good }, { _, _ -> null }, { unlocked })
        assertFalse(e.pull("cal"))
        assertEquals("t0", store.syncToken("cal"), "the token moved past a change that wasn't applied")
    }

    @Test
    fun aNewPhoneGetsWhatTheFeedHasForgotten() {
        for (n in listOf("old", "older", "recent")) api.objects[n] = api.obj(n)
        api.namePages += ApiResult.Ok(NamesPage(listOf("old", "older"), true))
        api.namePages += ApiResult.Ok(NamesPage(listOf("recent"), false))
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(900, "recent", false)), "t1", false))
        assertTrue(engine.pull("cal"))
        assertEquals(setOf("old", "older", "recent"), store.unverified().map { it.name }.toSet())
        assertEquals(listOf(null, "older"), api.listed)
        assertEquals("t1", store.syncToken("cal"))

        engine.pull("cal")
        assertEquals(2, api.listed.size, "a calendar in order was listed again")
    }

    @Test
    fun aFirstSyncCutShortGoesOnWhereItStopped() {
        for (n in listOf("a", "b")) api.objects[n] = api.obj(n)
        val cut = object : SyncApi by api {
            override fun getObject(calendar: String, name: String) = if (name == "b") ApiResult.Unreachable else api.getObject(calendar, name)
        }
        assertFalse(SyncEngine(cut, store, { Verdict.Good }, { _, _ -> null }, { unlocked }).pull("cal"))
        assertNull(store.syncToken("cal"), "a token was kept for a list that isn't here")
        api.fetched.clear()
        assertTrue(engine.pull("cal"))
        assertEquals(listOf("b"), api.fetched)
        assertEquals("t0", store.syncToken("cal"))
    }

    /** "bad" is damaged, "gone" was deleted on the server while its row was damaged, "good" is fine. */
    private fun damage() {
        for (n in listOf("good", "bad", "gone")) store.putServed(api.obj(n))
        store.markVerified("cal", "good", "e-good")
        store.setSyncToken("cal", "t5")
        store.enqueue("cal", "queued", OutboxOp.Kind.PUT, null, "x".toByteArray())
        store.broken += setOf("cal" to "bad", "cal" to "gone")
        for (n in listOf("good", "bad")) api.objects[n] = api.obj(n)
    }

    @Test
    fun aDamagedRowIsFetchedAgainAndTheGoodOnesStay() {
        damage()
        assertTrue(engine.pull("cal"))
        assertEquals(setOf("good", "bad"), store.rows.keys.map { it.second }.toSet())
        assertEquals(listOf("bad"), api.fetched)
        assertTrue(store.get("cal", "good")!!.verified, "a good row was hidden")
        assertEquals("t5", store.syncToken("cal"))
        assertEquals(listOf("queued"), store.outbox().map { it.name })
        assertFalse(store.damaged("cal"))
        engine.pull("cal")
        assertEquals(1, api.listed.size, "listed again without a damaged row")
    }

    @Test
    fun aRepairThatCannotFinishDeletesNothing() {
        val failures = listOf<() -> Unit>(
            { api.namePages += ApiResult.Unreachable },
            { api.namePages += ApiResult.Ok(NamesPage(listOf("good"), true)); api.namePages += ApiResult.Failed(503) },
            { api.namePages += ApiResult.Ok(NamesPage(emptyList(), true)) },
            { repeat(2) { api.namePages += ApiResult.Ok(NamesPage(listOf("good"), true)) } },
        )
        for ((i, fail) in failures.withIndex()) {
            damage()
            fail()
            assertFalse(engine.pull("cal"), "$i")
            assertEquals(setOf("good", "bad", "gone"), store.rows.keys.map { it.second }.toSet(), "$i")
            assertTrue(api.namePages.isEmpty(), "$i")
            store.ops.clear()
        }
        assertTrue(api.pulled.isEmpty(), "the feed was read past an unfinished repair")
    }

    @Test
    fun aDamagedRowWhoseServerVersionIsQuarantinedIsNotAskedForForEver() {
        damage()
        store.quarantined += Triple("cal", "bad", "e-bad")
        assertTrue(engine.pull("cal"))
        assertEquals(setOf("good"), store.rows.keys.map { it.second }.toSet())
        engine.pull("cal")
        assertEquals(1, api.listed.size)
    }
}
