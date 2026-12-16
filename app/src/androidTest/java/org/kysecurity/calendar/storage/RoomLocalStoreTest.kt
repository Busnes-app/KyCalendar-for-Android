package org.kysecurity.calendar.storage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.sync.OutboxOp
import org.kysecurity.calendar.core.sync.ServerObject

/** The Room store holds the LocalStore contract the sync engine relies on (design §5.1, §5.2). */
@RunWith(AndroidJUnit4::class)
class RoomLocalStoreTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CalendarDatabase::class.java).build()
    private val store = RoomLocalStore(db.dao())

    @After
    fun close() = db.close()

    private fun obj(name: String, etag: String) = ServerObject("cal", name, etag, 1, "skel", byteArrayOf(1, 2))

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
    fun syncTokensAndClearing() {
        store.setSyncToken("cal", "t1")
        assertEquals("t1", store.syncToken("cal"))
        store.putServed(obj("a", "e1"))
        store.putServed(ServerObject("other", "x", "e", 1, "s", byteArrayOf()))
        store.clearCalendar("cal")
        store.setSyncToken("cal", null)
        assertNull(store.syncToken("cal"))
        assertNull(store.get("cal", "a"))
        assertTrue(store.get("other", "x") != null)
    }

    @Test
    fun aCalendarsVerifiedRowsAreTheOnlyOnesAViewGets() {
        store.putServed(obj("a", "e1"))
        store.markVerified("cal", "a", "e1")
        store.putServed(obj("b", "e1")) // not verified
        store.putServed(ServerObject("other", "c", "e1", 1, "skel", byteArrayOf(1)))
        store.markVerified("other", "c", "e1")
        store.putServed(obj("q", "e1"))
        store.markVerified("cal", "q", "e1")
        store.quarantine(obj("q", "e1"))
        assertEquals(listOf("a"), store.verified("cal").map { it.name })
    }
}
