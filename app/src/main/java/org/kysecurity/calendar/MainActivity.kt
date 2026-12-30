package org.kysecurity.calendar

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy
import org.kysecurity.calendar.core.keyring.KeyringUiState
import org.kysecurity.calendar.core.open.CalendarOpener
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.session.SessionState
import org.kysecurity.calendar.keyring.AndroidAppLinkPreflight
import org.kysecurity.calendar.remind.ReminderNotifications
import org.kysecurity.calendar.sync.SyncScheduling
import org.kysecurity.calendar.core.DemoCalendar
import org.kysecurity.calendar.ui.DemoCalendarHost
import org.kysecurity.calendar.ui.CalendarTheme
import org.kysecurity.calendar.ui.HostedCalendar
import org.kysecurity.calendar.ui.KeyringLockScreen
import org.kysecurity.calendar.ui.ReminderControls
import org.kysecurity.calendar.ui.SignInScreen
import org.kysecurity.calendar.ui.ThemeMode
import org.kysecurity.calendar.ui.ThemeSelection
import java.time.LocalDate
import java.time.ZoneId

class MainActivity : ComponentActivity() {
    /** The hosted calendars wait for the server's answer ([SessionKeeper.awaitCheck]). */
    private var covered by mutableStateOf(false)
    private var covering: Job? = null

    /** What Android lets the reminders do; asked again at each return, since its settings are elsewhere. */
    private var remindersAllowed by mutableStateOf(false)
    private var remindersExact by mutableStateOf(false)
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { readReminderAccess() }

    private fun readReminderAccess() {
        val hosted = (application as? CalendarApp)?.hosted ?: return
        val before = remindersAllowed
        remindersAllowed = hosted.notifications.allowed
        remindersExact = hosted.notifications.exact
        // What came due while Android showed nothing may still be of use.
        if (remindersAllowed && !before) lifecycleScope.launch(Dispatchers.IO) { hosted.reminders.tick() }
    }

    override fun onResume() {
        super.onResume()
        readReminderAccess()
    }

    /** Asked again at each start: the phone may have come back on another day or in another time zone. */
    private var day by mutableStateOf(LocalDate.now() to ZoneId.systemDefault())

    override fun onStart() {
        super.onStart()
        day = LocalDate.now() to ZoneId.systemDefault()
        (application as? CalendarApp)?.signInBrowser?.shown(this)
        val keeper = (application as? CalendarApp)?.hosted?.keeper ?: return
        covering?.cancel()
        covered = keeper.state.value == SessionState.Loading || keeper.isCheckDue()
        // The question itself comes from the first pass of the loop below.
        if (covered) covering = lifecycleScope.launch {
            keeper.awaitCheck()
            covered = false
        }
    }

    /** No calendar key stays open, also when the phone locks or turns: the next screen opens them again. */
    override fun onStop() {
        super.onStop()
        (application as? CalendarApp)?.signInBrowser?.left(this)
        (application as? CalendarApp)?.hosted?.opener?.close()
    }

    /** From the main thread, like [onStop]: a screen that has gone never opens anything after it. */
    private suspend fun openCalendars(hosted: HostedAccount) {
        hosted.opener.want()
        withContext(Dispatchers.IO) { hosted.opener.refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recents thumbnails never show calendar content (design §3.3). API 31-32 have no
        // recents-only switch, so they get FLAG_SECURE. On 33+ FLAG_SECURE is an opt-in setting
        // that arrives with Settings (Q7).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val app = application as? CalendarApp
        val hosted = app?.hosted
        if (hosted != null) {
            lifecycleScope.launch(Dispatchers.IO) { hosted.start() }
            // Signed in: keep the hourly schedule armed, and sync on open and every minute while the
            // calendar is on screen (design §5.1), also while its store doesn't open. Signed out, nothing runs.
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    hosted.keeper.state.collectLatest {
                        SyncScheduling.foregroundLoop(app, onSignedIn = { SyncScheduling.schedule(this@MainActivity) })
                    }
                }
            }
            // The calendars are open while the account may be used and the screen is up.
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    hosted.keeper.state.collectLatest {
                        if (it == SessionState.Active) openCalendars(hosted) else hosted.opener.close()
                    }
                }
            }
            // Started before the phone was unlocked, nothing opened.
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    unlocks().collect { if (hosted.keeper.state.value == SessionState.Active) openCalendars(hosted) }
                }
            }
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    // Only a return from the browser counts, not a sign-in started just after this.
                    val returned = hosted.signIn.state.value is KeyringUiState.AwaitingBrowser
                    if (finishSignIn(hosted) || !returned) return@repeatOnLifecycle
                    // The callback is accepted off the main thread, so give one a moment to land
                    // before saying that none came.
                    delay(CALLBACK_GRACE_MS)
                    if (!finishSignIn(hosted)) withContext(Dispatchers.IO) { hosted.signIn.returnedWithoutCallback() }
                }
            }
        }
        enableEdgeToEdge()
        setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                var demo by rememberSaveable { mutableStateOf(false) }
                if (demo) {
                    val today = remember { LocalDate.now() }
                    val zone = remember { ZoneId.systemDefault() }
                    val samples = remember(today, zone) { DemoCalendar.occurrences(today, zone) }
                    // The demo shows the editor too; nothing in it can be saved (design §2).
                    DemoCalendarHost(samples, today, zone, onExit = { demo = false })
                } else if (hosted == null) {
                    SignInScreen(onTryDemo = { demo = true }, onOpenUrl = ::openUrl)
                } else {
                    Hosted(hosted, onTryDemo = { demo = true })
                }
            }
        }
    }

    /**
     * True when a sign-in had come back. One of the account that was signed in already changes no
     * [SessionState], but it brought new keys: its calendars open with them, after a sync.
     */
    private suspend fun finishSignIn(hosted: HostedAccount): Boolean {
        if (!withContext(Dispatchers.IO) { hosted.resumeSignIn() }) return false
        if (hosted.keeper.state.value == SessionState.Active) {
            openCalendars(hosted)
            SyncScheduling.syncNow(this)
        }
        return true
    }

    /** Each time the person unlocks the phone. */
    private fun unlocks(): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_PRESENT) trySend(Unit)
            }
        }
        ContextCompat.registerReceiver(this@MainActivity, receiver, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
        awaitClose { unregisterReceiver(receiver) }
    }

    @Composable
    private fun Hosted(hosted: HostedAccount, onTryDemo: () -> Unit) {
        val session by hosted.keeper.state.collectAsState()
        val signIn by hosted.signIn.state.collectAsState()
        val unopenable by hosted.storeUnopenable.collectAsState()
        val behind by hosted.behind.collectAsState()
        val calendars by hosted.opener.state.collectAsState()
        val choices by hosted.reminders.choices.collectAsState()
        val problem by hosted.reminders.problem.collectAsState()
        fun work(step: () -> Unit) {
            lifecycleScope.launch(Dispatchers.IO) { step() }
        }
        val signedIn = session !is SessionState.SignedOut
        // Signing in again beside a sign-in that works: leaving that goes back to the calendars.
        val leaves = signedIn && session != SessionState.Active
        val gate = if (signIn != KeyringUiState.Idle) signIn else when (val s = session) {
            SessionState.Loading, SessionState.SigningOut -> KeyringUiState.Unlocking
            is SessionState.Paused -> KeyringUiState.Locked(
                stringResource(
                    when {
                        s.expired -> R.string.session_expired
                        s.suspended -> R.string.session_suspended
                        s.refused -> R.string.session_refused
                        else -> R.string.session_stale
                    },
                ),
            )
            SessionState.Unreadable -> KeyringUiState.Locked(stringResource(R.string.session_unreadable), allowRetry = false)
            SessionState.Ending -> KeyringUiState.Locked(stringResource(R.string.session_ending), allowRetry = false)
            SessionState.Active, is SessionState.SignedOut -> null
        }
        when {
            gate != null -> KeyringLockScreen(
                accountLabel = "",
                origin = BuildConfig.HOSTED_ORIGIN,
                unverifiedBuild = false,
                keyringState = gate,
                onReauthenticate = { fresh -> work { hosted.signIn.begin(fresh) } },
                onPickBrowser = { work { hosted.signIn.pick(it) } },
                onOpenInstallUrl = ::openUrl,
                onOpenAppLinkSettings = { startActivity(AndroidAppLinkPreflight.openByDefaultSettingsIntent(it)) },
                onOpenSettings = null,
                onSignOut = { work { if (leaves) signOut(hosted) else hosted.signIn.cancel() } },
                signedIn = leaves,
                signingOut = session == SessionState.SigningOut,
            )
            session is SessionState.SignedOut -> SignInScreen(
                onTryDemo = onTryDemo,
                onOpenUrl = ::openUrl,
                revoked = (session as SessionState.SignedOut).revoked,
                untold = (session as SessionState.SignedOut).untold,
                onRemoveAll = if ((session as SessionState.SignedOut).leftovers) ({ work { removeAll(hosted) } }) else null,
                onSignIn = { work { hosted.signIn.begin() } },
            )
            else -> {
              LaunchedEffect(calendars, day.second) {
                val unnamed = getString(R.string.calendars_unnamed)
                withContext(Dispatchers.IO) { hosted.editing.show(calendars as? CalendarOpener.State.Open, unnamed, day.second) }
              }
              HostedCalendar(
                state = calendars,
                covered = covered,
                unopenable = unopenable,
                behind = behind,
                today = day.first,
                zone = day.second,
                reminders = ReminderControls(
                    choices, problem, remindersAllowed, remindersExact,
                    onAnswer = { work { hosted.reminders.answer(it) } },
                    onLead = { work { hosted.reminders.setLead(it) } },
                    onEvent = { event, lead -> work { hosted.reminders.setEvent(event, lead) } },
                    onFollowDefault = { work { hosted.reminders.followDefault(it) } },
                    // Before Android 13 there is no question, only its settings.
                    onAskAndroid = { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    onOpenSettings = { startActivity(ReminderNotifications.settings(this)) },
                ),
                load = { open, from, days ->
                    val unnamed = getString(R.string.calendars_unnamed)
                    val untitled = getString(R.string.calendars_untitled)
                    withContext(Dispatchers.IO) { hosted.occurrences(open, from, days, day.second, unnamed, untitled) }
                },
                onSignIn = { work { hosted.signIn.begin() } },
                onDeleteAccount = KeyringOriginPolicy.accountPageFor(BuildConfig.HOSTED_ORIGIN, BuildConfig.IS_STAGING)
                    ?.let { page -> { openUrl(page) } },
                onSignOut = { work { signOut(hosted) } },
                editing = hosted.editing.takeIf { it.ready },
              )
            }
        }
    }

    private fun signOut(hosted: HostedAccount) {
        if (!hosted.signOut()) runOnUiThread { Toast.makeText(this, R.string.sign_out_not_started, Toast.LENGTH_LONG).show() }
    }

    private fun removeAll(hosted: HostedAccount) {
        if (!hosted.removeAll()) runOnUiThread { Toast.makeText(this, R.string.remove_all_failed, Toast.LENGTH_LONG).show() }
    }

    private companion object {
        const val CALLBACK_GRACE_MS = 1_500L
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.legal_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
}
