package org.kysecurity.calendar.sync

import android.content.Context
import androidx.work.BackoffPolicy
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
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.kysecurity.calendar.CalendarApp
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.sync.SyncRunner
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Implemented by the Application once a person is signed in: the one [SyncRunner] every trigger
 * shares. Null while signed out, and then every trigger does nothing.
 */
fun interface SyncHost {
    fun syncRunner(): SyncRunner?
}

/** The three sync triggers of design §5.1. Each runs a pull-and-verify pass only (see [SyncRunner]). */
object SyncScheduling {
    const val PERIODIC_WORK = "calendar-sync-periodic"
    const val WAKE_WORK = "calendar-sync-wake"
    const val LOGOUT_WORK = "calendar-logout"
    const val PERIOD_HOURS = 6L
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

    /** Every 6 hours, network-constrained; an existing schedule is kept. */
    fun schedule(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, periodicRequest())
    }

    /** One expedited pass on a wake; a wake while one is queued joins it. */
    fun syncNow(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WAKE_WORK, ExistingWorkPolicy.KEEP, wakeRequest())
    }

    /** Again after 30 seconds, then after twice as long each time, up to WorkManager's 5 hours. */
    fun logoutRequest(): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<LogoutWorker>()
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, TimeUnit.MILLISECONDS)
            .build()

    /**
     * Unlike a sync pass this has no last attempt: nothing else may ever run in a signed-out app,
     * and until the server is told, the token still works. [SessionKeeper] drops it after 30 days.
     */
    fun logoutResult(keeper: SessionKeeper): ListenableWorker.Result =
        if (keeper.flushLogouts()) ListenableWorker.Result.success() else ListenableWorker.Result.retry()

    /** Tells the server about a sign-out made offline, once there is a network. */
    fun logoutLater(context: Context) {
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(LOGOUT_WORK, ExistingWorkPolicy.KEEP, logoutRequest())
    }

    /** At sign-out. */
    fun cancel(context: Context) {
        val wm = WorkManager.getInstance(context.applicationContext)
        wm.cancelUniqueWork(PERIODIC_WORK)
        wm.cancelUniqueWork(WAKE_WORK)
    }

    /**
     * In the foreground: a pass on open, then every [intervalMs], until the caller is cancelled or
     * the session is gone ([SyncRunner.Outcome.SignedOut]). A pass that throws is retried at the
     * next interval: one bad pass never takes the screen down.
     */
    suspend fun foregroundLoop(runner: SyncRunner, intervalMs: Long = FOREGROUND_INTERVAL_MS) {
        while (coroutineContext.isActive) {
            val outcome = try {
                withContext(Dispatchers.IO) { runner.run() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                SyncRunner.Outcome.Retry
            }
            if (outcome == SyncRunner.Outcome.SignedOut) return
            delay(intervalMs)
        }
    }

    fun workerResult(outcome: SyncRunner.Outcome, attempt: Int): ListenableWorker.Result = when {
        outcome == SyncRunner.Outcome.Retry && attempt + 1 < MAX_ATTEMPTS -> ListenableWorker.Result.retry()
        else -> ListenableWorker.Result.success()
    }
}

class LogoutWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val keeper = (applicationContext as? CalendarApp)?.hosted?.keeper ?: return Result.success()
        return withContext(Dispatchers.IO) { SyncScheduling.logoutResult(keeper) }
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val runner = (applicationContext as? SyncHost)?.syncRunner() ?: return Result.success()
        val outcome = withContext(Dispatchers.IO) { runner.run() }
        return SyncScheduling.workerResult(outcome, runAttemptCount)
    }
}
