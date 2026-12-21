package org.kysecurity.calendar.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
 * picker labels, and picker segments of one height.
 */
@RunWith(AndroidJUnit4::class)
class CalendarReadabilityTest {
    @get:Rule
    val compose = createComposeRule()

    private val zone = ZoneId.of("Europe/London")
    // Tuesday 15 December 2026: titles this year carry no year.
    private val today = LocalDate.of(2026, 12, 15)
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
    )

    private fun show(fontScale: Float) {
        CalendarTextMetrics.clear()
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                CalendarTheme(ThemeSelection(org.kysecurity.calendar.BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                    Box(Modifier.requiredWidth(360.dp)) {
                        CalendarScreen(events, today, zone, header = { Box {} })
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
            assertTrue("segment height $h is under 48 dp", h >= 48.dp)
            assertTrue("segment heights differ: $heights", abs((h - heights.first()).value) < 0.5f)
        }

        // Agenda last, after Month, so its title lays out again.
        for (v in listOf(CalendarView.WEEK, CalendarView.WORK_WEEK, CalendarView.DAY, CalendarView.MONTH, CalendarView.AGENDA)) {
            compose.onNodeWithTag("view-${v.name}").performScrollTo().performClick()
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
            CalendarTextMetrics.startingWith("day-head-").forEach { (k, l) -> assertReadable(k, l) }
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

    @Test
    fun atNormalFontScale() = readable(1.0f)

    @Test
    fun atOneAndAHalf() = readable(1.5f)

    @Test
    fun atDouble() = readable(2.0f)
}
