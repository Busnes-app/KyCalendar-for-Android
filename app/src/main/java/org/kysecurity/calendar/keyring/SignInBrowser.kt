package org.kysecurity.calendar.keyring

import android.app.Activity
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import java.lang.ref.WeakReference

/**
 * Opens the sign-in page from the app's screen. Android refuses to open one from the application
 * object, and a page opened from the screen stays in the app's own task, where the callback closes it.
 */
class SignInBrowser {
    @Volatile
    private var screen = WeakReference<Activity>(null)

    /** From `onStart`. */
    fun shown(activity: Activity) {
        screen = WeakReference(activity)
    }

    /** From `onStop`: nothing opens over another app once the person has left this one. */
    fun left(activity: Activity) {
        if (screen.get() === activity) screen = WeakReference(null)
    }

    /** False when no page opened. */
    fun open(
        url: String,
        browser: AllowedBrowser,
        launch: (Activity, String, AllowedBrowser) -> Boolean = CustomTabsBrowserResolver::launchCustomTab,
    ): Boolean = screen.get()?.let { launch(it, url, browser) } ?: false
}
