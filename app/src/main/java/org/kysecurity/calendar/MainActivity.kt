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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.kysecurity.calendar.sync.SyncHost
import org.kysecurity.calendar.sync.SyncScheduling
import org.kysecurity.calendar.core.DemoCalendar
import org.kysecurity.calendar.ui.CalendarScreen
import org.kysecurity.calendar.ui.DemoBanner
import org.kysecurity.calendar.ui.EventDraftSaver
import org.kysecurity.calendar.ui.EventEditorScreen
import org.kysecurity.calendar.ui.nullable
import org.kysecurity.calendar.ui.newDraft
import org.kysecurity.calendar.ui.CalendarTheme
import org.kysecurity.calendar.ui.SignInScreen
import org.kysecurity.calendar.ui.ThemeMode
import org.kysecurity.calendar.ui.ThemeSelection
import java.time.LocalDate
import java.time.ZoneId

class MainActivity : ComponentActivity() {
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
        // Signed in: keep the 6-hour schedule armed, and sync on open and every minute while the
        // calendar is on screen (design §5.1). Signed out, there is no runner and nothing runs.
        (application as? SyncHost)?.syncRunner()?.let { runner ->
            SyncScheduling.schedule(this)
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) { SyncScheduling.foregroundLoop(runner) }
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
                    var editing by rememberSaveable(stateSaver = EventDraftSaver.nullable()) { mutableStateOf<org.kysecurity.calendar.core.view.EventDraft?>(null) }
                    val draft = editing
                    if (draft != null) {
                        EventEditorScreen(draft, canSave = false, onSave = {}, onCancel = { editing = null })
                    } else {
                        CalendarScreen(
                            samples, today, zone,
                            header = { DemoBanner(onExit = { demo = false }) },
                            onNewEvent = { day -> editing = newDraft(day, zone) },
                        )
                    }
                } else {
                    SignInScreen(onTryDemo = { demo = true }, onOpenUrl = ::openUrl)
                }
            }
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.legal_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
}
