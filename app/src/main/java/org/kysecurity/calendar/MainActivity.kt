package org.kysecurity.calendar

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy
import org.kysecurity.calendar.core.keyring.KeyringUiState
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.session.SessionState
import org.kysecurity.calendar.keyring.AndroidAppLinkPreflight
import org.kysecurity.calendar.sync.SyncScheduling
import org.kysecurity.calendar.core.DemoCalendar
import org.kysecurity.calendar.ui.DemoCalendarHost
import org.kysecurity.calendar.ui.CalendarTheme
import org.kysecurity.calendar.ui.KeyringLockScreen
import org.kysecurity.calendar.ui.SignInScreen
import org.kysecurity.calendar.ui.SignedInScreen
import org.kysecurity.calendar.ui.ThemeMode
import org.kysecurity.calendar.ui.ThemeSelection
import java.time.LocalDate
import java.time.ZoneId

class MainActivity : ComponentActivity() {
    /** The hosted calendars wait for the server's answer ([SessionKeeper.awaitCheck]). */
    private var covered by mutableStateOf(false)
    private var covering: Job? = null

    override fun onStart() {
        super.onStart()
        val keeper = (application as? CalendarApp)?.hosted?.keeper ?: return
        covering?.cancel()
        covered = keeper.state.value == SessionState.Loading || keeper.isCheckDue()
        // The question itself comes from the first pass of the loop below.
        if (covered) covering = lifecycleScope.launch {
            keeper.awaitCheck()
            covered = false
        }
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
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    // Only a return from the browser counts, not a sign-in started just after this.
                    val returned = hosted.signIn.state.value is KeyringUiState.AwaitingBrowser
                    if (withContext(Dispatchers.IO) { hosted.resumeSignIn() } || !returned) return@repeatOnLifecycle
                    // The callback is accepted off the main thread, so give one a moment to land
                    // before saying that none came.
                    delay(CALLBACK_GRACE_MS)
                    withContext(Dispatchers.IO) { if (!hosted.resumeSignIn()) hosted.signIn.returnedWithoutCallback() }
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

    @Composable
    private fun Hosted(hosted: HostedAccount, onTryDemo: () -> Unit) {
        val session by hosted.keeper.state.collectAsState()
        val signIn by hosted.signIn.state.collectAsState()
        val unopenable by hosted.storeUnopenable.collectAsState()
        fun work(step: () -> Unit) {
            lifecycleScope.launch(Dispatchers.IO) { step() }
        }
        val signedIn = session !is SessionState.SignedOut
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
            // ponytail: takes the screen away while it waits. Once synced calendars are shown, hide the views
            // and their dialogs instead, so that the place in them is kept.
            SessionState.Active -> if (covered) KeyringUiState.Unlocking else null
            is SessionState.SignedOut -> null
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
                onSignOut = { work { if (signedIn) signOut(hosted) else hosted.signIn.cancel() } },
                signedIn = signedIn,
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
            else -> SignedInScreen(
                unopenable = unopenable,
                onDeleteAccount = KeyringOriginPolicy.accountPageFor(BuildConfig.HOSTED_ORIGIN, BuildConfig.IS_STAGING)
                    ?.let { page -> { openUrl(page) } },
                onSignOut = { work { signOut(hosted) } },
            )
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
