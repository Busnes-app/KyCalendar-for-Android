package org.kysecurity.calendar.sync

import androidx.work.ListenableWorker
import androidx.work.NetworkType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.FakeApi
import org.kysecurity.calendar.core.sync.MemoryStore
import org.kysecurity.calendar.core.sync.SyncEngine
import org.kysecurity.calendar.core.sync.SyncRunner
import java.util.concurrent.TimeUnit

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
    fun retriesAreBounded() {
        assertEquals(ListenableWorker.Result.retry(), SyncScheduling.workerResult(SyncRunner.Outcome.Retry, 0))
        assertEquals(ListenableWorker.Result.success(), SyncScheduling.workerResult(SyncRunner.Outcome.Retry, SyncScheduling.MAX_ATTEMPTS - 1))
        assertEquals(ListenableWorker.Result.success(), SyncScheduling.workerResult(SyncRunner.Outcome.SignedOut, 0))
        assertEquals(ListenableWorker.Result.success(), SyncScheduling.workerResult(SyncRunner.Outcome.Done, 0))
    }

    @Test
    fun theForegroundLoopSyncsOnOpenAndThenOnItsInterval() = runBlocking {
        val api = FakeApi()
        val runner = SyncRunner(api, SyncEngine(api, MemoryStore(), { true }, { _, _ -> null }, { true }))
        api.calendarList = ApiResult.Ok(listOf("cal"))
        runCatching { withTimeout(250) { SyncScheduling.foregroundLoop(runner, intervalMs = 100) } }
        assertTrue(api.pulled.size in 2..4, "passes in 250 ms at a 100 ms interval: ${api.pulled.size}")
    }
}
