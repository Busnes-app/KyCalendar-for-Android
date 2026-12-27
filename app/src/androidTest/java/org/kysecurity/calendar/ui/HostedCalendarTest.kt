package org.kysecurity.calendar.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.BuildConfig
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.open.CalendarOpener
import org.kysecurity.calendar.core.open.CalendarOpener.State
import org.kysecurity.calendar.core.open.KeptAccount
import org.kysecurity.calendar.core.open.OpenCalendar
import org.kysecurity.calendar.core.open.Refusal
import org.kysecurity.calendar.core.view.EventDetails
import org.kysecurity.calendar.core.view.Occurrence
import java.time.LocalDate
import java.time.ZoneOffset

/** The signed-in calendars show only while they are open and nothing covers them. */
@RunWith(AndroidJUnit4::class)
class HostedCalendarTest {
    @get:Rule
    val compose = createComposeRule()

    private val today = LocalDate.of(2026, 12, 27)
    private val event = Occurrence(
        "cal/a", "Dentist", "Home", Occurrence.AllDay(today, today.plusDays(1)),
        EventDetails(location = "High Street 1", notes = "Bring the card"),
    )
    private var state by mutableStateOf<State>(State.Closed)
    private var covered by mutableStateOf(false)
    private var signIns = 0
    private var signOuts = 0

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(id)

    private object NoAccount : KeptAccount {
        override fun openCalendar(served: ByteArray): OpenCalendar = error("not asked for")
        override fun floor() = ByteArray(0)
        override fun close() = Unit
    }

    /** An opening of its own each time, as after closing and opening again. */
    private fun opened(vararg refusals: Refusal) = State.Open(
        "12345 67890",
        refusals.map { CalendarOpener.ShownCalendar(it.word, null, it, waiting = false) },
        CalendarOpener.Handles("s1", ByteArray(0), "12345 67890", NoAccount, emptyList()),
    )

    private fun show(load: suspend (State.Open) -> List<Occurrence>? = { listOf(event) }) = compose.setContent {
        CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
            HostedCalendar(
                state, covered, unopenable = false, today, ZoneOffset.UTC,
                load = { open, _, _ -> load(open) },
                onSignIn = { signIns++ }, onSignOut = { signOuts++ }, onDeleteAccount = null,
            )
        }
    }

    private fun agenda() = compose.onNodeWithTag("view-AGENDA").scrollIntoView().performClick()
    private val row get() = compose.onNodeWithTag("agenda-$today/${event.key}")
    private val details get() = compose.onNodeWithTag("event-details")

    @Test
    fun eventsShowOnlyWhileTheCalendarsAreOpen() {
        show()
        agenda()
        row.assertDoesNotExist()
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendars_opening))

        state = opened()
        row.assertExists()
        compose.onNodeWithTag("notice").assertDoesNotExist()

        row.performClick()
        details.assertExists()
        state = State.PhoneLocked
        row.assertDoesNotExist()
        details.assertDoesNotExist()
        compose.onNodeWithText("Bring the card").assertDoesNotExist()
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendars_phone_locked))
    }

    @Test
    fun anotherOpeningShowsNothingOfTheOneBefore() {
        val first = opened()
        // The second one can't be read: what the first one read must not stand in for it.
        show { if (it === first) listOf(event) else null }
        agenda()
        state = first
        row.assertExists()
        state = opened()
        row.assertDoesNotExist()
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendars_failed))
    }

    @Test
    fun aCoverHidesTheEventsAndKeepsThePlace() {
        state = opened()
        show()
        agenda()
        row.performClick()
        details.assertExists()

        covered = true
        row.assertDoesNotExist()
        details.assertDoesNotExist()
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendars_checking))

        covered = false
        row.assertExists()
    }

    @Test
    fun anEventOpensToRead() {
        state = opened()
        show()
        agenda()
        row.performClick()
        compose.onNodeWithText("High Street 1").assertExists()
        compose.onNodeWithText("Bring the card").assertExists()
        compose.onNodeWithText(text(R.string.event_close)).performClick()
        details.assertDoesNotExist()
    }

    @Test
    fun aNewKeyAsksForASignInAndSaysWhy() {
        state = opened(Refusal.OLDER)
        show()
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendar_older))
        compose.onNodeWithText(text(R.string.action_sign_in_again)).assertDoesNotExist()

        state = opened(Refusal.NEW_KEY)
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendar_new_key))
        compose.onNodeWithText(text(R.string.action_sign_in_again)).performClick()
        assertEquals(1, signIns)
        assertEquals(0, signOuts)
    }

    @Test
    fun theAccountPageHasTheSafetyNumberOnlyWhileOpenAndUncovered() {
        state = opened()
        show()
        compose.onNodeWithText(text(R.string.action_account)).performClick()
        val number = compose.onNodeWithTag("safety-number")
        number.assertTextContains("12345 67890")
        covered = true
        number.assertDoesNotExist()
        covered = false
        state = State.AccountChanged
        number.assertDoesNotExist()
        compose.onNodeWithText(text(R.string.action_back)).performClick()
        compose.onNodeWithTag("view-title").assertExists()
        assertEquals(0, signOuts)
    }
}
