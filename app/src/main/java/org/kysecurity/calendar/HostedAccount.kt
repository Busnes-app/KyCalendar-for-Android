package org.kysecurity.calendar

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.kysecurity.calendar.core.edit.DraftKeeper
import org.kysecurity.calendar.core.open.WriterProofs
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy
import org.kysecurity.calendar.core.keyring.NativeSignIn
import org.kysecurity.calendar.core.keyring.PendingFlows
import org.kysecurity.calendar.core.open.AccountUnlock
import org.kysecurity.calendar.core.open.CalendarOpener
import org.kysecurity.calendar.core.open.PhoneLock
import org.kysecurity.calendar.core.remind.Reminders
import org.kysecurity.calendar.core.session.AuthApi
import org.kysecurity.calendar.core.session.HostedSignIn
import org.kysecurity.calendar.core.session.LocalData
import org.kysecurity.calendar.core.session.PhoneTime
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.session.SignInDevice
import org.kysecurity.calendar.core.session.SignInFailure
import org.kysecurity.calendar.core.session.SignOut
import org.kysecurity.calendar.core.sync.GenerationStore
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.OpenSync
import org.kysecurity.calendar.core.sync.ProofSource
import org.kysecurity.calendar.core.sync.SyncEngine
import org.kysecurity.calendar.core.sync.SyncRunner
import org.kysecurity.calendar.core.sync.TokenSource
import org.kysecurity.calendar.core.sync.Verdict
import org.kysecurity.calendar.keyring.AndroidAppLinkPreflight
import org.kysecurity.calendar.core.view.CalendarRef
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.SyncedOccurrences
import org.kysecurity.calendar.keyring.CustomTabsBrowserResolver
import org.kysecurity.calendar.keyring.SignInBrowser
import org.kysecurity.calendar.remind.ReminderNotifications
import org.kysecurity.calendar.storage.AccountStores
import org.kysecurity.calendar.storage.CalendarDatabase
import org.kysecurity.calendar.storage.KeystoreSealedFile
import org.kysecurity.calendar.storage.MarkFile
import org.kysecurity.calendar.storage.RoomLocalStore
import org.kysecurity.calendar.sync.SyncScheduling
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * The hosted account on this phone: the rules in [SessionKeeper] and [HostedSignIn] with Keystore,
 * Room, Custom Tabs and WorkManager behind them. Exists in Krotri builds only.
 */
class HostedAccount(private val context: Context, pending: PendingFlows, callbacks: NativeSignIn, signInBrowser: SignInBrowser) {
    private val origin = BuildConfig.HOSTED_ORIGIN
    private val client by lazy { DeviceTls.client(origin) }
    private val auth by lazy { AuthApi(origin, client) }

    /** For the sign-out alone: its request is over when [SessionKeeper] stops waiting for it. */
    private val ending by lazy { AuthApi(origin, client.newBuilder().callTimeout(SessionKeeper.TELL_LIMIT_MS, TimeUnit.MILLISECONDS).build()) }

    private val stores = AccountStores(context)

    private val phone = object : PhoneLock {
        private val keyguard = context.getSystemService(KeyguardManager::class.java)
        override val secure get() = keyguard.isDeviceSecure
        override val locked get() = keyguard.isDeviceLocked
    }

    /** Held while calendar keys are stored or opened. Taken before the keeper's lock, never inside it. */
    private val opening = Any()

    val keeper: SessionKeeper = SessionKeeper(
        origin = origin,
        sessionFile = KeystoreSealedFile(context, "hosted_session"),
        endingMark = MarkFile(File(context.noBackupFilesDir, "hosted_ending")),
        account = MarkFile(File(context.noBackupFilesDir, "hosted_account")),
        pausedMark = MarkFile(File(context.noBackupFilesDir, "hosted_paused")),
        removedMark = MarkFile(File(context.noBackupFilesDir, "hosted_removed")),
        data = hostedLocalData(
            currentStoreId = { keeper.current()?.storeId },
            closeOpener = { opener.close() },
            clearReminders = { reminders.clear() },
            forgetEditing = { editing.forget() },
            whileClosed = { openSync.whileClosed(it) },
            deleteStore = stores::delete,
            dropCalendarKeys = stores::dropCalendarKeys,
            anyStore = stores::any,
            deleteAllStores = stores::deleteAll,
        ),
        logout = { ending.logout(it) },
        clock = ::phoneTime,
    )

    val signIn by lazy {
        HostedSignIn(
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
                override fun open(url: String, browser: AllowedBrowser) = signInBrowser.open(url, browser)
            },
            keys = AccountUnlock(
                GoCalendarCore, phone, stores::calendarKeys,
                api = { fresh -> HttpSyncApi(origin, client, { fresh.token }, ProofSource.NONE) },
                opening = opening,
                signedIn = reminders::signedInAs,
                writing = AccountUnlock.Writing(
                    stores::writer,
                    register = { fresh, body -> HttpSyncApi(origin, client, { fresh.token }, ProofSource.NONE).registerWriter(body) },
                    nowMs = System::currentTimeMillis,
                ),
            ),
            describe = { context.getString(message(it)) },
        )
    }

    /**
     * The runner for the signed-in account, or null. It only pulls: rows stay unverified, and [opener]
     * checks each one when it opens it to show it.
     */
    fun syncRunner(): SyncRunner? = openSync.runner()

    /** A sign-in that requests may use is here, whether or not its store opens. */
    fun signedIn(): Boolean = keeper.current() != null

    /** While paused because the server ended the sign-in: hears whether the account was revoked since. */
    fun askAfterEnd() = keeper.askAfterEnd { ended -> HttpSyncApi(origin, client, { ended.token }, ProofSource.NONE) }

    /** The session check alone, for an account whose store doesn't open: it may have been removed all the same. */
    fun checkSession() {
        checkedApi().calendars()
    }

    private val proofs = WriterProofs(GoCalendarCore, keeper::shown, stores::writer, System::currentTimeMillis)

    private val token = TokenSource { keeper.current()?.token }

    private fun checkedApi(token: TokenSource = this.token) = keeper.checked(HttpSyncApi(origin, client, token, proofs))

    /** This phone can't open the signed-in account's calendars; nothing is deleted for it. */
    val storeUnopenable: StateFlow<Boolean> get() = openSync.unopenable

    private val mutableBehind = MutableStateFlow(false)

    /** The last sync of the signed-in account's calendars didn't get everything: something may be missing here. */
    val behind: StateFlow<Boolean> = mutableBehind

    private val openSync: OpenSync = OpenSync(
        keeper,
        clock = SystemClock::elapsedRealtime,
        // With no database here it's the new key that couldn't be stored, and signing out mends nothing.
        telling = { stores.anyDatabase() && !phone.locked },
    ) { storeId, generation ->
        val seal = stores.seal(storeId) ?: return@OpenSync null
        val db = CalendarDatabase.open(context, storeId) ?: return@OpenSync null
        val store = GenerationStore(RoomLocalStore(db.dao(), seal), keeper.generation, generation)
        val api = checkedApi()
        val engine = SyncEngine(api, store, verifier = { Verdict.KeyMissing }, merger = { _, _ -> null }, lock = { false }, late = GoCalendarCore)
        mutableBehind.value = false // what the account before it left says nothing about this one
        OpenSync.Opened(SyncRunner(api, engine, store, { store.current }, opener::readingKeys) { complete ->
            store.whileCurrent { mutableBehind.value = !complete }
        }, store, db::close)
    }

    /** What Android lets the reminders do. */
    val notifications = ReminderNotifications(context)

    val reminders: Reminders = Reminders(
        keeper::reminding, keeper.generation, stores::reminders, openSync::store, GoCoreExpander, notifications,
        clock = System::currentTimeMillis, zone = ZoneId::systemDefault,
    )

    /** The calendars on screen: open only between its `open` and `close`. */
    val opener: CalendarOpener = CalendarOpener(
        GoCalendarCore, phone, stores::calendarKeys, keeper::shown, keeper.generation, opening, store = openSync::store,
    )

    private val soon = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What the person changes in [opener]'s calendars. */
    internal val editing = AccountEditing(
        opened = { opener.state.value as? CalendarOpener.State.Open },
        shown = keeper::shown, store = openSync::store, api = ::checkedApi, token = token,
        late = GoCalendarCore, newName = GoCalendarCore::newName,
        signs = { stores.writer(it.session.storeId).has(it.id) },
        drafts = DraftKeeper(stores::draft, stores::draftOver, keeper.generation),
        sync = {
            syncRunner()?.run(wait = true)
            reminders.tick()
        },
        replan = reminders::tick,
        soon = { work -> soon.launch { runCatching(work) } },
        nowMs = System::currentTimeMillis,
    )

    /**
     * The events of [open]'s calendars in the [days] from [from], for memory only. Null when they can't be read.
     */
    fun occurrences(open: CalendarOpener.State.Open, from: LocalDate, days: Int, zone: ZoneId, unnamed: String, untitled: String): List<Occurrence>? = try {
        val calendars = open.calendars.filter { it.refusal == null }.map { CalendarRef(it.id, it.name ?: unnamed) }
        openSync.store()?.let { store ->
            SyncedOccurrences(store, GoCoreExpander).occurrences(calendars, from, days, zone, untitled) { open.read(it, zone) }
        }
    } catch (_: Exception) {
        null
    }

    /** At start: reads the session, or finishes a sign-out that was cut short, and looks at the reminders. */
    fun start() {
        keeper.load()
        reminders.tick()
    }

    /** After an update nobody has opened yet: the hourly check goes on, or starts, while an account is here. */
    fun keepChecks() {
        if (SyncScheduling.isKept(keeper.load())) SyncScheduling.schedule(context)
    }

    /** Finishes a sign-in whose callback has arrived; true when there was one. */
    fun resumeSignIn(): Boolean = signIn.resume()

    /** False when signing out couldn't start: nothing was deleted and syncing goes on. */
    fun signOut(): Boolean {
        signIn.cancel()
        val result = keeper.signOut()
        if (result == SignOut.NOT_STARTED) return false
        // Unfinished, the hourly schedule stays: its next run asks for a runner, which tries again.
        if (result == SignOut.DONE) SyncScheduling.cancel(context)
        return true
    }

    /** Deletes every calendar on this phone, whoever they belong to. False when something is left. */
    fun removeAll(): Boolean = keeper.removeAll()

    /** For a phone that doesn't count its starts: good for this process only ([PhoneTime.boot]). */
    private val unknownBoot = -Random.nextInt(1, Int.MAX_VALUE)

    private fun phoneTime() = PhoneTime(
        System.currentTimeMillis(), SystemClock.elapsedRealtime(),
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(unknownBoot),
    )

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
        SignInFailure.NOT_SET_UP -> R.string.signin_failed_not_set_up
        SignInFailure.NO_SCREEN_LOCK -> R.string.signin_failed_no_screen_lock
        SignInFailure.PHONE_LOCKED -> R.string.signin_failed_phone_locked
        SignInFailure.ACCOUNT_CHANGED -> R.string.account_changed
    }
}

/** [LocalData] wiring for [HostedAccount], kept top-level so JVM tests can exercise every callback directly. */
internal fun hostedLocalData(
    currentStoreId: () -> String?,
    closeOpener: () -> Unit,
    clearReminders: () -> Unit,
    forgetEditing: () -> Unit,
    whileClosed: (() -> Unit) -> Unit,
    deleteStore: (storeId: String, keepFloor: Boolean) -> Unit,
    dropCalendarKeys: (storeId: String?) -> Unit,
    anyStore: () -> Boolean,
    deleteAllStores: () -> Unit,
): LocalData = object : LocalData {
    override fun wipe(storeId: String, keepFloor: Boolean) {
        closeOpener()
        // Another account may be signed in by now: these are then its reminders.
        if (currentStoreId().let { it == null || it == storeId }) clearReminders()
        if (currentStoreId().let { it == null || it == storeId }) forgetEditing()
        whileClosed { deleteStore(storeId, keepFloor) }
    }

    override fun dropKeys(storeId: String?) {
        forgetEditing()
        dropCalendarKeys(storeId)
    }

    override fun any() = anyStore()

    override fun wipeAll() {
        closeOpener()
        clearReminders()
        forgetEditing()
        whileClosed { deleteAllStores() }
    }
}
