package org.kysecurity.calendar.keyring

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.kysecurity.calendar.CalendarApp
import org.kysecurity.calendar.MainActivity
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import kotlin.concurrent.thread

/** The start of the sign-in page as Android sees it; the monitor stands in for the browser. */
class SignInBrowserTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<CalendarApp>()
    private val browser = AllowedBrowser("org.example.browser", "Browser", emptySet(), "", "")
    private val page = Instrumentation.ActivityMonitor(
        IntentFilter(Intent.ACTION_VIEW).apply { addDataScheme("https") },
        Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
        true,
    )

    @Before
    fun watch() = instrumentation.addMonitor(page)

    @After
    fun unwatch() = instrumentation.removeMonitor(page)

    /** Without the check of the browser's signature: the emulator need not have a listed one. */
    private fun open() = app.signInBrowser.open("https://id.example.test/authorize", browser) { activity, url, chosen ->
        CustomTabsBrowserResolver.showTab(activity, url, chosen)
    }

    @Test
    fun theSignInPageOpensFromTheScreenAndOnlyWhileItIsShown() {
        assertFalse("no screen yet", open())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // Not from the main thread, as the sign-in does it.
            assertTrue(open())
            assertEquals(1, page.hits)

            scenario.moveToState(Lifecycle.State.CREATED)
            assertFalse("the person has left", open())
            assertEquals(1, page.hits)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertTrue(open())
        }
    }

    /** Else a page chosen just before could open after the person has left. */
    @Test
    fun leavingWaitsForALaunchUnderWay() {
        val browsers = SignInBrowser()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity(browsers::shown)
            var leaving: Thread? = null
            var waited = false
            assertTrue(
                browsers.open("https://id.example.test/authorize", browser) { activity, _, _ ->
                    val going = thread { browsers.left(activity) }
                    leaving = going
                    // Ends blocked on this launch, or, without the lock, terminated.
                    while (going.state != Thread.State.BLOCKED && going.isAlive) Thread.sleep(5)
                    waited = going.isAlive
                    true
                },
            )
            leaving?.join()
            assertTrue(waited)
            assertFalse(browsers.open("https://id.example.test/authorize", browser) { _, _, _ -> true })
        }
    }
}
