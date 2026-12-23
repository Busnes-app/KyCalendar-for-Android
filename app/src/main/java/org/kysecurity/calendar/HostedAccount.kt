package org.kysecurity.calendar

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy
import org.kysecurity.calendar.core.keyring.NativeSignIn
import org.kysecurity.calendar.core.keyring.PendingFlows
import org.kysecurity.calendar.core.session.AuthApi
import org.kysecurity.calendar.core.session.HostedSignIn
import org.kysecurity.calendar.core.session.PhoneTime
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.session.SignInDevice
import org.kysecurity.calendar.core.session.SignInFailure
import org.kysecurity.calendar.core.session.SignOut
import org.kysecurity.calendar.core.sync.GenerationStore
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.SyncEngine
import org.kysecurity.calendar.core.sync.SyncRunner
import org.kysecurity.calendar.core.sync.Verdict
import org.kysecurity.calendar.keyring.AndroidAppLinkPreflight
import org.kysecurity.calendar.keyring.CustomTabsBrowserResolver
import org.kysecurity.calendar.storage.CalendarDatabase
import org.kysecurity.calendar.storage.KeystoreSealedFile
import org.kysecurity.calendar.storage.MarkFile
import org.kysecurity.calendar.storage.RoomLocalStore
import org.kysecurity.calendar.storage.syncDirectory
import org.kysecurity.calendar.sync.SyncScheduling
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * The hosted account on this phone: the rules in [SessionKeeper] and [HostedSignIn] with Keystore,
 * Room, Custom Tabs and WorkManager behind them. Exists in the staging build only.
 */
class HostedAccount(private val context: Context, pending: PendingFlows, callbacks: NativeSignIn) {
    private val origin = BuildConfig.HOSTED_ORIGIN
    private val client by lazy { DeviceTls.client(origin) }
    private val auth by lazy { AuthApi(origin, client) }

    /** For the sign-out alone: its request is over when [SessionKeeper] stops waiting for it. */
    private val ending by lazy { AuthApi(origin, client.newBuilder().callTimeout(SessionKeeper.TELL_LIMIT_MS, TimeUnit.MILLISECONDS).build()) }

    private class OpenStore(val storeId: String, val db: CalendarDatabase, val runner: SyncRunner)

    /** Guards [open]: a wipe and a new store never overlap. */
    private val storeLock = Any()
    private var open: OpenStore? = null

    val keeper = SessionKeeper(
        origin = origin,
        sessionFile = KeystoreSealedFile(context, "hosted_session"),
        endingMark = MarkFile(File(context.noBackupFilesDir, "hosted_ending")),
        account = MarkFile(File(context.noBackupFilesDir, "hosted_account")),
        pausedMark = MarkFile(File(context.noBackupFilesDir, "hosted_paused")),
        data = ::wipeStores,
        logout = { ending.logout(it) },
        clock = ::phoneTime,
    )

    val signIn by lazy {
        HostedSignIn(
            enabled = BuildConfig.IS_STAGING,
            origin = origin,
            issuer = BuildConfig.HOSTED_ISSUER,
            clientId = KeyringOriginPolicy.DEFAULT_CLIENT_ID,
            auth = auth,
            pending = pending,
            callbacks = callbacks,
            keeper = keeper,
            device = object : SignInDevice {
                override fun preflight() = AndroidAppLinkPreflight.check(context, KeyringOriginPolicy.hostOf(origin).orEmpty())
                override fun browsers() = CustomTabsBrowserResolver.resolve(context)
                override fun open(url: String, browser: AllowedBrowser) = CustomTabsBrowserResolver.launchCustomTab(context, url, browser)
            },
            describe = { context.getString(message(it)) },
        )
    }

    /**
     * The runner for the signed-in account, or null. It only pulls: nothing here can open or verify
     * an object yet, so every row stays unverified and is never shown.
     */
    fun syncRunner(): SyncRunner? {
        keeper.load()
        return synchronized(storeLock) {
            val generation = keeper.generation.now
            // Read inside the lock: a wipe marks the session as ending before it takes the lock.
            val session = keeper.current() ?: return null
            open?.takeIf { it.storeId == session.storeId }?.let { return it.runner }
            open?.db?.close()
            val db = CalendarDatabase.open(context, session.storeId)
            val store = GenerationStore(RoomLocalStore(db.dao()), keeper.generation, generation)
            val api = keeper.checked(HttpSyncApi(origin, client, { keeper.current()?.token }, { _, _ -> null }))
            val engine = SyncEngine(api, store, verifier = { Verdict.KeyMissing }, merger = { _, _ -> null }, lock = { false })
            SyncRunner(api, engine, store) { store.current }.also { open = OpenStore(session.storeId, db, it) }
        }
    }

    /** At start: reads the session, or finishes a sign-out that was cut short. */
    fun start() {
        keeper.load()
    }

    /** Finishes a sign-in whose callback has arrived; true when there was one. */
    fun resumeSignIn(): Boolean = signIn.resume()

    /** False when signing out couldn't start: nothing was deleted and syncing goes on. */
    fun signOut(): Boolean {
        signIn.cancel()
        val result = keeper.signOut()
        if (result == SignOut.NOT_STARTED) return false
        // Unfinished, the 6-hour schedule stays: its next run asks for a runner, which tries again.
        if (result == SignOut.DONE) SyncScheduling.cancel(context)
        return true
    }

    /** For a phone that doesn't count its starts: good for this process only ([PhoneTime.boot]). */
    private val unknownBoot = -Random.nextInt(1, Int.MAX_VALUE)

    private fun phoneTime() = PhoneTime(
        System.currentTimeMillis(), SystemClock.elapsedRealtime(),
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(unknownBoot),
    )

    /** The account's own store. When nobody can say whose it is, the only one there is, and never one of several. */
    private fun wipeStores(storeId: String?) = synchronized(storeLock) {
        open?.db?.close()
        open = null
        val own = CalendarDatabase.PREFIX + (storeId ?: onlyAccountIn(context.databaseList().asList()) ?: return@synchronized)
        val stores = { context.databaseList().filter { it.startsWith(own) } }
        stores().forEach { context.deleteDatabase(it) }
        if (stores().isNotEmpty()) throw IOException("Could not delete the calendar store.")
        // On disk before the mark that asks for it goes.
        context.getDatabasePath(own).parentFile?.takeIf { it.isDirectory }?.let(::syncDirectory)
    }

    private fun message(failure: SignInFailure): Int = when (failure) {
        SignInFailure.OFFLINE -> R.string.signin_failed_offline
        SignInFailure.SERVER -> R.string.signin_failed_server
        SignInFailure.BUSY -> R.string.signin_failed_busy
        SignInFailure.REFUSED -> R.string.signin_failed_refused
        SignInFailure.EXPIRED -> R.string.signin_failed_expired
        SignInFailure.CANCELLED -> R.string.signin_failed_cancelled
        SignInFailure.NO_KEY -> R.string.signin_failed_no_key
        SignInFailure.OTHER_ACCOUNT -> R.string.signin_failed_other_account
        SignInFailure.STORAGE -> R.string.signin_failed_storage
    }
}

/** The one account whose calendar store is among [databases], null for none; throws when there are several. */
fun onlyAccountIn(databases: List<String>): String? {
    val accounts = databases.filter { it.startsWith(CalendarDatabase.PREFIX) }.map { it.removePrefix(CalendarDatabase.PREFIX).substringBefore('.') }.distinct()
    if (accounts.size > 1) throw IOException("Several accounts have a store here.")
    return accounts.singleOrNull()
}
