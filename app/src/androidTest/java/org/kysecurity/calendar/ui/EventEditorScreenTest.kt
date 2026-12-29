package org.kysecurity.calendar.ui

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.BuildConfig
import org.kysecurity.calendar.core.view.EventDraft
import org.kysecurity.calendar.core.view.RepeatPreset
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class EventEditorScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val draft = EventDraft(
        startDate = LocalDate.of(2026, 12, 21), startTime = LocalTime.of(9, 0),
        endTime = LocalTime.of(10, 0), zone = ZoneId.of("Europe/London"),
    )

    private fun show(canSave: Boolean, initial: EventDraft = draft, onSave: (EventDraft) -> Unit = {}) {
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                EventEditorScreen(initial, canSave, onSave, onCancel = {})
            }
        }
    }

    @Test
    fun saveWaitsForSetupAndSaysWhy() {
        show(canSave = false)
        compose.onNodeWithTag("editor-title").performTextInput("Standup")
        compose.onNodeWithTag("editor-save").assertIsNotEnabled().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("editor-save-reason").assertIsDisplayed()
    }

    @Test
    fun aValidDraftSavesWhatWasTyped() {
        var saved: EventDraft? = null
        show(canSave = true, onSave = { saved = it })
        compose.onNodeWithTag("editor-save-reason").assertDoesNotExist()
        compose.onNodeWithTag("editor-title").performTextInput("Standup")
        compose.onNodeWithTag("editor-save").assertIsEnabled().performClick()
        assertEquals("Standup", saved?.title)
    }

    @Test
    fun weeklyKeepsTheStartsDayAndAllDayHidesTimes() {
        show(canSave = true)
        compose.onNodeWithTag("repeat-WEEKLY").scrollIntoView().performClick()
        // The start's own weekday is always one of them: the core counts from it.
        compose.onNodeWithTag("weekday-${DayOfWeek.MONDAY.name}").scrollIntoView().assertIsSelected().assertIsNotEnabled()
        compose.onNodeWithTag("weekday-${DayOfWeek.FRIDAY.name}").scrollIntoView().performClick().assertIsSelected()
        compose.onNodeWithTag("editor-save").assertIsEnabled()

        compose.onNodeWithTag("editor-start-time").scrollIntoView().assertIsDisplayed()
        compose.onNodeWithTag("editor-zone").scrollIntoView().assertIsDisplayed()
        compose.onNodeWithTag("editor-all-day").scrollIntoView().performClick()
        compose.onNodeWithTag("editor-start-time").assertDoesNotExist()
        compose.onNodeWithTag("editor-zone").assertDoesNotExist()
    }

    @Test
    fun anEndBeforeTheStartIsShownAndBlocksSaving() {
        show(canSave = true, initial = draft.copy(endTime = LocalTime.of(8, 0), repeat = RepeatPreset.NONE))
        compose.onNodeWithTag("editor-error-order").assertIsDisplayed()
        compose.onNodeWithTag("editor-save").assertIsNotEnabled()
    }

    @Test
    fun aConfigurationChangeKeepsWhatWasTyped() {
        val restorer = StateRestorationTester(compose)
        restorer.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                EventEditorScreen(draft, canSave = true, onSave = {}, onCancel = {})
            }
        }
        compose.onNodeWithTag("editor-title").performTextInput("Standup")
        compose.onNodeWithTag("repeat-WEEKLY").scrollIntoView().performClick()
        restorer.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("editor-title").assert(hasText("Standup"))
        compose.onNodeWithTag("weekday-${DayOfWeek.MONDAY.name}").scrollIntoView().assertIsDisplayed()
    }

    @Test
    fun allDayIsOneLabelledSwitch() {
        show(canSave = true)
        compose.onNodeWithTag("editor-all-day")
            .assert(hasText("All day"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(isToggleable())
            .assertIsOff()
            .performClick()
            .assertIsOn()
        compose.onNodeWithTag("editor-start-time").assertDoesNotExist()
    }

    @Test
    fun backLeavesTheEditorLikeCancel() {
        var cancelled = false
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                EventEditorScreen(draft, canSave = true, onSave = {}, onCancel = { cancelled = true })
            }
        }
        compose.onNodeWithTag("editor-title").performTextInput("Standup")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertTrue("Back did not leave the editor through Cancel", cancelled)
    }
}
