package org.kysecurity.calendar.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.session.EndedException
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.HostedSession
import org.kysecurity.calendar.core.session.MemoryFile
import org.kysecurity.calendar.core.session.MemoryMark
import org.kysecurity.calendar.core.session.PhoneTime
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.session.localData
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The same account signs in again: its calendars sync again, without an app restart. */
class OpenSyncTest {
    private val api = FakeApi()
    private val rows = MemoryStore()

    /** Stores opened and not closed yet. */
    private val opened = mutableListOf<Long>()
    @Volatile private var beforeRead: () -> Unit = {}
    private val keeper = SessionKeeper(
        "https://calendar.example", MemoryFile(), MemoryMark(), MemoryMark(), MemoryMark(), MemoryMark(),
        data = localData(any = { false }, wipeAll = {}) {},
        logout = { true },
        generation = Generation(waitMs = 300),
        tellLimitMs = 300,
    ) { PhoneTime(1_000, 1_000, 1) }

    @Volatile private var keyReadable = true
    private var phoneLocked = false
    private var now = 5_000L

    private val sync: OpenSync = OpenSync(keeper, clock = { now }, telling = { !phoneLocked }) { _, generation ->
        if (!keyReadable) return@OpenSync null
        opened += generation
        var closed = false
        // As Room does: any use of a closed store throws.
        val db = object : LocalStore by rows {
            override fun syncToken(calendar: String): String? {
                beforeRead()
                check(!closed) { "the store is closed" }
                return rows.syncToken(calendar)
            }
        }
        val store = GenerationStore(db, keeper.generation, generation)
        val checked = keeper.checked(api)
        OpenSync.Opened(SyncRunner(checked, SyncEngine(checked, store, { Verdict.KeyMissing }, { _, _ -> null }, { false }, nothingLate), store, { store.current }), store) {
            closed = true
            opened -= generation
        }
    }

    private fun session(token: String) = HostedSession("https://calendar.example", token, "u1", "o1", "a".repeat(32))

    private fun assertSyncs(times: Int) {
        assertEquals(SyncRunner.Outcome.Done, sync.runner()!!.run())
        assertEquals(List(times) { "cal" }, api.pulled, "the pass pulled nothing")
        assertEquals(1, opened.size, "an old store is still open")
    }

    @Test
    fun aSignInCancelledWhileItWasSavedLeavesNoDeadRunnerBehind() {
        val first = session("t1")
        keeper.signedIn(first)
        assertSyncs(1)
        val old = sync.runner()!!
        assertSame(old, sync.runner(), "one sign-in has one runner")

        keeper.undo(first)
        assertNull(sync.runner())
        assertEquals(SyncRunner.Outcome.SignedOut, old.run())

        keeper.signedIn(session("t2"))
        assertNotSame(old, sync.runner())
        assertSyncs(2)
        assertEquals(SyncRunner.Outcome.SignedOut, old.run(), "the ended sign-in works again")
    }

    @Test
    fun theStoreIsTheSignedInAccountsAndEndsWithIt() {
        assertNull(sync.store())
        val first = session("t1")
        keeper.signedIn(first)
        val store = sync.store()!!
        assertSame(store, sync.store())
        sync.runner()
        assertEquals(1, opened.size, "the runner opened a second store")

        keeper.undo(first)
        assertNull(sync.store())
        assertThrows(EndedException::class.java) { store.setSyncToken("cal", "late") }
        assertThrows(EndedException::class.java) { store.readToEnd("cal", "late", 1) }
    }

    @Test
    fun aSessionThatExpiredSyncsAgainAfterTheNextSignIn() {
        keeper.signedIn(session("t1"))
        assertSyncs(1)
        val listed = api.calendarList
        api.calendarList = ApiResult.Failed(401, SessionKeeper.SESSION_EXPIRED)
        assertEquals(SyncRunner.Outcome.SignedOut, sync.runner()!!.run())
        assertNull(sync.runner())

        api.calendarList = listed
        keeper.signedIn(session("t2"))
        assertSyncs(2)
    }

    @Test
    fun aPassStillRunningWhenItsStoreIsClosedEndsAsSignedOut() {
        val reached = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val first = session("t1")
        keeper.signedIn(first)
        val old = sync.runner()!!
        beforeRead = {
            reached.countDown()
            goOn.await(5, TimeUnit.SECONDS)
        }
        var outcome: Result<SyncRunner.Outcome>? = null
        val pass = thread { outcome = runCatching { old.run() } }
        assertTrue(reached.await(5, TimeUnit.SECONDS))
        beforeRead = {}

        keeper.undo(first)
        keeper.signedIn(session("t2"))
        assertSyncs(1)
        goOn.countDown()
        pass.join(5_000)

        assertEquals(SyncRunner.Outcome.SignedOut, outcome?.getOrThrow())
        assertSyncs(2)
    }

    @Test
    fun aStoreThatCannotBeOpenedIsTriedAgain() {
        keeper.signedIn(session("t1"))
        keyReadable = false
        assertNull(sync.runner())
        keyReadable = true
        assertSyncs(1)
    }

    @Test
    fun onlyAStoreThatKeepsFailingIsReported() {
        fun failAfter(ms: Long): Boolean {
            now += ms
            assertNull(sync.runner())
            return sync.unopenable.value
        }
        val first = session("t1")
        keeper.signedIn(first)
        keyReadable = false
        phoneLocked = true
        assertFalse(failAfter(0) || failAfter(60_000), "a locked phone was reported")
        phoneLocked = false
        assertFalse(failAfter(60_000), "one failure was reported")
        assertFalse(failAfter(10), "two failures in one moment were reported")
        assertTrue(failAfter(60_000))

        keyReadable = true
        assertSyncs(1)
        assertFalse(sync.unopenable.value, "it opens, and is still reported")

        keeper.undo(first)
        val second = session("t2")
        keeper.signedIn(second)
        keyReadable = false
        assertFalse(failAfter(0))
        assertTrue(failAfter(60_000))
        keeper.undo(second)
        assertFalse(failAfter(0), "reported while signed out")
    }
}
