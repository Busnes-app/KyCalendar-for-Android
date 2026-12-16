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
    private val runner = SyncRunner(api, engine)

    @Test
    fun aPassPullsEveryCalendarVerifiesAndNeverWrites() {
        api.calendarList = ApiResult.Ok(listOf("cal", "team"))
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
        api.calendarList = ApiResult.Failed(403, "device_revoked")
        assertEquals(SyncRunner.Outcome.SignedOut, runner.run())
        assertTrue(api.pulled.isEmpty(), "a signed-out pass pulled")
        api.calendarList = ApiResult.Unreachable
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        api.calendarList = ApiResult.Failed(503, "unavailable")
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        // One calendar failing still pulls the others, and the pass is retried.
        api.calendarList = ApiResult.Ok(listOf("cal", "team"))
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
            override fun calendars(): ApiResult<List<String>> {
                if (calls++ > 0) return api.calendars()
                inside.countDown()
                release.await(5, TimeUnit.SECONDS)
                return ApiResult.Ok(emptyList())
            }
        }
        val shared = SyncRunner(slow, engine)
        val first = thread { shared.run() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        api.calendarList = ApiResult.Ok(listOf("cal"))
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
