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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import org.kysecurity.calendar.ui.AgendaScreen
import org.kysecurity.calendar.ui.CalendarTheme
import org.kysecurity.calendar.ui.SignInScreen
import org.kysecurity.calendar.ui.ThemeMode
import org.kysecurity.calendar.ui.ThemeSelection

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
        enableEdgeToEdge()
        setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                var demo by rememberSaveable { mutableStateOf(false) }
                if (demo) {
                    AgendaScreen(onExitDemo = { demo = false })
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
