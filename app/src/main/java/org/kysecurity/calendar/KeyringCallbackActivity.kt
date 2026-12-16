package org.kysecurity.calendar

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Verified HTTPS App Link receiver for `https://<host>/auth/android/callback` (spec §2.3 step 6).
 *
 * Security invariants:
 * - Declared `exported="true"`, `launchMode="singleTask"`, `excludeFromRecents="true"`,
 *   `noHistory="true"` with `autoVerify="true"` HTTPS App Link intent filter ONLY (never a custom
 *   URL scheme for `#kh=`).
 * - Always copies `incoming?.dataString` and immediately scrubs `incoming?.data = null` and
 *   `setIntent(Intent())` BEFORE any early return (blank URI, null application, or wrong/idle
 *   `state`) so `#kh=` never lingers on the Activity's Intent.
 * - Hands the URI in memory to [org.kysecurity.calendar.core.keyring.NativeSignIn], which checks
 *   `state` in constant time before touching the live seed, and brings `MainActivity` forward
 *   only for an accepted callback (export-DoS guard). Never copies `#kh=` into Intent extras,
 *   Bundle, SavedStateHandle, logs, or disk.
 */
class KeyringCallbackActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // The handoff packet passes through here: never in recents or screenshots, no overlays.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        val rawUri = incoming?.dataString
        // Scrub URI & fragment unconditionally BEFORE any early return so `#kh=` never remains
        // on the incoming Intent or Activity Intent on wrong-state or idle callbacks.
        incoming?.data = null
        setIntent(Intent())

        val app = application as? CalendarApp
        if (app == null || rawUri.isNullOrBlank()) {
            finish()
            return
        }
        // Bring the app forward only once the callback is accepted. A forged or stale one is
        // ignored without touching the live seed, and the app stays where it was, so
        // MainActivity's resume can't consume the real pending sign-in (export-DoS guard).
        // Unwrapping the pending seed is Keystore work: keep it off the main thread.
        lifecycleScope.launch {
            val accepted = withContext(Dispatchers.Default) { app.signIn.deliverCallback(rawUri) }
            if (accepted) {
                startActivity(
                    Intent(this@KeyringCallbackActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
            finish()
        }
    }
}
