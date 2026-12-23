package org.kysecurity.calendar.sync

import androidx.work.BackoffPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.FakeApi
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.calendar
import org.kysecurity.calendar.core.sync.MemoryStore
import org.kysecurity.calendar.core.sync.SyncEngine
import org.kysecurity.calendar.core.sync.SyncRunner
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SyncSchedulingTest {
    @Test
    fun periodicIsEverySixHoursOnANetwork() {
        val spec = SyncScheduling.periodicRequest().workSpec
        assertEquals(TimeUnit.HOURS.toMillis(6), spec.intervalDuration)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    fun aWakeIsExpeditedOnANetwork() {
        val spec = SyncScheduling.wakeRequest().workSpec
        assertTrue(spec.expedited, "a wake sync is not expedited")
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    fun aLogoutRetriesWithGrowingGapsOnANetwork() {
        val spec = SyncScheduling.logoutRequest().workSpec
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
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
        runCatching { withTimeout(250) { SyncScheduling.foregroundLoop(runner, intervalMs = 100) } }
        assertTrue(api.pulled.size in 2..4, "passes in 250 ms at a 100 ms interval: ${api.pulled.size}")
    }

    @Test
    fun theForegroundLoopStopsWhenSignedOut() = runBlocking {
        val api = FakeApi()
        val runner = runner(api)
        api.calendarList = ApiResult.Failed(401, "session_expired")
        withTimeout(1_000) { SyncScheduling.foregroundLoop(runner, intervalMs = 10) } // returns, not times out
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
        val loop = launch { SyncScheduling.foregroundLoop(runner, intervalMs = 10) }
        // Waits for the passes, not for a fixed time: a busy machine is slow, not wrong.
        withTimeout(20_000) { while (calls.get() < 3) delay(10) }
        assertTrue(loop.isActive, "the loop ended")
        loop.cancel()
    }

    private fun runner(api: SyncApi) = MemoryStore().let { SyncRunner(api, SyncEngine(api, it, { true }, { _, _ -> null }, { true }), it) }
}
