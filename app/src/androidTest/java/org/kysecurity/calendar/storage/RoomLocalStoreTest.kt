package org.kysecurity.calendar.storage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ChainRecord
import org.kysecurity.calendar.core.sync.OutboxOp
import org.kysecurity.calendar.core.sync.PinSeal
import org.kysecurity.calendar.core.sync.RowSeal
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.WorkerKey

/** The Room store holds the LocalStore contract the sync engine relies on (design §5.1, §5.2). */
@RunWith(AndroidJUnit4::class)
class RoomLocalStoreTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CalendarDatabase::class.java).build()
    private val store = RoomLocalStore(db.dao(), RowSeal(ByteArray(32) { 7 }))

    @After
    fun close() = db.close()

    private fun obj(name: String, etag: String) = ServerObject("cal", name, etag, 1, "skel", byteArrayOf(1, 2), "u-$name", "VEVENT", listOf(WorkerKey("w", 3, byteArrayOf(9))))

    @Test
    fun rowsAreKeptAsServedAndVerifiedOnlyForTheirEtag() {
        store.putServed(obj("a", "e1"))
        assertFalse(store.get("cal", "a")!!.verified)
        store.markVerified("cal", "a", "other")
        assertFalse("verified a different version", store.get("cal", "a")!!.verified)
        store.markVerified("cal", "a", "e1")
        assertTrue(store.get("cal", "a")!!.verified)
        store.putServed(obj("a", "e2"))
        assertFalse("a new version kept the old verification", store.get("cal", "a")!!.verified)
        assertEquals(listOf("e2"), store.unverified().map { it.etag })
    }

    @Test
    fun whatOpeningNeedsReadsBack() {
        store.putServed(obj("a", "e1"))
        val got = store.get("cal", "a")!!.obj
        assertEquals("u-a" to "VEVENT", got.uid to got.component)
        assertEquals("w" to 3L, got.workerKeys.single().let { it.id to it.keyVersion })
        assertArrayEquals(byteArrayOf(9), got.workerKeys.single().wrapped)

        store.appendChain(ChainKind.PINS, null, listOf(ChainRecord(1, byteArrayOf(1), PinSeal(byteArrayOf(2), 4))))
        store.appendChain(ChainKind.CALENDAR, "cal", listOf(ChainRecord(1, byteArrayOf(5)), ChainRecord(2, byteArrayOf(6))))
        store.appendChain(ChainKind.CALENDAR, "cal", listOf(ChainRecord(2, byteArrayOf(7))))
        assertEquals(2L, store.chainHead(ChainKind.CALENDAR, "cal"))
        assertEquals(0L, store.chainHead(ChainKind.CALENDAR, "other"))
        assertArrayEquals("a stored record was replaced", byteArrayOf(6), store.chain(ChainKind.CALENDAR, "cal")[1].record)
        assertEquals(4L, store.chain(ChainKind.PINS, null).single().seal!!.accountKeyVersion)

        store.putWraps(listOf(CalendarWrap("cal", 1, byteArrayOf(1), byteArrayOf(2), former = false)))
        store.putWraps(listOf(CalendarWrap("cal", 1, byteArrayOf(1), byteArrayOf(2), former = true)))
        assertTrue(store.wraps("cal").single().former)
        store.putWraps(emptyList())
        assertEquals("a wrap the server doesn't list was given out", emptyList<CalendarWrap>(), store.wraps("cal"))
    }

    @Test
    fun anUnlistedCalendarKeepsItsRows() {
        val cal = ServerCalendar("cal", "personal", "owner", "#112233", listOf("VEVENT"), byteArrayOf(1), rotateRequired = false, subscribed = false, archived = false)
        store.putCalendars(listOf(cal, cal.copy(id = "b", sealedMetadata = null)))
        assertEquals(listOf("b", "cal"), store.calendars().map { it.id })
        assertEquals(listOf("VEVENT"), store.calendars()[1].components)
        store.putServed(obj("a", "e1"))
        store.putCalendars(emptyList())
        assertTrue(store.calendars().isEmpty())
        assertTrue(store.get("cal", "a") != null)
    }

    @Test
    fun nothingReadableAboutAnEventReachesTheFiles() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = CalendarDatabase.PREFIX + "seal-test"
        context.deleteDatabase("$name.db")
        val key = KeystoreSealedFile(context, "store_key_test")
        key.delete()
        val onDisk = CalendarDatabase.open(context, "seal-test")!!
        try {
            val sealed = RoomLocalStore(onDisk.dao(), RowSeal.load(key) { true })
            val secret = ServerObject("cal", "MARK-name", "e1", 1, "MARK-skeleton", byteArrayOf(1), "MARK-uid", "VEVENT", listOf(WorkerKey("MARK-worker", 1, byteArrayOf(9))))
            sealed.putServed(secret)
            sealed.putServed(secret.copy(name = "MARK-other"))
            sealed.quarantine(secret.copy(name = "MARK-other"))
            sealed.enqueue("cal", "MARK-queued", OutboxOp.Kind.PUT, null, "MARK-body".toByteArray())
            val files = context.getDatabasePath("$name.db").parentFile!!.listFiles { f -> f.name.startsWith(name) }!!
            assertTrue("the write isn't on disk", files.sumOf { it.length() } > 0 && files.any { "cal" in it.readBytes().toString(Charsets.ISO_8859_1) })
            for (f in files) assertFalse(f.name, "MARK" in f.readBytes().toString(Charsets.ISO_8859_1))
            // The key reads back.
            assertEquals("MARK-uid", RoomLocalStore(onDisk.dao(), RowSeal.load(key) { false }).get("cal", "MARK-name")!!.obj.uid)
        } finally {
            onDisk.close()
            context.deleteDatabase("$name.db")
            key.delete()
        }
    }

    @Test
    fun quarantineHidesTheRowForThatVersion() {
        store.putServed(obj("bad", "e1"))
        store.quarantine(obj("bad", "e1"))
        assertNull(store.get("cal", "bad"))
        assertTrue(store.isQuarantined("cal", "bad", "e1"))
        assertFalse(store.isQuarantined("cal", "bad", "e2"))
    }

    @Test
    fun quarantineKeepsANewerVersion() {
        store.putServed(obj("x", "old"))
        val failed = store.unverified().single()
        store.putServed(obj("x", "new")) // a pull stored a newer version meanwhile
        store.quarantine(failed)
        assertEquals("new", store.get("cal", "x")!!.obj.etag)
        assertTrue(store.isQuarantined("cal", "x", "old"))
    }

    @Test
    fun aWriteOfThisPhonesOwnReplacesOnlyTheVersionItWasMadeFrom() {
        val (one, two, three) = listOf("1", "2", "3").map { it.repeat(64) }
        store.replace("cal", "a", null, obj("a", one))
        assertEquals(one, store.get("cal", "a")!!.obj.etag)
        store.replace("cal", "a", null, obj("a", three))
        store.replace("cal", "a", two, null)
        assertEquals(one, store.get("cal", "a")!!.obj.etag)
        store.markVerified("cal", "a", one)
        store.replace("cal", "a", one, obj("a", two))
        assertEquals(two to false, store.get("cal", "a")!!.let { it.obj.etag to it.verified })
        store.replace("cal", "a", two, null)
        assertNull(store.get("cal", "a"))
    }

    @Test
    fun theOutboxKeepsItsOrder() {
        val a = store.enqueue("cal", "a", OutboxOp.Kind.PUT, null, byteArrayOf(1))
        val b = store.enqueue("cal", "b", OutboxOp.Kind.DELETE, "e", null)
        val c = store.enqueue("cal", "c", OutboxOp.Kind.PUT, "e", byteArrayOf(3))
        assertTrue(a < b && b < c)
        store.replaceOp(store.outbox().first().copy(ifMatch = "rebased"))
        assertEquals(listOf("a", "b", "c"), store.outbox().map { it.name })
        assertEquals("rebased", store.outbox().first().ifMatch)
        store.dropOp(b)
        assertEquals(listOf("a", "c"), store.outbox().map { it.name })
        assertTrue(store.enqueue("cal", "d", OutboxOp.Kind.DELETE, null, null) > c)
    }

    @Test
    fun startingOverMarksTheRowsOfOneCalendarUntilTheyAreReadAgain() {
        store.setSyncToken("cal", "t1")
        assertEquals("t1", store.syncToken("cal"))
        assertNull(store.syncToken("other"))
        for (n in listOf("a", "b", "c")) store.putServed(obj(n, "e1"))
        store.markVerified("cal", "a", "e1")
        store.putServed(ServerObject("other", "x", "e", 1, "s", byteArrayOf(), "u", "VEVENT"))
        assertFalse(store.restoring("cal") || store.get("cal", "a")!!.stale)

        store.startOver("cal", "t2")
        assertEquals("t2", store.syncToken("cal"))
        assertTrue(store.restoring("cal"))
        assertFalse(store.restoring("other") || store.get("other", "x")!!.stale)
        assertTrue(listOf("a", "b", "c").all { store.get("cal", it)!!.stale })
        assertEquals("a marked row went out of sight", listOf("a"), store.verified("cal").map { it.name })

        store.markCurrent("cal", "a")
        store.putServed(obj("b", "e2"))
        assertEquals(listOf(false, false, true), listOf("a", "b", "c").map { store.get("cal", it)!!.stale })
        assertTrue(store.get("cal", "a")!!.verified)

        store.setSyncToken("cal", "t3")
        assertTrue("a page of the feed ended it", store.restoring("cal"))
        val queued = store.enqueue("cal", "c", OutboxOp.Kind.PUT, "e1", byteArrayOf(1))
        store.readToEnd("cal", "t4", 0)
        assertFalse(store.restoring("cal"))
        assertEquals("t4", store.syncToken("cal"))
        assertEquals(listOf(queued), store.outbox().map { it.seq })
        assertNull(store.get("cal", "c"))
        assertTrue(store.get("other", "x") != null)
    }

    @Test
    fun theEndOfAReadingIsKeptWholeOrNotAtAll() {
        store.startOver("cal", "t1")
        store.putServed(obj("a", "e1"))
        store.startOver("cal", "t2")
        val sql = db.openHelper.writableDatabase
        // The newest key is written last.
        sql.execSQL("CREATE TRIGGER stop BEFORE UPDATE OF newestKey ON sync_state BEGIN SELECT RAISE(ABORT, 'stopped'); END")
        assertTrue(runCatching { store.readToEnd("cal", "t3", 2) }.isFailure)
        assertEquals(listOf<Any?>("t2", 0L, true), listOf(store.syncToken("cal"), store.newestKey("cal"), store.restoring("cal")))
        assertTrue(store.get("cal", "a")!!.stale)

        sql.execSQL("DROP TRIGGER stop")
        store.readToEnd("cal", "t3", 2)
        assertEquals(listOf<Any?>("t3", 2L, false), listOf(store.syncToken("cal"), store.newestKey("cal"), store.restoring("cal")))
        assertNull(store.get("cal", "a"))
        store.readToEnd("cal", "t4", 1)
        assertEquals("an older key took its place", 2L, store.newestKey("cal"))
    }

    @Test
    fun aCalendarsVerifiedRowsAreTheOnlyOnesAViewGets() {
        store.putServed(obj("a", "e1"))
        store.markVerified("cal", "a", "e1")
        store.putServed(obj("b", "e1")) // not verified
        store.putServed(ServerObject("other", "c", "e1", 1, "skel", byteArrayOf(1), "u", "VEVENT"))
        store.markVerified("other", "c", "e1")
        store.putServed(obj("q", "e1"))
        store.markVerified("cal", "q", "e1")
        store.quarantine(obj("q", "e1"))
        assertEquals(listOf("a"), store.verified("cal").map { it.name })
    }

    @Test
    fun everyRowOfACalendarComesOnceWithoutItsSealedCopy() {
        val names = (1..205).map { "n$it" }
        store.setSyncToken("cal", "t1")
        for (n in names) store.putServed(obj(n, "e1"))
        store.markVerified("cal", "n7", "e1")
        store.putServed(ServerObject("other", "x", "e", 1, "s", byteArrayOf(1), "u", "VEVENT"))
        db.openHelper.writableDatabase.execSQL("UPDATE objects SET details = x'01' WHERE nameId = ?", arrayOf(RowSeal(ByteArray(32) { 7 }).nameId("cal", "n3")))
        val seen = mutableListOf<ServerObject>()
        store.eachWithoutSealed("cal", seen::add)
        assertEquals((names - "n3").sorted(), seen.map { it.name }.sorted())
        assertTrue(seen.all { it.sealed.isEmpty() })
        assertTrue(store.restoring("cal"))
    }

    @Test
    fun damagedRowsAreFoundAndOnlyListedNamesAreKept() {
        for (n in listOf("a", "b", "c")) store.putServed(obj(n, "e1"))
        store.putServed(ServerObject("other", "x", "e", 1, "s", byteArrayOf(), "u", "VEVENT"))
        for (c in listOf("cal", "other")) store.setSyncToken(c, "t1")
        for (c in listOf("cal", "other")) store.checkRows(c)
        assertFalse(store.restoring("cal") || store.restoring("other"))
        db.openHelper.writableDatabase.execSQL("UPDATE objects SET details = x'01' WHERE nameId = ?", arrayOf(RowSeal(ByteArray(32) { 7 }).nameId("cal", "b")))
        store.checkRows("cal")
        assertFalse("every row was opened again", store.restoring("cal"))
        assertNull(store.get("cal", "b"))
        assertTrue(store.restoring("cal"))
        assertFalse(store.restoring("other"))
        store.setSyncToken("cal", "t2")
        assertTrue("a page of the feed took the mark away", store.restoring("cal"))
        store.markUnlisted("cal", setOf("a"))
        assertTrue(store.restoring("cal"))
        assertEquals(listOf(false, true), listOf("a", "c").map { store.get("cal", it)!!.stale })
        store.readToEnd("cal", "t3", 0)
        assertEquals(listOf("a", "x"), store.unverified().map { it.name }.sorted())
        assertFalse(store.restoring("cal"))
        // Another start of the app looks through every row.
        db.openHelper.writableDatabase.execSQL("UPDATE objects SET details = x'01' WHERE calendar = 'cal'")
        RoomLocalStore(db.dao(), RowSeal(ByteArray(32) { 7 })).checkRows("cal")
        assertTrue(store.restoring("cal"))
        assertFalse(store.restoring("other"))
    }

    @Test
    fun queuedWritesCannotTradePlacesOnDisk() {
        store.enqueue("cal", "a", OutboxOp.Kind.PUT, null, byteArrayOf(1))
        store.enqueue("cal", "b", OutboxOp.Kind.PUT, null, byteArrayOf(2))
        db.openHelper.writableDatabase.apply {
            execSQL("UPDATE outbox SET seq = 9 WHERE seq = 1")
            execSQL("UPDATE outbox SET seq = 1 WHERE seq = 2")
        }
        assertTrue(runCatching { store.outbox() }.isFailure)
    }
}
