package org.kysecurity.calendar.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.BuildConfig
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Leaving the editor returns to the view and date the person was browsing. */
@RunWith(AndroidJUnit4::class)
class DemoCalendarHostTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun theCalendarKeepsItsViewAndDateAcrossTheEditor() {
        val today = LocalDate.of(2026, 12, 15)
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                DemoCalendarHost(emptyList(), today, ZoneId.of("Europe/London"), onExit = {})
            }
        }
        compose.onNodeWithTag("view-MONTH").performClick()
        compose.onNodeWithContentDescription("Next").performClick()
        compose.onNodeWithText("January 2027").assertExists()

        compose.onNodeWithTag("new-item").performClick()
        compose.onNodeWithTag("new-event").performClick()
        compose.onNodeWithTag("editor-title").assertExists()
        compose.onNodeWithText("Cancel").performClick()

        compose.onNodeWithTag("view-MONTH").assertIsSelected()
        compose.onNodeWithText("January 2027").assertExists()

        compose.onNodeWithTag("new-item").performClick()
        compose.onNodeWithTag("new-task").performClick()
        compose.onNodeWithTag("task-title").assertExists()
        // A new task is due on the day being browsed.
        compose.onNodeWithTag("task-due-date").assert(hasStateDescription(LocalDate.of(2027, 1, 15)))
        compose.onNodeWithText("Cancel").performClick()

        compose.onNodeWithTag("view-MONTH").assertIsSelected()
        compose.onNodeWithText("January 2027").assertExists()
    }

    private fun hasStateDescription(day: LocalDate) = SemanticsMatcher.expectValue(
        SemanticsProperties.StateDescription,
        day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.getDefault())),
    )
}
