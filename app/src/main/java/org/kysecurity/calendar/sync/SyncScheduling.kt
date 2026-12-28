package org.kysecurity.calendar.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.kysecurity.calendar.core.session.SessionState
import org.kysecurity.calendar.core.sync.SyncRunner
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Implemented by the Application. Signed out, every trigger only asks [askAfterEnd]. */
interface SyncHost {
    /** The one runner every trigger shares. Null while signed out, or while the store can't be opened. */
    fun syncRunner(): SyncRunner?

    /** Tells the two apart; ask after [syncRunner], which reads the session. */
    fun signedIn(): Boolean

    /** Asks the server about the signed-in account alone, in place of a pass while its store doesn't open. */
    fun checkSession()

    /** Asked in place of a pass while nobody is signed in: a sign-in the server ended may have been revoked since. */
    fun askAfterEnd()

    /** After every pass, whatever came of it: the events or the account may have changed. Never throws. */
    fun replanReminders()
}

/** The three sync triggers of design §5.1. Each runs a pull-and-verify pass only (see [SyncRunner]). */
object SyncScheduling {
    const val PERIODIC_WORK = "calendar-sync-periodic"
    const val WAKE_WORK = "calendar-sync-wake"
    const val PERIOD_HOURS = 1L
    const val FOREGROUND_INTERVAL_MS = 60_000L

    /** A failing pass retries with WorkManager's backoff at most this many times. */
    const val MAX_ATTEMPTS = 5

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun periodicRequest(): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<SyncWorker>(PERIOD_HOURS, TimeUnit.HOURS).setConstraints(network).build()

    fun wakeRequest(): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<SyncWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(network)
            .build()

    /**
     * Every hour, network-constrained: a closed phone hears within that time that its account was removed.
     * An existing schedule keeps its rhythm and takes over a changed period.
     */
    fun schedule(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, periodicRequest())
    }

    /** An account that is paused, or can't be read right now, is asked about too. Signed out, there is none. */
    fun isKept(state: SessionState): Boolean = state !is SessionState.SignedOut

    /** One expedited pass on a wake; a wake while one is queued joins it. */
    fun syncNow(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WAKE_WORK, ExistingWorkPolicy.KEEP, wakeRequest())
    }

    /** At sign-out. */
    fun cancel(context: Context) {
        val wm = WorkManager.getInstance(context.applicationContext)
        wm.cancelUniqueWork(PERIODIC_WORK)
        wm.cancelUniqueWork(WAKE_WORK)
    }

    /**
     * In the foreground: a pass on open, then every [intervalMs], until the caller is cancelled or
     * the session is gone ([SyncRunner.Outcome.SignedOut]). A store that doesn't open and a pass that
     * throws are tried again at the next interval: neither takes the screen down. [onSignedIn] runs
     * once, before the first pass, whether or not the store opens.
     */
    suspend fun foregroundLoop(host: SyncHost, onSignedIn: () -> Unit = {}, intervalMs: Long = FOREGROUND_INTERVAL_MS) {
        var runner = withContext(Dispatchers.IO) { host.syncRunner() }
        if (runner == null && !host.signedIn()) {
            withContext(Dispatchers.IO) { pass(host, null) }
            return
        }
        onSignedIn()
        while (coroutineContext.isActive) {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    runner = runner ?: host.syncRunner()
                    pass(host, runner)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                SyncRunner.Outcome.Retry
            }
            if (outcome == SyncRunner.Outcome.SignedOut) return
            delay(intervalMs)
        }
    }

    /** One pass; without a [runner] a signed-in account's is only checked, and tried again. */
    fun pass(host: SyncHost, runner: SyncRunner?): SyncRunner.Outcome = try {
        runner?.run() ?: if (host.signedIn()) {
            host.checkSession()
            if (host.signedIn()) SyncRunner.Outcome.Retry else SyncRunner.Outcome.SignedOut
        } else {
            host.askAfterEnd()
            SyncRunner.Outcome.SignedOut
        }
    } finally {
        host.replanReminders()
    }

    fun workerResult(outcome: SyncRunner.Outcome, attempt: Int): ListenableWorker.Result = when {
        outcome == SyncRunner.Outcome.Retry && attempt + 1 < MAX_ATTEMPTS -> ListenableWorker.Result.retry()
        else -> ListenableWorker.Result.success()
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val host = applicationContext as? SyncHost ?: return Result.success()
        val outcome = withContext(Dispatchers.IO) { SyncScheduling.pass(host, host.syncRunner()) }
        return SyncScheduling.workerResult(outcome, runAttemptCount)
    }
}
