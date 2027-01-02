package org.kysecurity.calendar.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

/** A check that found every part under the newest key. */
val nothingLate = LateParts { _, _, _, _ -> emptyList() }

/** The core's rule for parts of one byte each, with the key's version in its upper half: late is what is new under a replaced key. */
val lateBytes = LateParts { sealed, before, late, newest ->
    sealed.indices.filter { i -> before.indexOf(sealed[i]).let { was -> if (was >= 0) was in late else sealed[i] / 16 < newest } }
}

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
    private var listedWraps = emptySet<Pair<String, Long>>()
    override fun putWraps(wraps: List<CalendarWrap>) {
        listedWraps = wraps.map { it.calendar to it.version }.toSet()
        wraps.associateByTo(wrapRows) { it.calendar to it.version }
    }
    override fun wraps(calendar: String) = wrapRows.values.filter { it.calendar == calendar && it.calendar to it.version in listedWraps }
    override fun chainHead(kind: ChainKind, calendar: String?) = chain(kind, calendar).lastOrNull()?.seq ?: 0
    override fun appendChain(kind: ChainKind, calendar: String?, records: List<ChainRecord>) {
        chains[kind to calendar] = (chain(kind, calendar) + records).distinctBy { it.seq }
    }
    override fun chain(kind: ChainKind, calendar: String?) = chains[kind to calendar].orEmpty()
    override fun syncToken(calendar: String) = tokens[calendar]
    override fun setSyncToken(calendar: String, token: String) {
        tokens[calendar] = token
    }
    val newestKeys = mutableMapOf<String, Long>()
    override fun newestKey(calendar: String) = newestKeys[calendar] ?: 0
    override fun readToEnd(calendar: String, token: String, newest: Long) {
        tokens[calendar] = token
        if (restoring.remove(calendar)) rows.entries.removeAll { it.key.first == calendar && it.value.stale }
        newestKeys[calendar] = maxOf(newestKey(calendar), newest)
    }
    val restoring = mutableSetOf<String>()
    override fun startOver(calendar: String, token: String) {
        tokens[calendar] = token
        restoring += calendar
        for ((k, row) in rows.toMap()) if (k.first == calendar) rows[k] = row.copy(stale = true)
    }
    override fun restoring(calendar: String) = calendar in restoring
    override fun markCurrent(calendar: String, name: String) {
        rows[calendar to name]?.let { rows[calendar to name] = it.copy(stale = false) }
    }
    override fun putServed(obj: ServerObject) {
        rows[obj.calendar to obj.name] = StoredObject(obj, verified = false)
        broken -= obj.calendar to obj.name
    }
    override fun delete(calendar: String, name: String) {
        rows.remove(calendar to name)
    }
    override fun replace(calendar: String, name: String, was: String?, now: ServerObject?): Boolean {
        if (rows[calendar to name]?.obj?.etag != was) return false
        if (now == null) delete(calendar, name) else putServed(now)
        return true
    }
    /** Names whose row doesn't open; writing or deleting the row mends it. */
    val broken = mutableSetOf<Pair<String, String>>()
    /** The calendars whose rows were looked through since the app started. */
    val checked = mutableSetOf<String>()
    override fun checkRows(calendar: String) {
        if (checked.add(calendar) && broken.any { it.first == calendar && it in rows }) restoring += calendar
    }
    override fun markUnlisted(calendar: String, names: Set<String>) {
        for ((k, row) in rows.toMap()) if (k.first == calendar && k.second !in names) rows[k] = row.copy(stale = true)
        restoring += calendar
    }
    override fun etag(calendar: String, name: String) = rows[calendar to name]?.obj?.etag
    override fun get(calendar: String, name: String) = rows[calendar to name]?.takeIf {
        (calendar to name !in broken).also { opens -> if (!opens) restoring += calendar }
    }
    override fun unverified() = rows.values.filter { !it.verified }.map { it.obj }
    override fun verified(calendar: String) = rows.values.filter { it.verified && it.obj.calendar == calendar }.map { it.obj }
    override fun eachWithoutSealed(calendar: String, each: (ServerObject) -> Unit) =
        rows.values.map { it.obj }.filter { it.calendar == calendar }.forEach { each(it.copy(sealed = byteArrayOf())) }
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
    val deletedParts = mutableListOf<Long?>()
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
    var keyringSlot: ApiResult<KeyringSlot?> = ApiResult.Ok(null)
    override fun slot() = keyringSlot
    override fun chain(kind: ChainKind, calendar: String?, after: Long): ApiResult<List<ChainRecord>> {
        chainReads += "${calendar ?: "me"}/${kind.wire}>$after"
        chainAnswer(kind, calendar)?.let { return it }
        return ApiResult.Ok(chains[kind to calendar].orEmpty().filter { it.seq > after }.take(SyncApi.CHAIN_PAGE))
    }

    fun obj(name: String, etag: String = "e-$name") = ServerObject("cal", name, etag, 1, "skel-$name", byteArrayOf(1), "uid-$name", "VEVENT")

    /** What the feed answers while its newest token is looked for; [pages] once it is read from a token. */
    val heads = ArrayDeque<ApiResult<ChangesPage>>()
    val walked = mutableListOf<String?>()
    private var walkedTo: String? = null
    override fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage> {
        if (syncToken == null || syncToken == walkedTo) {
            walked += syncToken
            val head = heads.removeFirstOrNull() ?: ApiResult.Ok(ChangesPage(emptyList(), "t0", false))
            walkedTo = (head as? ApiResult.Ok)?.value?.takeIf { it.hasMore }?.syncToken
            return head
        }
        pulled += calendar
        return pages.removeFirstOrNull() ?: ApiResult.Ok(ChangesPage(emptyList(), syncToken, false))
    }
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
    override fun deleteObject(calendar: String, name: String, ifMatch: String?, partsVersion: Long?): ApiResult<Unit> {
        writes += "DELETE $name if=$ifMatch"
        deletedParts += partsVersion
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
    private val engine = SyncEngine(api, store, { verdict(it.name !in bad) }, { local, server -> "${String(local.body!!)}+on-${server.etag}".toByteArray() }, { unlocked }, nothingLate)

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
        // 410: the token is no good; read the list, then the feed from its newest token.
        api.pages += ApiResult.Failed(410, "sync_token_expired")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(9, "b", false)), "fresh", false))
        assertTrue(engine.pull("cal"))
        assertEquals("fresh", store.syncToken("cal"))
        assertEquals(listOf("b"), store.rows.keys.map { it.second })
    }

    /** Stored before a 410: "same" is unchanged, "old" has a newer version, "gone" was deleted. */
    private fun expire() {
        for (n in listOf("same", "old", "gone")) {
            store.putServed(api.obj(n))
            store.markVerified("cal", n, "e-$n")
        }
        store.setSyncToken("cal", "t1")
        api.objects["same"] = api.obj("same")
        api.objects["old"] = api.obj("old", "newer")
        api.objects["new"] = api.obj("new")
        api.pages += ApiResult.Failed(410, "sync_token_expired")
    }

    private fun names() = store.rows.keys.map { it.second }.toSet()

    @Test
    fun anExpiredTokenKeepsTheRowsUntilEveryReadWorked() {
        val more = ApiResult.Ok(ChangesPage(emptyList(), "h1", true))
        val failures = listOf<() -> Unit>(
            { api.heads += ApiResult.Unreachable },
            { api.heads += more; api.heads += ApiResult.Failed(503) },
            { api.heads += more; api.heads += more },
            { api.namePages += ApiResult.Unreachable },
            { api.namePages += ApiResult.Ok(NamesPage(listOf("same"), true)); api.namePages += ApiResult.Failed(503) },
        )
        for ((i, fail) in failures.withIndex()) {
            store.tokens.clear()
            store.restoring.clear()
            expire()
            fail()
            assertFalse(engine.pull("cal"), "$i")
            assertEquals(setOf("same", "old", "gone"), store.verified("cal").map { it.name }.toSet(), "$i: a row went out of sight")
            assertEquals(if (i < 3) "t1" else "t0", store.syncToken("cal"), "$i")
            assertTrue(api.heads.isEmpty() && api.namePages.isEmpty() && api.pages.isEmpty(), "$i")
        }
        assertTrue(engine.pull("cal"))
        assertEquals(setOf("same", "old", "new"), names())
        assertFalse(store.restoring("cal"))
    }

    @Test
    fun aStartOverReadsEveryListedRowAgainAndGoesOnFromTheNewestToken() {
        expire()
        api.heads += ApiResult.Ok(ChangesPage(listOf(Change(1, "old", false)), "h1", true))
        api.heads += ApiResult.Ok(ChangesPage(listOf(Change(2, "new", false)), "h2", false))
        assertTrue(engine.pull("cal"))
        assertEquals("newer", store.get("cal", "old")!!.obj.etag, "an old version was kept")
        assertTrue(store.get("cal", "same")!!.verified, "an unchanged row was hidden")
        assertEquals(setOf("same", "old", "new"), names())
        assertEquals(listOf("new", "old", "same"), api.fetched.sorted(), "an object was read twice")
        assertEquals(listOf(null, "h1"), api.walked)
        assertEquals("h2", store.syncToken("cal"))
        assertTrue(store.rows.values.none { it.stale })
        engine.pull("cal")
        assertEquals(1, api.listed.size)
    }

    @Test
    fun aStartOverCutShortGoesOnWithTheRowsNotReadYet() {
        expire()
        var left = 0
        val cut = object : SyncApi by api {
            override fun getObject(calendar: String, name: String) = if (left-- > 0) api.getObject(calendar, name) else ApiResult.Unreachable
        }
        val e = SyncEngine(cut, store, { Verdict.Good }, { _, _ -> null }, { unlocked }, nothingLate)
        for (pass in 1..3) {
            left = 1
            assertEquals(pass == 3, e.pull("cal"), "pass $pass")
            assertEquals(pass, api.fetched.distinct().size, "pass $pass made no headway: ${api.fetched}")
            assertEquals(pass < 3, "gone" in names(), "pass $pass")
        }
        assertEquals(3, api.fetched.size, "an object was read twice")
        assertEquals(1, api.walked.size)
        assertEquals("newer", store.get("cal", "old")!!.obj.etag)
    }

    /** The server renames "z" to "a" after its first page of names was read: the list holds neither. */
    private fun renameDuringTheList(): SyncApi {
        for (n in listOf("m", "z")) {
            store.putServed(api.obj(n))
            store.markVerified("cal", n, "e-$n")
            api.objects[n] = api.obj(n)
        }
        store.setSyncToken("cal", "t1")
        store.enqueue("cal", "z", OutboxOp.Kind.PUT, "e-z", "mine".toByteArray())
        api.pages += ApiResult.Failed(410, "sync_token_expired")
        api.namePages += ApiResult.Ok(NamesPage(listOf("m"), true))
        api.namePages += ApiResult.Ok(NamesPage(emptyList(), false))
        api.objects.remove("z")
        api.objects["a"] = api.obj("a")
        return api
    }

    private val renamed = ApiResult.Ok(ChangesPage(listOf(Change(8, "z", true), Change(9, "a", false)), "t9", false))

    @Test
    fun anObjectRenamedWhileTheListWasReadStaysUntilTheFeedWasRead() {
        renameDuringTheList()
        api.pages += ApiResult.Unreachable
        assertFalse(engine.pull("cal"))
        assertEquals(setOf("m", "z"), store.verified("cal").map { it.name }.toSet(), "the event is missing here and the server has it")
        assertTrue(store.restoring("cal"))

        api.pages += renamed
        assertTrue(engine.pull("cal"))
        assertEquals(setOf("m", "a"), names())
        assertFalse(store.restoring("cal"))
        assertEquals("t9", store.syncToken("cal"))
        assertEquals(listOf("z"), store.outbox().map { it.name }, "a queued write went with its row")
    }

    @Test
    fun aFeedCutShortAfterAPageKeepsTheRestoreOpen() {
        renameDuringTheList()
        store.putServed(api.obj("gone")) // deleted so long ago that no feed names it
        api.pages += ApiResult.Ok(ChangesPage(emptyList(), "t8", true))
        api.pages += ApiResult.Unreachable
        assertFalse(engine.pull("cal"))
        assertEquals("t8", store.syncToken("cal"))
        assertTrue(store.restoring("cal"))
        assertEquals(setOf("m", "z", "gone"), names())
        api.pages += renamed
        assertTrue(engine.pull("cal"))
        assertEquals(setOf("m", "a"), names())
        assertEquals(1, api.walked.size, "it started over again")
    }

    @Test
    fun anOlderRowWhoseNewVersionTheFeedNamesInQuarantineStays() {
        renameDuringTheList()
        api.objects["z"] = api.obj("z", "bad") // back again, missed by the list
        store.quarantined += Triple("cal", "z", "bad")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(9, "z", false)), "t9", false))
        assertTrue(engine.pull("cal"))
        assertEquals("e-z", store.get("cal", "z")?.obj?.etag)
        assertFalse(store.restoring("cal"))
    }

    @Test
    fun aRepairDeletesWhatIsNotListedOnlyAfterTheFeed() {
        damage()
        store.putServed(api.obj("moved"))
        api.pages += ApiResult.Unreachable
        assertFalse(engine.pull("cal"))
        assertEquals(setOf("good", "bad", "gone", "moved"), names())
        assertFalse(store.get("cal", "bad") == null, "the damaged row wasn't mended")
        api.objects["moved"] = api.obj("moved", "newer")
        api.namePages += ApiResult.Ok(NamesPage(listOf("bad", "good"), false))
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(9, "moved", false)), "t9", false))
        assertTrue(engine.pull("cal"))
        assertEquals(setOf("good", "bad", "moved"), names())
        assertEquals("newer", store.get("cal", "moved")!!.obj.etag)
        assertTrue(store.get("cal", "good")!!.verified)
    }

    @Test
    fun aNewerVersionInQuarantineLeavesTheOldRowAndIsNotAskedForAgain() {
        expire()
        store.quarantined += Triple("cal", "old", "newer")
        assertTrue(engine.pull("cal"))
        assertEquals("e-old", store.get("cal", "old")!!.obj.etag)
        assertFalse(store.get("cal", "old")!!.stale)
    }

    @Test
    fun aServerThatNeverStopsPromisingMoreIsLeft() {
        class Endless : SyncApi by api {
            var asked = 0
            private fun next() = asked++.also { check(it < 200_000) { "followed for ever" } }
            var feed = true
            var names = true
            override fun changes(calendar: String, syncToken: String?) =
                if (feed) ApiResult.Ok(ChangesPage(emptyList(), "n${next()}", true)) else api.changes(calendar, syncToken)
            override fun names(calendar: String, after: String?) =
                if (names) ApiResult.Ok(NamesPage(List(100) { "x${next()}" }, true)) else api.names(calendar, after)
        }
        fun pull(e: Endless) = SyncEngine(e, store, { Verdict.Good }, { _, _ -> null }, { unlocked }, nothingLate).pull("cal")
        val walk = Endless()
        assertFalse(pull(walk))
        assertEquals(SyncEngine.MAX_PAGES, walk.asked)
        assertNull(store.syncToken("cal"))

        val list = Endless().apply { feed = false }
        assertFalse(pull(list))
        assertEquals(SyncEngine.MAX_NAMES + 100, list.asked)
        assertTrue(api.fetched.isEmpty(), "objects of a list without an end were read")

        assertTrue(pull(Endless().apply { feed = false; names = false }))
        val feed = Endless().apply { names = false }
        assertFalse(pull(feed))
        assertEquals(SyncEngine.MAX_PAGES, feed.asked)
        assertEquals("n${SyncEngine.MAX_PAGES - 1}", store.syncToken("cal"), "the pages read were lost")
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
        val e = SyncEngine(api, store, { answer }, { _, _ -> null }, { unlocked }, nothingLate)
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
        val e = SyncEngine(api, store, { answer }, { _, _ -> "merged".toByteArray() }, { unlocked }, nothingLate)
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
        val e = SyncEngine(api, store, { verdict(it.name !in bad) }, { _, _ -> merged++; "merged".toByteArray() }, { unlocked }, nothingLate)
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
        val e = SyncEngine(api, store, { verdict(store.chain(ChainKind.CALENDAR, "cal").size == 2) }, { _, _ -> "merged".toByteArray() }, { unlocked }, nothingLate)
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
    fun whatIsServedIsComparedWithTheLastReadingAndTheNewestKeyKnownThen() {
        val asked = mutableListOf<List<Any>>()
        var answer: List<Int>? = listOf(2)
        val e = SyncEngine(api, store, { Verdict.Good }, { _, _ -> null }, { unlocked }, { sealed, before, late, newest ->
            asked += listOf(sealed.toList(), before.toList(), late, newest)
            answer
        })
        fun served(etag: String, vararg sealed: Byte) {
            api.objects["a"] = api.obj("a", etag).copy(sealed = sealed)
            api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t-$etag", false))
        }
        fun key(version: Long, former: Boolean = false) = CalendarWrap("cal", version, byteArrayOf(1), byteArrayOf(2), former)
        store.putWraps(listOf(key(1), key(2), key(3, former = true)))
        store.setSyncToken("cal", "t0")
        served("e1", 1)
        assertTrue(e.pull("cal"))
        assertEquals(listOf<Any>(listOf<Byte>(1), listOf<Byte>(), listOf<Int>(), 0L), asked.single())
        assertEquals(listOf(2), store.get("cal", "a")!!.obj.late)
        assertEquals(2L, store.newestKey("cal"))

        // A check that fails is kept as that, and the next one has nothing to compare with.
        answer = null
        served("e2", 1, 2)
        assertTrue(e.pull("cal"))
        assertEquals(listOf<Any>(listOf<Byte>(1, 2), listOf<Byte>(1), listOf(2), 2L), asked.last())
        assertNull(store.get("cal", "a")!!.obj.late)
        served("e3", 3)
        e.pull("cal")
        assertEquals(listOf<Any>(listOf<Byte>(3), listOf<Byte>(), listOf<Int>(), 2L), asked.last())

        // A key counts only from a reading that got to its end.
        store.putWraps(listOf(key(4)))
        api.pages += ApiResult.Unreachable
        assertFalse(e.pull("cal"))
        assertEquals(2L, store.newestKey("cal"))
        assertTrue(e.pull("cal"))
        assertEquals(4L, store.newestKey("cal"))
    }

    @Test
    fun aKeyLearnedAfterAReadingLeavesWhatWasThereEditable() {
        val e = SyncEngine(api, store, { Verdict.Good }, { _, _ -> null }, { unlocked }, lateBytes)
        fun key(version: Long) = CalendarWrap("cal", version, byteArrayOf(1), byteArrayOf(2), former = false)
        fun pull(vararg names: String) {
            api.pages += ApiResult.Ok(ChangesPage(names.map { Change(1, it, false) }, "t", false))
            assertTrue(e.pull("cal"))
        }
        fun late(name: String) = store.get("cal", name)!!.obj.late
        store.setSyncToken("cal", "t0")
        store.putWraps(listOf(key(1)))
        api.objects["a"] = api.obj("a", "a1").copy(sealed = byteArrayOf(0x11))
        pull("a")

        // The key is replaced. An entry made just before that comes with the first reading that knows of it.
        store.putWraps(listOf(key(1), key(2)))
        api.objects["b"] = api.obj("b", "b1").copy(sealed = byteArrayOf(0x11))
        pull("b")
        pull()
        assertEquals(2L, store.newestKey("cal"))
        assertEquals(listOf(emptyList<Int>(), emptyList()), listOf(late("a"), late("b")))

        // Only what is new from then on is late under the key before.
        api.objects["a"] = api.obj("a", "a2").copy(sealed = byteArrayOf(0x11, 0x12, 0x23))
        pull("a")
        assertEquals(listOf(1), late("a"))
    }

    /** A feed by token, as the server keeps it: asked again from the same token, it answers the same. */
    private class Feed(val api: FakeApi, val pages: MutableMap<String?, ChangesPage>) : SyncApi by api {
        override fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage> =
            ApiResult.Ok(pages[syncToken] ?: ChangesPage(emptyList(), syncToken!!, false))
    }

    /** [store] in an app that stops just before its call number [last] to it. */
    private fun stopping(store: LocalStore, last: Int): LocalStore {
        var calls = 0
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LocalStore::class.java)) { _, method, args ->
            check(calls++ < last) { "stopped" }
            method.invoke(store, *args.orEmpty())
        } as LocalStore
    }

    private fun change(vararg names: String) = names.map { Change(1, it, false) }

    /**
     * The key was replaced before this reading, which may stop anywhere. If its last token was kept, so was the key,
     * and what is added next under the key before is late. If not, the next pull reads the same again.
     */
    private fun stopEverywhere(first: Boolean, pages: Map<String?, ChangesPage>) {
        fun key(version: Long) = CalendarWrap("cal", version, byteArrayOf(1), byteArrayOf(2), former = false)
        var stops = 0
        while (true) {
            val at = "stopped before call $stops"
            val store = MemoryStore()
            val feed = Feed(FakeApi(), pages.toMutableMap())
            fun pull(on: LocalStore) = SyncEngine(feed, on, { Verdict.Good }, { _, _ -> null }, { true }, lateBytes).pull("cal")
            fun late() = listOf("a", "b").map { store.get("cal", it)!!.obj.late }
            for (n in listOf("a", "b")) feed.api.objects[n] = feed.api.obj(n).copy(sealed = byteArrayOf(0x11))
            if (!first) store.readToEnd("cal", "t0", 1)
            store.putWraps(listOf(key(1), key(2)))

            val stopped = runCatching { assertTrue(pull(stopping(store, stops))) }.exceptionOrNull()
            if (stopped != null) assertEquals("stopped", stopped.message)
            val ended = store.syncToken("cal") == "end"
            assertEquals(ended, store.newestKey("cal") == 2L, "$at: the token and the key aren't of one reading")
            if (ended) assertFalse(store.restoring("cal"), at) else assertTrue(pull(store), at)
            assertEquals(listOf(emptyList<Int>(), emptyList()), late(), at)
            assertEquals(listOf<Any?>("end", 2L, false), listOf(store.syncToken("cal"), store.newestKey("cal"), store.restoring("cal")), at)

            feed.api.objects["a"] = feed.api.obj("a", "a2").copy(sealed = byteArrayOf(0x11, 0x12, 0x23))
            feed.pages["end"] = ChangesPage(change("a"), "later", false)
            assertTrue(pull(store), at)
            assertEquals(listOf(listOf(1), emptyList()), late(), at)
            if (stopped == null) break
            stops++
        }
        assertTrue(stops > 5, "only $stops places to stop")
    }

    @Test
    fun aReadingThatStopsAnywhereNeverKeepsItsLastTokenWithoutTheNewestKey() =
        stopEverywhere(first = false, mapOf("t0" to ChangesPage(change("a", "b"), "end", false)))

    @Test
    fun aReadingOfSeveralPagesThatStopsAnywhereNeverKeepsItsLastTokenWithoutTheNewestKey() =
        stopEverywhere(first = false, mapOf("t0" to ChangesPage(change("a"), "t1", true), "t1" to ChangesPage(change("b"), "end", false)))

    @Test
    fun theFirstReadingAfterASignInThatStopsAnywhereNeverKeepsItsLastTokenWithoutTheNewestKey() =
        stopEverywhere(first = true, mapOf(null to ChangesPage(emptyList(), "t0", false), "t0" to ChangesPage(change("b"), "end", false)))

    @Test
    fun aWrittenObjectIsStoredAsTheServerServesIt() {
        engine.edit("cal", "a", OutboxOp.Kind.PUT, null, "x".toByteArray())
        assertEquals(SyncEngine.PushOutcome.Done, engine.push())
        val stored = store.get("cal", "a")!!
        assertEquals(api.objects["a"]!!.copy(late = emptyList()), stored.obj)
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
    fun aQueuedDeleteNamesThePartsOfTheVersionItWasMadeFor() {
        store.putServed(api.obj("a").copy(partsVersion = 7))
        engine.edit("cal", "a", OutboxOp.Kind.DELETE, "e-a", null)
        // A row that is newer than the deletion says nothing about the version it was made for.
        store.putServed(api.obj("b", "newer").copy(partsVersion = 9))
        engine.edit("cal", "b", OutboxOp.Kind.DELETE, "e-b", null)
        engine.push()
        assertEquals(listOf(7L, null), api.deletedParts)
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
        val e = SyncEngine(failing, store, { Verdict.Good }, { _, _ -> null }, { unlocked }, nothingLate)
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
        assertFalse(SyncEngine(cut, store, { Verdict.Good }, { _, _ -> null }, { unlocked }, nothingLate).pull("cal"))
        assertTrue(store.restoring("cal") && api.pulled.isEmpty(), "the feed was read without the list's objects")
        api.fetched.clear()
        assertTrue(engine.pull("cal"))
        assertEquals(listOf("b"), api.fetched)
        assertEquals("t0", store.syncToken("cal"))
    }

    /** The app starts with "bad" damaged, "gone" damaged and deleted on the server, and "good" fine. */
    private fun damage() {
        for (n in listOf("good", "bad", "gone")) store.putServed(api.obj(n))
        store.markVerified("cal", "good", "e-good")
        store.setSyncToken("cal", "t5")
        store.enqueue("cal", "queued", OutboxOp.Kind.PUT, null, "x".toByteArray())
        store.broken += setOf("cal" to "bad", "cal" to "gone")
        store.checked.clear()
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
        assertTrue(store.broken.none { it in store.rows })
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

    @Test
    fun aFetchThatReadAnOlderVersionBeforeASaveDoesNotOverwriteTheNewerRow() {
        val base = api.obj("a", "e0")
        val older = api.obj("a", "e1")
        val saved = api.obj("a", "e2")
        store.putServed(base)
        store.setSyncToken("cal", "t0")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        var calls = 0
        val racingApi = object : SyncApi by api {
            override fun getObject(calendar: String, name: String): ApiResult<ServerObject> {
                calls++
                if (calls == 1) {
                    // Save commits e2 to the local store while the first sync read returns older e1.
                    store.replace(calendar, name, "e0", saved)
                    return ApiResult.Ok(older)
                }
                return ApiResult.Ok(saved)
            }
        }
        val racingEngine = SyncEngine(racingApi, store, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate)
        assertTrue(racingEngine.pull("cal"))
        assertEquals(2, calls)
        assertEquals("e2", store.get("cal", "a")!!.obj.etag)
        assertEquals("t1", store.syncToken("cal"))
    }

    @Test
    fun aFetchThatRacedWithASaveReReadsAndAppliesANewerServerVersion() {
        val base = api.obj("a", "e0")
        val saved = api.obj("a", "e2")
        val newer = api.obj("a", "e3")
        store.putServed(base)
        store.setSyncToken("cal", "t0")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        var calls = 0
        val racingApi = object : SyncApi by api {
            override fun getObject(calendar: String, name: String): ApiResult<ServerObject> {
                calls++
                if (calls == 1) store.replace(calendar, name, "e0", saved)
                return ApiResult.Ok(newer)
            }
        }
        val racingEngine = SyncEngine(racingApi, store, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate)
        assertTrue(racingEngine.pull("cal"))
        assertEquals(2, calls)
        assertEquals("e3", store.get("cal", "a")!!.obj.etag)
        assertEquals("t1", store.syncToken("cal"))
    }

    @Test
    fun aFetchThatKeepsRacingLeavesTheSyncTokenUnchanged() {
        val base = api.obj("a", "e0")
        val older = api.obj("a", "e1")
        val saved1 = api.obj("a", "e2")
        val saved2 = api.obj("a", "e3")
        store.putServed(base)
        store.setSyncToken("cal", "t0")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        var calls = 0
        val racingApi = object : SyncApi by api {
            override fun getObject(calendar: String, name: String): ApiResult<ServerObject> {
                calls++
                if (calls == 1) store.replace(calendar, name, "e0", saved1)
                if (calls == 2) store.replace(calendar, name, "e2", saved2)
                return ApiResult.Ok(older)
            }
        }
        val racingEngine = SyncEngine(racingApi, store, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate)
        assertFalse(racingEngine.pull("cal"))
        assertEquals("e3", store.get("cal", "a")!!.obj.etag)
        assertEquals("t0", store.syncToken("cal"))
    }

    @Test
    fun aStaleNotFoundFetchDoesNotDeleteANewlySavedRow() {
        val saved = api.obj("new", "e1")
        store.setSyncToken("cal", "t0")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "new", false)), "t1", false))
        var calls = 0
        val racingApi = object : SyncApi by api {
            override fun getObject(calendar: String, name: String): ApiResult<ServerObject> {
                calls++
                if (calls == 1) {
                    store.replace(calendar, name, null, saved)
                    return ApiResult.Failed(404)
                }
                return ApiResult.Ok(saved)
            }
        }
        val racingEngine = SyncEngine(racingApi, store, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate)
        assertTrue(racingEngine.pull("cal"))
        assertEquals("e1", store.get("cal", "new")!!.obj.etag)
    }
}
