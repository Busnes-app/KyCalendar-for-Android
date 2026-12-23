package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.view.Occurrence
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

/**
 * Readability on a 360 dp phone (the Moto G Play) at font scales 1.0, 1.5 and 2.0: no word broken
 * across lines, nothing cut off without an ellipsis, a full week title, one-line hour labels and
 * picker labels, and picker segments of one height; the hour gutter pinned while days scroll,
 * every date shown, the grid opening on the working day, and all five views in view at 1x.
 */
@RunWith(AndroidJUnit4::class)
class CalendarReadabilityTest {
    @get:Rule
    val compose = createComposeRule()

    private val zone = ZoneId.of("Europe/London")
    // Tuesday 15 December 2026: titles this year carry no year.
    private val today = LocalDate.of(2026, 12, 15)
    private fun at(key: String, title: String, day: Int, h: Int, m: Int, minutes: Long) = Occurrence(
        key, title, "Work",
        LocalDateTime.of(2026, 12, day, h, m).atZone(zone).let { Occurrence.Timed(it.toInstant(), it.plusMinutes(minutes).toInstant()) },
    )

    // Friday 18 December: the last weekday column, scrolled to at large text.
    private val friday = at("f", "Review", 18, 9, 0, 60)
    // Monday 14 December: the first weekday column.
    private val monday = at("m", "Standup", 14, 9, 0, 60)

    private val events = listOf(
        Occurrence(
            "a", "Team sync", "Work",
            Occurrence.Timed(LocalDateTime.of(2026, 12, 15, 10, 0).atZone(zone).toInstant(), LocalDateTime.of(2026, 12, 15, 10, 30).atZone(zone).toInstant()),
        ),
        Occurrence("h", "Holiday", "Holidays", Occurrence.AllDay(today.plusDays(1), today.plusDays(2))),
        Occurrence(
            "q", "Quarterly planning review", "Work",
            Occurrence.Timed(LocalDateTime.of(2026, 12, 17, 9, 0).atZone(zone).toInstant(), LocalDateTime.of(2026, 12, 17, 11, 0).atZone(zone).toInstant()),
        ),
        friday,
        monday,
    )

    // What the screen shows; a test changes it rather than setting content twice.
    private val shown = mutableStateOf(emptyList<Occurrence>())

    @Before
    fun record() {
        CalendarTextMetrics.recording = true
    }

    @After
    fun stopRecording() {
        CalendarTextMetrics.recording = false
    }

    private fun show(fontScale: Float) {
        CalendarTextMetrics.clear()
        shown.value = events
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                CalendarTheme(ThemeSelection(org.kysecurity.calendar.BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                    Box(Modifier.requiredWidth(360.dp).testTag("screen")) {
                        CalendarScreen(shown.value, today, zone, header = { Box {} })
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun assertReadable(key: String, layout: CalendarTextMetrics.Layout) {
        assertTrue("$key \"${layout.text}\" breaks inside a word", layout.breaksBetweenWords)
        assertFalse("$key \"${layout.text}\" is cut off without an ellipsis", layout.clipped)
    }

    private fun readable(fontScale: Float) {
        show(fontScale)

        // Picker: every label on one line in full, every segment the same height, at least 48 dp.
        val heights = CalendarView.entries.map { v ->
            val label = CalendarTextMetrics["view-label-${v.name}"]
            assertNotNull("no layout for the ${v.name} label", label)
            assertEquals("${v.name} label lines", 1, label!!.lineCount)
            assertFalse("${v.name} label is ellipsized", label.ellipsized)
            assertFalse("${v.name} label is cut off", label.clipped)
            compose.onNodeWithTag("view-${v.name}").getUnclippedBoundsInRoot().let { it.bottom - it.top }
        }
        heights.forEach { h ->
            // Whole pixels: 48 dp comes back as 47.999992 dp on some densities.
            assertTrue("segment height $h is under 48 dp", h.value > 47.99f)
            assertTrue("segment heights differ: $heights", abs((h - heights.first()).value) < 0.5f)
        }

        // Agenda last, after Month, so its title lays out again.
        for (v in listOf(CalendarView.WEEK, CalendarView.WORK_WEEK, CalendarView.DAY, CalendarView.MONTH, CalendarView.AGENDA)) {
            compose.onNodeWithTag("view-${v.name}").scrollIntoView().performClick()
            compose.waitForIdle()
            val title = CalendarTextMetrics["title"]
            assertNotNull("no title layout in ${v.name}", title)
            assertReadable("${v.name} title", title!!)
            if (v == CalendarView.WEEK || v == CalendarView.WORK_WEEK) {
                // A compact range ("Dec 13 – 19") shows in full, without this year's number.
                assertFalse("${v.name} title \"${title.text}\" is ellipsized", title.ellipsized)
                assertFalse("${v.name} title \"${title.text}\" names this year", title.text.contains("2026"))
            }
            CalendarTextMetrics.startingWith("event-title-").forEach { (k, l) -> assertReadable(k, l) }
            CalendarTextMetrics.startingWith("day-name-").forEach { (k, l) -> assertReadable(k, l) }
            CalendarTextMetrics.startingWith("day-number-").forEach { (k, l) -> assertReadable(k, l) }
            if (v == CalendarView.WEEK || v == CalendarView.WORK_WEEK || v == CalendarView.DAY) {
                val hours = CalendarTextMetrics.startingWith("hour-")
                assertEquals("hour labels", 24, hours.size)
                hours.forEach { (k, l) ->
                    assertEquals("$k \"${l.text}\" wraps", 1, l.lineCount)
                    assertFalse("$k \"${l.text}\" is ellipsized", l.ellipsized)
                    assertFalse("$k \"${l.text}\" is cut off", l.clipped)
                }
            }
        }
    }

    private fun week(v: CalendarView = CalendarView.WEEK) {
        compose.onNodeWithTag("view-${v.name}").scrollIntoView().performClick()
        compose.waitForIdle()
    }

    /** The hours stay in view when the days scroll sideways (to Friday, at large text). */
    private fun hoursStayPut(fontScale: Float) {
        show(fontScale)
        week()
        val before = compose.onNodeWithTag("hour-9", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithTag("event-f").scrollIntoView().assertIsDisplayed()
        val after = compose.onNodeWithTag("hour-9", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("the hour gutter moved sideways: $before -> $after", abs((after.left - before.left).value) < 0.5f)
    }

    /** Every day heading shows its date in full, on its own line under the weekday. */
    private fun datesAlwaysShow(fontScale: Float) {
        show(fontScale)
        for (v in listOf(CalendarView.WEEK, CalendarView.WORK_WEEK)) {
            week(v)
            val numbers = CalendarTextMetrics.startingWith("day-number-")
            assertTrue("no day numbers in ${v.name}", numbers.isNotEmpty())
            numbers.forEach { (k, l) ->
                assertEquals("$k shows its date", k.substringAfterLast('-').trimStart('0'), l.text)
                assertEquals("$k lines", 1, l.lineCount)
                assertFalse("$k \"${l.text}\" is ellipsized", l.ellipsized)
                assertFalse("$k \"${l.text}\" is cut off", l.clipped)
            }
            CalendarTextMetrics.startingWith("day-name-").forEach { (k, l) -> assertReadable(k, l) }
        }
    }

    /** The grid opens at 8 AM, or on the hour of an earlier event. */
    private fun opensOnTheWorkingDay(fontScale: Float) {
        show(fontScale)
        week()
        compose.onNodeWithTag("hour-8", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("hour-6", useUnmergedTree = true).assertIsNotDisplayed()

        // An event at 6:15 on Wednesday moves the opening to 6 AM.
        shown.value = events + at("gym", "Gym", 16, 6, 15, 45)
        compose.waitForIdle()
        compose.onNodeWithTag("hour-6", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("hour-4", useUnmergedTree = true).assertIsNotDisplayed()
    }

    /** A new view starts at its first day: Week never keeps Work week's sideways scroll to Friday. */
    private fun aNewViewStartsAtItsFirstDay(fontScale: Float) {
        show(fontScale)
        fun mondayLeft() = compose.onNodeWithTag("event-m").assertExists().getUnclippedBoundsInRoot().left
        week()
        val fresh = mondayLeft()
        week(CalendarView.WORK_WEEK)
        val workWeek = mondayLeft()
        compose.onNodeWithTag("event-f").scrollIntoView().assertIsDisplayed()
        assertTrue("Work week did not scroll sideways to Friday", mondayLeft() < workWeek - 1.dp)
        week()
        val back = mondayLeft()
        assertTrue("Week reopened scrolled sideways: Monday at $back, fresh at $fresh", abs((back - fresh).value) < 0.5f)
    }

    @Test
    fun aNewViewStartsAtItsFirstDayAtOneAndAHalf() = aNewViewStartsAtItsFirstDay(1.5f)

    @Test
    fun aNewViewStartsAtItsFirstDayAtDouble() = aNewViewStartsAtItsFirstDay(2.0f)

    /**
     * A title that fell back to one line because a word did not fit wraps again when its space
     * widens, as an event's lane does when a sync removes the event beside it.
     */
    @Test
    fun aTitleWrapsAgainWhenItsSpaceWidens() {
        CalendarTextMetrics.clear()
        val width = mutableStateOf(40.dp)
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, 1f)) {
                CalendarTheme(ThemeSelection(org.kysecurity.calendar.BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                    Box(Modifier.requiredWidth(width.value)) {
                        WordSafeText("Quarterly planning", MaterialTheme.typography.bodyMedium, maxLines = 2, metricsKey = "widens")
                    }
                }
            }
        }
        compose.waitForIdle()
        val narrow = CalendarTextMetrics["widens"]!!
        assertEquals("a word wider than 40 dp gives one line", 1, narrow.lineCount)
        assertTrue("the one line is ellipsized", narrow.ellipsized)

        width.value = 110.dp
        compose.waitForIdle()
        val wide = CalendarTextMetrics["widens"]!!
        assertEquals("at 110 dp the title wraps between its words", 2, wide.lineCount)
        assertFalse("at 110 dp the title is not ellipsized", wide.ellipsized)
        assertReadable("widens", wide)
    }

    /** At 1x on 360 dp the five segments fit without scrolling, Month's start included. */
    @Test
    fun thePickerFitsAtNormalFontScale() {
        show(1.0f)
        val screen = compose.onNodeWithTag("screen").getUnclippedBoundsInRoot()
        CalendarView.entries.forEach { v ->
            val b = compose.onNodeWithTag("view-${v.name}").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("${v.name} starts off screen: $b in $screen", b.left >= screen.left + 15.5.dp)
            assertTrue("${v.name} ends off screen: $b in $screen", b.right <= screen.right - 15.5.dp)
        }
    }

    @Test
    fun hoursStayPutAtOneAndAHalf() = hoursStayPut(1.5f)

    @Test
    fun hoursStayPutAtDouble() = hoursStayPut(2.0f)

    @Test
    fun datesShowAtNormalFontScale() = datesAlwaysShow(1.0f)

    @Test
    fun datesShowAtOneAndAHalf() = datesAlwaysShow(1.5f)

    @Test
    fun datesShowAtDouble() = datesAlwaysShow(2.0f)

    @Test
    fun opensOnTheWorkingDayAtNormalFontScale() = opensOnTheWorkingDay(1.0f)

    @Test
    fun opensOnTheWorkingDayAtOneAndAHalf() = opensOnTheWorkingDay(1.5f)

    @Test
    fun opensOnTheWorkingDayAtDouble() = opensOnTheWorkingDay(2.0f)

    @Test
    fun atNormalFontScale() = readable(1.0f)

    @Test
    fun atOneAndAHalf() = readable(1.5f)

    @Test
    fun atDouble() = readable(2.0f)
}
