package org.kysecurity.calendar.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.BuildConfig
import org.kysecurity.calendar.core.view.TaskDraft
import org.kysecurity.calendar.core.view.TaskPriority
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class TaskEditorScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val draft = TaskDraft(dueDate = LocalDate.of(2026, 12, 21), zone = ZoneId.of("Europe/London"))

    private fun show(canSave: Boolean, initial: TaskDraft = draft, onCancel: () -> Unit = {}, onSave: (TaskDraft) -> Unit = {}) {
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                TaskEditorScreen(initial, canSave, onSave, onCancel)
            }
        }
    }

    @Test
    fun saveWaitsForSetupAndSaysWhy() {
        show(canSave = false)
        compose.onNodeWithTag("task-title").performTextInput("Send the report")
        compose.onNodeWithTag("task-save").assertIsNotEnabled().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("task-save-reason").assertIsDisplayed()
    }

    @Test
    fun aTitleIsNeededAndSavingKeepsWhatWasChosen() {
        var saved: TaskDraft? = null
        show(canSave = true, onSave = { saved = it })
        compose.onNodeWithTag("task-save-reason").assertDoesNotExist()
        compose.onNodeWithTag("task-save").assertIsNotEnabled()
        compose.onNodeWithTag("task-title").performTextInput("Send the report")
        compose.onNodeWithTag("task-done").performClick()
        compose.onNodeWithTag("priority-HIGH").scrollIntoView().performClick()
        compose.onNodeWithTag("task-save").assertIsEnabled().performClick()
        assertEquals(Triple("Send the report", true, TaskPriority.HIGH), saved?.let { Triple(it.title, it.done, it.priority) })
        assertEquals(LocalDate.of(2026, 12, 21), saved?.dueDate)
    }

    @Test
    fun doneIsOneCheckboxTargetForTalkBack() {
        show(canSave = true)
        compose.onNodeWithTag("task-done")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            .assertHeightIsAtLeast(48.dp)
            .assertIsOff()
            .performClick()
            .assertIsOn()
    }

    @Test
    fun removingTheDueDateAlsoRemovesItsTime() {
        var saved: TaskDraft? = null
        show(canSave = true, initial = draft.copy(title = "Pay rent", dueTime = LocalTime.of(17, 0)), onSave = { saved = it })
        compose.onNodeWithTag("task-due-time").assertIsDisplayed()
        compose.onNodeWithTag("task-clear-due").performClick()
        compose.onNodeWithTag("task-due-time").assertDoesNotExist()
        compose.onNodeWithTag("task-clear-due").assertDoesNotExist()
        compose.onNodeWithTag("task-save").performClick()
        assertEquals(null to null, saved?.let { it.dueDate to it.dueTime })
    }

    @Test
    fun theDraftSurvivesAConfigurationChange() {
        val restore = StateRestorationTester(compose)
        restore.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                TaskEditorScreen(draft, canSave = true, onSave = {}, onCancel = {})
            }
        }
        compose.onNodeWithTag("task-title").performTextReplacement("Send the report")
        compose.onNodeWithTag("task-done").performClick()
        compose.onNodeWithTag("priority-LOW").scrollIntoView().performClick()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("task-title").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("Send the report")))
        compose.onNodeWithTag("task-done").assertIsOn()
        compose.onNodeWithTag("priority-LOW").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
    }

    @Test
    fun backLeavesTheEditorLikeCancel() {
        var cancelled = false
        show(canSave = true, onCancel = { cancelled = true })
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertTrue(cancelled)
    }
}
