package org.kysecurity.calendar.sync

import androidx.work.ListenableWorker
import androidx.work.NetworkType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.session.SessionState
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.FakeApi
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.calendar
import org.kysecurity.calendar.core.sync.MemoryStore
import org.kysecurity.calendar.core.sync.SyncEngine
import org.kysecurity.calendar.core.sync.SyncRunner
import org.kysecurity.calendar.core.sync.nothingLate
import org.kysecurity.calendar.core.sync.Verdict
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SyncSchedulingTest {
    @Test
    fun periodicIsEveryHourOnANetwork() {
        val spec = SyncScheduling.periodicRequest().workSpec
        assertEquals(TimeUnit.HOURS.toMillis(1), spec.intervalDuration)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    fun anUpdateKeepsTheCheckWhileAnAccountIsHere() {
        for (state in listOf(SessionState.Active, SessionState.Paused(expired = true), SessionState.Ending, SessionState.Unreadable)) {
            assertTrue(SyncScheduling.isKept(state), "$state")
        }
        assertFalse(SyncScheduling.isKept(SessionState.SignedOut()))
    }

    @Test
    fun aWakeIsExpeditedOnANetwork() {
        val spec = SyncScheduling.wakeRequest().workSpec
        assertTrue(spec.expedited, "a wake sync is not expedited")
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    fun retriesAreBounded() {
        assertEquals(ListenableWorker.Result.retry(), SyncScheduling.workerResult(SyncRunner.Outcome.Retry, 0))
        assertEquals(ListenableWorker.Result.success(), SyncScheduling.workerResult(SyncRunner.Outcome.Retry, SyncScheduling.MAX_ATTEMPTS - 1))
        assertEquals(ListenableWorker.Result.success(), SyncScheduling.workerResult(SyncRunner.Outcome.SignedOut, 0))
        assertEquals(ListenableWorker.Result.success(), SyncScheduling.workerResult(SyncRunner.Outcome.Done, 0))
    }

    @Test
    fun theForegroundLoopSyncsOnOpenAndThenOnItsInterval() = runBlocking {
        val api = FakeApi()
        val runner = runner(api)
        api.calendarList = ApiResult.Ok(listOf(calendar("cal")))
        runCatching { withTimeout(250) { SyncScheduling.foregroundLoop(host { runner }, intervalMs = 100) } }
        assertTrue(api.pulled.size in 2..4, "passes in 250 ms at a 100 ms interval: ${api.pulled.size}")
    }

    @Test
    fun theForegroundLoopStopsWhenSignedOut() = runBlocking {
        val api = FakeApi()
        val runner = runner(api)
        api.calendarList = ApiResult.Failed(401, "session_expired")
        withTimeout(1_000) { SyncScheduling.foregroundLoop(host { runner }, intervalMs = 10) } // returns, not times out
    }

    @Test
    fun aPassThatThrowsDoesNotEndTheForegroundLoop() = runBlocking {
        val calls = AtomicInteger()
        val api = object : SyncApi by FakeApi() {
            override fun calendars(): ApiResult<List<ServerCalendar>> {
                calls.incrementAndGet()
                throw IllegalStateException("store failure")
            }
        }
        val runner = runner(api)
        val loop = launch { SyncScheduling.foregroundLoop(host { runner }, intervalMs = 10) }
        // Waits for the passes, not for a fixed time: a busy machine is slow, not wrong.
        withTimeout(20_000) { while (calls.get() < 3) delay(10) }
        assertTrue(loop.isActive, "the loop ended")
        loop.cancel()
    }

    private var askedAfterEnd = 0
    private var checked = 0
    private var replanned = 0

    private fun host(signedIn: Boolean = true, removed: Boolean = false, open: () -> SyncRunner?) = object : SyncHost {
        override fun syncRunner() = open()
        override fun signedIn() = signedIn && !(removed && checked > 0)
        override fun checkSession() {
            checked++
        }
        override fun askAfterEnd() {
            askedAfterEnd++
        }
        override fun replanReminders() {
            replanned++
        }
    }

    @Test
    fun remindersAreWorkedOutAgainAfterEveryPass() = runBlocking {
        val failing = object : SyncApi by FakeApi() {
            override fun calendars(): ApiResult<List<ServerCalendar>> = throw IllegalStateException("store failure")
        }
        val out = FakeApi().apply { calendarList = ApiResult.Failed(401, "session_expired") }
        val hosts = listOf(host { runner(FakeApi()) }, host { runner(out) }, host { runner(failing) }, host { null }, host(signedIn = false) { null })
        for ((i, host) in hosts.withIndex()) {
            replanned = 0
            runCatching { withTimeout(200) { SyncScheduling.foregroundLoop(host, intervalMs = 60_000) } }
            assertTrue(replanned > 0, "host $i")
        }
    }

    @Test
    fun aStoreThatDoesNotOpenIsScheduledAndTriedAgain() = runBlocking {
        val api = FakeApi()
        var tries = 0
        var scheduled = 0
        val closed = host { if (++tries < 4) null else runner(api) }
        val loop = launch { SyncScheduling.foregroundLoop(closed, { scheduled++ }, intervalMs = 10) }
        withTimeout(20_000) { while (api.pulled.isEmpty()) delay(10) }
        loop.cancel()
        assertEquals(1, scheduled)
        assertEquals(4, tries, "an open runner was opened again")
        checked = 0
        assertEquals(SyncRunner.Outcome.Retry, SyncScheduling.pass(host { null }, null))
        assertEquals(1, checked, "the server wasn't asked about the account")
        checked = 0
        assertEquals(SyncRunner.Outcome.SignedOut, SyncScheduling.pass(host(removed = true) { null }, null))
    }

    @Test
    fun signedOutNothingRunsOrIsScheduled() = runBlocking {
        var scheduled = 0
        withTimeout(1_000) { SyncScheduling.foregroundLoop(host(signedIn = false) { null }, { scheduled++ }, intervalMs = 10) }
        assertEquals(0, scheduled)
        assertEquals(1, askedAfterEnd, "opening the app didn't ask")
        assertEquals(SyncRunner.Outcome.SignedOut, SyncScheduling.pass(host(signedIn = false) { null }, null))
        assertEquals(2, askedAfterEnd, "the background job didn't ask")
        SyncScheduling.pass(host { null }, null)
        assertEquals(2, askedAfterEnd, "asked while signed in")
    }

    private fun runner(api: SyncApi) = MemoryStore().let { SyncRunner(api, SyncEngine(api, it, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate), it) }
}
