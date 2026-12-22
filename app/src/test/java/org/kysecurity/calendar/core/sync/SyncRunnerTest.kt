package org.kysecurity.calendar.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SyncRunnerTest {
    private val store = MemoryStore()
    private val api = FakeApi()
    private var unlocked = true
    private val engine = SyncEngine(api, store, { true }, { _, _ -> null }, { unlocked })
    private val runner = SyncRunner(api, engine, store)

    @Test
    fun aPassPullsEveryCalendarVerifiesAndNeverWrites() {
        api.calendarList = ApiResult.Ok(listOf(calendar("cal"), calendar("team")))
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        store.enqueue("cal", "queued", OutboxOp.Kind.PUT, null, "x".toByteArray())
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(listOf("cal", "team"), api.pulled)
        assertTrue(store.get("cal", "a")!!.verified, "an unlocked pass left a row unverified")
        assertTrue(api.writes.isEmpty(), "a pull-and-verify pass wrote: ${api.writes}")
        assertEquals(listOf("queued"), store.outbox().map { it.name })
    }

    @Test
    fun onlyTheAccountsOwnLiveCalendarsArePulledAndAllAreRemembered() {
        val listed = listOf(
            calendar("mine"), calendar("shared", role = "reader"), calendar("team", kind = "group"), calendar("old", archived = true),
        )
        api.calendarList = ApiResult.Ok(listed)
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(listOf("mine"), api.pulled)
        assertTrue(api.chainReads.none { "shared" in it || "team" in it || "old" in it }, "${api.chainReads}")
        assertEquals(listed, store.calendars())
    }

    @Test
    fun aCalendarTheServerStopsListingKeepsItsData() {
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        api.chains[ChainKind.CALENDAR to "cal"] = records(1L..2L)
        runner.run()
        api.calendarList = ApiResult.Ok(emptyList())
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertTrue(store.calendars().isEmpty())
        assertTrue(store.get("cal", "a") != null && store.chain(ChainKind.CALENDAR, "cal").size == 2, "an unlisted calendar lost its data")
    }

    @Test
    fun aFailedKeyReadStillPullsObjectsAndRetries() {
        api.wrapList = ApiResult.Failed(503)
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        assertEquals(listOf("cal"), api.pulled)
    }

    @Test
    fun aLockedPassPullsButVerifiesNothing() {
        unlocked = false
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(false, store.get("cal", "a")!!.verified)
    }

    @Test
    fun failuresMapToRetryOrSignedOut() {
        api.calendarList = ApiResult.Failed(401, "session_expired")
        assertEquals(SyncRunner.Outcome.SignedOut, runner.run())
        api.calendarList = ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT)
        assertEquals(SyncRunner.Outcome.SignedOut, runner.run())
        // A plain refusal, or a revocation nothing has confirmed, is tried again.
        for (answer in listOf(ApiResult.Failed(401), ApiResult.Failed(401, "session_revoked"), ApiResult.Failed(403), ApiResult.Failed(403, "device_revoked"))) {
            api.calendarList = answer
            assertEquals(SyncRunner.Outcome.Retry, runner.run(), "$answer")
        }
        assertTrue(api.pulled.isEmpty(), "a signed-out pass pulled")
        api.calendarList = ApiResult.Unreachable
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        api.calendarList = ApiResult.Failed(503, "unavailable")
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        // One calendar failing still pulls the others, and the pass is retried.
        api.calendarList = ApiResult.Ok(listOf(calendar("cal"), calendar("team")))
        api.pages += ApiResult.Failed(503)
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        assertEquals(listOf("cal", "team"), api.pulled)
    }

    @Test
    fun passesNeverOverlap() {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        var calls = 0
        val slow = object : SyncApi by api {
            override fun calendars(): ApiResult<List<ServerCalendar>> {
                if (calls++ > 0) return api.calendars()
                inside.countDown()
                release.await(5, TimeUnit.SECONDS)
                return ApiResult.Ok(emptyList())
            }
        }
        val shared = SyncRunner(slow, engine, store)
        val first = thread { shared.run() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        api.calendarList = ApiResult.Ok(listOf(calendar("cal")))
        val second = thread { shared.run() }
        second.join(500)
        val overlapped = api.pulled.isNotEmpty()
        release.countDown()
        first.join()
        second.join()
        assertTrue(!overlapped, "a second pass ran while the first was in progress")
        assertTrue(api.pulled.isEmpty(), "a pass that found another running waited and then ran")
    }
}
