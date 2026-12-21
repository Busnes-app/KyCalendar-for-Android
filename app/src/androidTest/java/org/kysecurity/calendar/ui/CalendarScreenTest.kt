package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.view.Occurrence
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** The calendar views' semantics (design §10), at font scales 1.0, 1.5 and 2.0. */
@RunWith(AndroidJUnit4::class)
class CalendarScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val zone = ZoneId.of("Europe/London")
    private val today = LocalDate.of(2026, 12, 15)
    private val sync = Occurrence(
        "a", "Team sync", "Work",
        Occurrence.Timed(LocalDateTime.of(2026, 12, 15, 10, 0).atZone(zone).toInstant(), LocalDateTime.of(2026, 12, 15, 10, 30).atZone(zone).toInstant()),
    )
    private val holiday = Occurrence("h", "Holiday", "Holidays", Occurrence.AllDay(today.plusDays(1), today.plusDays(2)))
    // Saturday 19 December: in Week, never in Work week.
    private val weekend = Occurrence("s", "Market", "Home", Occurrence.AllDay(today.plusDays(4), today.plusDays(5)))

    private fun show(fontScale: Float) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                CalendarTheme(ThemeSelection(org.kysecurity.calendar.BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                    CalendarScreen(listOf(sync, holiday, weekend), today, zone, header = { Box {} })
                }
            }
        }
    }

    private fun everyViewSpeaksAndSwitches(fontScale: Float) {
        show(fontScale)
        // The agenda is the default: one row per event, with its full label and a 48 dp target.
        compose.onNodeWithTag("agenda-$today/a").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription("Team sync", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Work calendar", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("agenda-${today.plusDays(1)}/h").assertIsDisplayed()

        // The picker scrolls sideways at large text, so each segment is brought into view first.
        compose.onNodeWithTag("view-DAY").performScrollTo().performClick()
        compose.onNodeWithTag("event-a").performScrollTo().assertIsDisplayed()

        compose.onNodeWithTag("view-WEEK").performScrollTo().performClick()
        compose.onNodeWithTag("event-h").assertExists()
        // At large text the week's days scroll sideways, so Saturday may sit off screen.
        compose.onNodeWithTag("event-s").assertExists()

        // Work week is Week without the weekend: the weekday events, never Saturday's.
        compose.onNodeWithTag("view-WORK_WEEK").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("event-a").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("event-h").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithTag("event-s").assertCountEquals(0)

        // A month day speaks its date and event count, and opens that day.
        compose.onNodeWithTag("view-MONTH").performScrollTo().performClick()
        compose.onNodeWithTag("day-$today").assert(hasContentDescription("1 event", substring = true))
        compose.onNodeWithTag("day-$today").performClick()
        compose.onNodeWithTag("event-a").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun atNormalFontScale() = everyViewSpeaksAndSwitches(1.0f)

    @Test
    fun atOneAndAHalf() = everyViewSpeaksAndSwitches(1.5f)

    @Test
    fun atDouble() = everyViewSpeaksAndSwitches(2.0f)
}
