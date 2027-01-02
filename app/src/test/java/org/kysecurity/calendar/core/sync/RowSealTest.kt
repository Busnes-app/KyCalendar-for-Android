package org.kysecurity.calendar.core.sync

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.session.MemoryFile
import org.kysecurity.calendar.storage.CalendarDao
import org.kysecurity.calendar.storage.ObjectRow
import org.kysecurity.calendar.storage.OutboxRow
import org.kysecurity.calendar.storage.QuarantineRow
import org.kysecurity.calendar.storage.RoomLocalStore
import org.kysecurity.calendar.storage.SyncStateRow
import org.kysecurity.calendar.storage.WrapRow
import java.lang.reflect.Proxy

/** What the local store keeps readable about an event: nothing but its calendar, ETag and size. */
class RowSealTest {
    private val seal = RowSeal(ByteArray(32) { 7 })
    private val place = listOf("objects", "cal", "id", "e1")

    @Test
    fun `sealed bytes open only in their place, whole and under their key`() {
        val sealed = seal.seal("x".toByteArray(), place)
        assertArrayEquals("x".toByteArray(), seal.open(sealed, place))
        assertFalse(sealed.contentEquals(seal.seal("x".toByteArray(), place)), "the same bytes seal the same")
        val refused = mapOf(
            "another place" to { seal.open(sealed, listOf("objects", "cal", "id", "e2")) },
            "shifted fields" to { seal.open(sealed, listOf("objects", "ca", "lid", "e1")) },
            "another key" to { RowSeal(ByteArray(32) { 8 }).open(sealed, place) },
            "a changed byte" to { seal.open(sealed.copyOf().also { it[14] = (it[14] + 1).toByte() }, place) },
            "a cut blob" to { seal.open(sealed.copyOf(5), place) },
        )
        for ((what, open) in refused) assertTrue(runCatching(open).isFailure, what)
    }

    @Test
    fun `a name's stand-in is stable, and differs by calendar, name and key`() {
        val id = seal.nameId("cal", "a.ics")
        assertEquals(id, seal.nameId("cal", "a.ics"))
        assertEquals(4, setOf(id, seal.nameId("cal", "b.ics"), seal.nameId("cala", ".ics"), RowSeal(ByteArray(32) { 8 }).nameId("cal", "a.ics")).size)
    }

    @Test
    fun `a key is made once, and never for a store that has lost its own`() {
        val file = MemoryFile()
        assertTrue(runCatching { RowSeal.load(file) { false } }.isFailure)
        assertEquals(null, file.bytes, "a new key was made beside an old store")
        val first = RowSeal.load(file) { true }
        val again = RowSeal.load(file) { false }
        assertArrayEquals("x".toByteArray(), again.open(first.seal("x".toByteArray(), place), place))
        assertNotEquals(first.nameId("c", "n"), RowSeal.load(MemoryFile()) { true }.nameId("c", "n"), "two stores share a key")
    }

    @Test
    fun `a key that can't be read deletes nothing and is never replaced`() {
        val file = MemoryFile()
        RowSeal.load(file) { true }
        val good = file.bytes!!
        file.readFails = true
        assertTrue(runCatching { RowSeal.load(file) { true } }.exceptionOrNull()!!.message == "keystore")
        file.readFails = false
        for (bad in listOf("{}", good.decodeToString().replace("calendar-rows", "calendar-keys"), """{"v":1,"purpose":"calendar-rows","key":"AAAA"}""")) {
            file.bytes = bad.toByteArray()
            assertTrue(runCatching { RowSeal.load(file) { true } }.exceptionOrNull() is org.json.JSONException, bad)
            assertEquals(bad, file.bytes!!.decodeToString())
        }
        file.bytes = null
        file.writeFails = true
        assertTrue(runCatching { RowSeal.load(file) { true } }.isFailure, "a key that wasn't kept was used")
    }

    /** Room's DAO as three lists, holding rows exactly as they would go to disk. */
    private val objects = mutableListOf<ObjectRow>()
    private val quarantined = mutableListOf<QuarantineRow>()
    private val queued = mutableListOf<OutboxRow>()
    private var state: SyncStateRow? = SyncStateRow("cal", "t1")
    private var wraps = emptyList<WrapRow>()
    private val reads = mutableListOf<String>()
    private val dao = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CalendarDao::class.java)) { _, m, a ->
        reads += m.name
        when (m.name) {
            "putObject" -> { (a[0] as ObjectRow).let { new -> objects.removeAll { it.calendar == new.calendar && it.nameId == new.nameId }; objects += new }; Unit }
            "token" -> state?.token?.takeIf { a[0] == "cal" }
            "setToken" -> { state = state!!.copy(token = a[1] as String); Unit }
            "newestKey" -> state?.newestKey?.takeIf { a[0] == "cal" }
            "wraps" -> wraps
            "restoring" -> if (a[0] == "cal" && state?.restoring == true) 1 else 0
            "setRestoring" -> { if (a[0] == "cal") state = state?.copy(restoring = a[1] as Boolean); Unit }
            "markUnlisted" -> {
                objects.replaceAll { if (it.nameId in (a[1] as Set<*>)) it else it.copy(stale = true) }
                state = state!!.copy(restoring = true)
            }
            "readToEnd" -> {
                if (state!!.restoring) objects.removeAll { it.stale }
                state = SyncStateRow("cal", a[1] as String, newestKey = maxOf(state!!.newestKey, a[2] as Long))
            }
            "quarantine" -> { (a[0] as ObjectRow).let { quarantined += QuarantineRow(it.calendar, it.nameId, it.etag) }; Unit }
            "enqueue" -> {
                val seq = queued.size + 1L
                @Suppress("UNCHECKED_CAST")
                queued += OutboxRow(seq, a[0] as String, (a[1] as (Long) -> ByteArray)(seq))
                seq
            }
            "replaceOp" -> { queued.replaceAll { if (it.seq == (a[0] as OutboxRow).seq) a[0] as OutboxRow else it }; Unit }
            "detailRows" -> objects.filter { it.calendar == a[0] }
            "etag" -> objects.find { it.calendar == a[0] && it.nameId == a[1] }?.etag
            "replaceObject" -> {
                val cur = objects.find { it.calendar == a[0] && it.nameId == a[1] }?.etag
                if (cur != a[2]) {
                    false
                } else {
                    objects.removeAll { it.calendar == a[0] && it.nameId == a[1] }
                    (a[3] as? ObjectRow)?.let { objects += it }
                    true
                }
            }
            "objectRow" -> objects.find { it.calendar == a[0] && it.nameId == a[1] }
            "unverified" -> objects.toList()
            "verified" -> objects.filter { it.calendar == a[0] } // sealed alike, verified or not
            "quarantined" -> quarantined.count { it.nameId == a[1] && it.etag == a[2] }
            "outbox" -> queued.toList()
            else -> error(m.name)
        }
    } as CalendarDao
    private val store = RoomLocalStore(dao, seal)
    private fun obj(name: String) = ServerObject(
        "cal", name, "e1", 2, "MARK-skeleton", byteArrayOf(1), "MARK-uid", "MARK-VEVENT", listOf(WorkerKey("MARK-worker", 3, byteArrayOf(9))), late = listOf(4),
    )

    @Test
    fun `rows and queued writes hold nothing readable and read back whole`() {
        store.putServed(obj("MARK-a"))
        store.quarantine(obj("MARK-b"))
        store.enqueue("cal", "MARK-c", OutboxOp.Kind.PUT, "MARK-e", "MARK-body".toByteArray())
        store.enqueue("cal", "MARK-d", OutboxOp.Kind.DELETE, null, null)
        val disk = objects.map { "$it" + it.details.toString(Charsets.ISO_8859_1) } + quarantined.map { "$it" } +
            queued.map { "$it" + it.details.toString(Charsets.ISO_8859_1) }
        assertEquals(4, disk.size)
        for (row in disk) assertFalse("MARK" in row, row)

        val got = store.get("cal", "MARK-a")!!.obj
        assertEquals(listOf("MARK-a", "e1", "MARK-skeleton", "MARK-uid", "MARK-VEVENT", "MARK-worker"), listOf(got.name, got.etag, got.skeleton, got.uid, got.component, got.workerKeys.single().id))
        assertEquals(2L to 3L, got.partsVersion to got.workerKeys.single().keyVersion)
        assertEquals(listOf(4), got.late)
        assertTrue(store.isQuarantined("cal", "MARK-b", "e1"))
        val (put, delete) = store.outbox()
        assertEquals(listOf("MARK-c", OutboxOp.Kind.PUT, "MARK-e", "MARK-body"), listOf(put.name, put.kind, put.ifMatch, put.body!!.decodeToString()))
        assertEquals(listOf("MARK-d", OutboxOp.Kind.DELETE, null, null), listOf(delete.name, delete.kind, delete.ifMatch, delete.body))
    }

    @Test
    fun `an entry not checked stays that, and one stored before there was a check counts as a first reading`() {
        store.putServed(obj("a").copy(late = null))
        assertEquals(null, store.get("cal", "a")!!.obj.late)
        val row = objects.single()
        val place = listOf("objects", "cal", row.nameId, row.etag)
        val before = org.json.JSONObject(String(seal.open(row.details, place))).apply { remove("late") }
        objects[0] = row.copy(details = seal.seal(before.toString().toByteArray(), place))
        assertEquals(emptyList<Int>(), store.get("cal", "a")!!.obj.late)
    }

    @Test
    fun `an entry of a version 4 store stays in sight, and what is added later under a replaced key is late`() {
        store.putServed(obj("a").copy(sealed = byteArrayOf(0x11)))
        val row = objects.single()
        val place = listOf("objects", "cal", row.nameId, row.etag)
        val before = org.json.JSONObject(String(seal.open(row.details, place))).apply { remove("late") }
        objects[0] = row.copy(details = seal.seal(before.toString().toByteArray(), place), verified = true)
        wraps = listOf(1L, 2L).map { WrapRow("cal", it, byteArrayOf(1), byteArrayOf(2), former = false, listed = true) }
        val engine = SyncEngine(api, store, { Verdict.Good }, { _, _ -> null }, { false }, lateBytes)
        fun late() = store.get("cal", "a")!!.obj.late

        // As a first reading of the same version would find it, before and after a pull that has nothing new.
        val first = lateBytes.of(byteArrayOf(0x11), byteArrayOf(), emptyList(), 0)
        assertEquals(first, late())
        assertTrue(engine.pull("cal"))
        assertEquals(first, late())
        assertTrue(objects.single().verified && api.fetched.isEmpty())
        assertEquals(2L, store.newestKey("cal"))

        api.objects["a"] = obj("a").copy(etag = "e2", sealed = byteArrayOf(0x11, 0x12))
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t2", false))
        assertTrue(engine.pull("cal"))
        assertEquals(listOf(1), late())
    }

    @Test
    fun `a row changed on disk is left out and the rest still show`() {
        store.putServed(obj("a"))
        store.putServed(obj("b"))
        objects[0] = objects[0].copy(etag = "e2") // passed off as another version
        assertEquals(listOf("b"), store.unverified().map { it.name })
        assertEquals(null, store.get("cal", "a"))
        objects[0] = objects[0].copy(details = byteArrayOf(1))
        assertEquals(listOf("b"), store.unverified().map { it.name })
    }

    private val api = FakeApi()
    private fun engine(store: LocalStore = this.store) = SyncEngine(api, store, { Verdict.KeyMissing }, { _, _ -> null }, { false }, nothingLate)
    private fun damage(row: Int) { objects[row] = objects[row].copy(details = byteArrayOf(1)) }

    @Test
    fun `a healthy calendar's rows are opened once, not at every pull`() {
        for (n in listOf("a", "b")) store.putServed(obj(n))
        assertTrue(engine().pull("cal"))
        assertEquals(1, reads.count { it == "detailRows" })
        reads.clear()
        repeat(3) { assertTrue(engine().pull("cal")) }
        assertEquals(setOf("wraps", "token", "restoring", "readToEnd"), reads.toSet(), "a pull read rows")
        assertTrue(api.listed.isEmpty() && api.fetched.isEmpty())
        // The app starts again.
        assertTrue(engine(RoomLocalStore(dao, seal)).pull("cal"))
        assertEquals(1, reads.count { it == "detailRows" })
    }

    @Test
    fun `a row damaged after the check is repaired once a read finds it`() {
        val finds = mapOf<String, (LocalStore) -> Unit>(
            "get" to { s -> assertEquals(null, s.get("cal", "a")) },
            "unverified" to { s -> assertEquals(listOf("b"), s.unverified().map { it.name }) },
            "verified" to { s -> assertEquals(listOf("b"), s.verified("cal").map { it.name }) },
            "a restart" to { s -> s.checkRows("cal") },
        )
        for ((what, find) in finds) {
            objects.clear()
            for (n in listOf("a", "b")) {
                store.putServed(obj(n))
                api.objects[n] = obj(n)
            }
            assertTrue(engine().pull("cal"), what)
            damage(0)
            find(if (what == "a restart") RoomLocalStore(dao, seal) else store)
            assertEquals(true, state?.restoring, "$what left no mark")
            api.fetched.clear()
            // The mark is on disk: the app may end before the next pull.
            assertTrue(engine(RoomLocalStore(dao, seal)).pull("cal"), what)
            assertEquals(listOf("a"), api.fetched, what)
            assertEquals(false, state?.restoring, what)
            assertEquals("a", store.get("cal", "a")?.obj?.name, what)
        }
    }

    @Test
    fun `the mark stays while the repair can't finish, and is written once`() {
        store.putServed(obj("a"))
        store.checkRows("cal")
        damage(0)
        repeat(3) { store.get("cal", "a") }
        assertEquals(1, reads.count { it == "setRestoring" })
        api.namePages += ApiResult.Unreachable
        assertFalse(engine().pull("cal"))
        assertEquals(true, state?.restoring)
    }

    @Test
    fun `a queued write that doesn't open stops the queue`() {
        store.enqueue("cal", "a", OutboxOp.Kind.PUT, null, byteArrayOf(1))
        queued[0] = queued[0].copy(calendar = "other")
        assertTrue(runCatching { store.outbox() }.isFailure)
    }

    @Test
    fun `queued writes can't trade places, and a replaced one keeps its own`() {
        store.enqueue("cal", "a", OutboxOp.Kind.PUT, null, byteArrayOf(1))
        store.enqueue("cal", "b", OutboxOp.Kind.PUT, null, byteArrayOf(2))
        store.replaceOp(store.outbox()[1].copy(ifMatch = "e9"))
        assertEquals(listOf(1L to null, 2L to "e9"), store.outbox().map { it.seq to it.ifMatch })
        val (a, b) = queued.toList()
        queued[0] = a.copy(details = b.details)
        queued[1] = b.copy(details = a.details)
        assertTrue(runCatching { store.outbox() }.isFailure)
    }
}
