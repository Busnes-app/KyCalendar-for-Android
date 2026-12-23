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
    fun `a key is made once, and stores without one are cleared first`() {
        val file = MemoryFile()
        var cleared = 0
        val first = RowSeal.load(file) { assertEquals(null, file.bytes, "the key came first"); cleared++ }
        assertEquals(1, cleared)
        val again = RowSeal.load(file) { cleared++ }
        assertEquals(1, cleared)
        assertArrayEquals("x".toByteArray(), again.open(first.seal("x".toByteArray(), place), place))
        assertNotEquals(first.nameId("c", "n"), RowSeal.load(MemoryFile()) {}.nameId("c", "n"), "two stores share a key")
    }

    @Test
    fun `a key that can't be read deletes nothing and is never replaced`() {
        val file = MemoryFile()
        RowSeal.load(file) {}
        val good = file.bytes!!
        file.readFails = true
        assertTrue(runCatching { RowSeal.load(file) { error("cleared") } }.exceptionOrNull()!!.message == "keystore")
        file.readFails = false
        for (bad in listOf("{}", good.decodeToString().replace("calendar-rows", "calendar-keys"), """{"v":1,"purpose":"calendar-rows","key":"AAAA"}""")) {
            file.bytes = bad.toByteArray()
            assertTrue(runCatching { RowSeal.load(file) { error("cleared") } }.exceptionOrNull() is org.json.JSONException, bad)
            assertEquals(bad, file.bytes!!.decodeToString())
        }
        file.bytes = null
        file.writeFails = true
        assertTrue(runCatching { RowSeal.load(file) {} }.isFailure, "a key that wasn't kept was used")
    }

    /** Room's DAO as three lists, holding rows exactly as they would go to disk. */
    private val objects = mutableListOf<ObjectRow>()
    private val quarantined = mutableListOf<QuarantineRow>()
    private val queued = mutableListOf<OutboxRow>()
    private val dao = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CalendarDao::class.java)) { _, m, a ->
        when (m.name) {
            "putObject" -> { objects += a[0] as ObjectRow; Unit }
            "quarantine" -> { (a[0] as ObjectRow).let { quarantined += QuarantineRow(it.calendar, it.nameId, it.etag) }; Unit }
            "enqueue" -> { queued += OutboxRow(1, a[0] as String, a[1] as ByteArray); 1L }
            "objectRow" -> objects.find { it.calendar == a[0] && it.nameId == a[1] }
            "unverified" -> objects.toList()
            "quarantined" -> quarantined.count { it.nameId == a[1] && it.etag == a[2] }
            "outbox" -> queued.toList()
            else -> error(m.name)
        }
    } as CalendarDao
    private val store = RoomLocalStore(dao, seal)
    private fun obj(name: String) = ServerObject(
        "cal", name, "e1", 2, "MARK-skeleton", byteArrayOf(1), "MARK-uid", "MARK-VEVENT", listOf(WorkerKey("MARK-worker", 3, byteArrayOf(9))),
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
        assertTrue(store.isQuarantined("cal", "MARK-b", "e1"))
        val (put, delete) = store.outbox()
        assertEquals(listOf("MARK-c", OutboxOp.Kind.PUT, "MARK-e", "MARK-body"), listOf(put.name, put.kind, put.ifMatch, put.body!!.decodeToString()))
        assertEquals(listOf("MARK-d", OutboxOp.Kind.DELETE, null, null), listOf(delete.name, delete.kind, delete.ifMatch, delete.body))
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

    @Test
    fun `a queued write that doesn't open stops the queue`() {
        store.enqueue("cal", "a", OutboxOp.Kind.PUT, null, byteArrayOf(1))
        queued[0] = queued[0].copy(calendar = "other")
        assertTrue(runCatching { store.outbox() }.isFailure)
    }
}
