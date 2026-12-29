package org.kysecurity.calendar.keyring

import android.app.Activity
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import java.lang.ref.WeakReference

/**
 * Opens the sign-in page from the app's screen. Android refuses to open one from the application
 * object, and a page opened from the screen stays in the app's own task, where the callback closes it.
 */
class SignInBrowser {
    private var screen = WeakReference<Activity>(null)

    /** From `onStart`. */
    @Synchronized
    fun shown(activity: Activity) {
        screen = WeakReference(activity)
    }

    /** From `onStop`: nothing opens over another app once the person has left this one. Waits for a
     *  launch under way, so none starts after it. */
    @Synchronized
    fun left(activity: Activity) {
        if (screen.get() === activity) screen = WeakReference(null)
    }

    /** False when no page opened. Never waits for the main thread, which may be in [left]. */
    @Synchronized
    fun open(
        url: String,
        browser: AllowedBrowser,
        launch: (Activity, String, AllowedBrowser) -> Boolean = CustomTabsBrowserResolver::launchCustomTab,
    ): Boolean = screen.get()?.let { launch(it, url, browser) } ?: false
}
