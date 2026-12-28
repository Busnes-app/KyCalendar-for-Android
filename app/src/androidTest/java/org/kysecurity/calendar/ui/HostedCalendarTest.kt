package org.kysecurity.calendar.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import org.kysecurity.calendar.core.remind.ReminderChoices
import org.kysecurity.calendar.core.remind.Reminders
import org.kysecurity.calendar.core.view.EventDetails
import org.kysecurity.calendar.core.view.EventId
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
        EventDetails(location = "High Street 1", notes = "Bring the card"), event = EventId("cal", "a"),
    )
    private var state by mutableStateOf<State>(State.Closed)
    private var covered by mutableStateOf(false)
    private var behind by mutableStateOf(false)
    /** Most tests are about something else: the person has answered, and Android allows it. */
    private var choices by mutableStateOf<ReminderChoices?>(ReminderChoices(ME, answered = true))
    private var problem by mutableStateOf<Reminders.Problem?>(null)
    private var saves = true
    private var allowed by mutableStateOf(true)
    private val did = mutableListOf<String>()
    private var signIns = 0
    private var signOuts = 0

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(id)

    private companion object {
        const val ME = "me@example.com"
    }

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
                state, covered, unopenable = false, behind, today, ZoneOffset.UTC,
                reminders = ReminderControls(
                    choices, problem, allowed, exact = true,
                    onAnswer = { on ->
                        did += "answer $on"
                        if (saves) choices = choices?.copy(answered = true, lead = if (on) 10 else null)
                    },
                    onLead = { did += "all $it" }, onEvent = { event, lead -> did += "${event.name} $lead" },
                    onFollowDefault = { did += "${it.name} as all" }, onAskAndroid = { did += "android" }, onOpenSettings = { did += "settings" },
                ),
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
    fun aSyncThatDidNotGetEverythingIsSaidBesideTheEvents() {
        state = opened()
        show()
        agenda()
        compose.onNodeWithTag("notice").assertDoesNotExist()
        behind = true
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendars_behind))
        row.assertExists()
        covered = true
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.calendars_checking))
        covered = false
        behind = false
        compose.onNodeWithTag("notice").assertDoesNotExist()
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

    private val explanation get() = compose.onNodeWithTag("reminder-explanation")
    private fun tap(id: Int) = compose.onNodeWithText(text(id)).performScrollTo().performClick()

    @Test
    fun androidAsksOnlyAfterTheExplanationAndAYes() {
        choices = ReminderChoices(ME)
        allowed = false
        show()
        explanation.assertDoesNotExist() // nothing is open yet
        state = opened()
        explanation.assertExists()
        assertEquals(emptyList<String>(), did)
        tap(R.string.reminder_continue)
        assertEquals(listOf("answer true", "android"), did)
        explanation.assertDoesNotExist()
        compose.onNodeWithTag("view-title").assertExists()
    }

    @Test
    fun notNowNeverAsksAndroid() {
        choices = ReminderChoices(ME)
        allowed = false
        state = opened()
        show()
        tap(R.string.reminder_not_now)
        explanation.assertDoesNotExist()
        assertEquals(listOf("answer false"), did)
    }

    @Test
    fun theExplanationGoesEvenIfTheAnswerIsNotSaved() {
        choices = ReminderChoices(ME)
        saves = false
        state = opened()
        show()
        tap(R.string.reminder_not_now)
        explanation.assertDoesNotExist()
        problem = Reminders.Problem.UNSAVED
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.reminder_unsaved))
        compose.onNodeWithTag("view-title").assertExists()
    }

    @Test
    fun withoutTheAddressNothingIsAskedAndASignInIsOffered() {
        choices = ReminderChoices()
        state = opened()
        show()
        explanation.assertDoesNotExist()
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.reminder_no_address))
        agenda()
        row.performClick()
        details.assertExists()
        compose.onNodeWithTag("event-reminder").assertDoesNotExist()
    }

    @Test
    fun choicesThatCannotBeReadAreSaid() {
        choices = null
        problem = Reminders.Problem.UNREADABLE
        state = opened()
        show()
        explanation.assertDoesNotExist()
        compose.onNodeWithTag("notice").assertTextContains(text(R.string.reminder_unreadable))
    }

    @Test
    fun turningRemindersOnLaterExplainsFirstToo() {
        choices = ReminderChoices(ME, answered = true, lead = null)
        allowed = false
        state = opened()
        show()
        compose.onNodeWithText(text(R.string.action_account)).performClick()
        fun pick(option: Int) {
            compose.onNodeWithTag("reminder-setting").performScrollTo().performClick()
            compose.onNodeWithTag("reminder-setting-$option").performClick()
        }
        pick(4) // 15 minutes
        explanation.assertExists()
        tap(R.string.reminder_not_now)
        assertEquals(emptyList<String>(), did)
        pick(4)
        tap(R.string.reminder_continue)
        assertEquals(listOf("all 15", "android"), did)
        pick(0)
        explanation.assertDoesNotExist()
        assertEquals("all null", did.last())
    }

    @Test
    fun blockedNotificationsAreSaidAndLeadToTheSettings() {
        allowed = false
        state = opened()
        show()
        compose.onNodeWithText(text(R.string.action_account)).performClick()
        compose.onNodeWithText(text(R.string.reminder_blocked)).assertExists()
        tap(R.string.action_settings)
        assertEquals(listOf("settings"), did)
    }

    @Test
    fun anEventHasItsOwnReminder() {
        state = opened()
        show()
        agenda()
        row.performClick()
        fun pick(option: Int) {
            compose.onNodeWithTag("event-reminder").performScrollTo().performClick()
            compose.onNodeWithTag("event-reminder-$option").performClick()
        }
        pick(1)
        pick(2)
        pick(0)
        assertEquals(listOf("a null", "a 0", "a as all"), did)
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
