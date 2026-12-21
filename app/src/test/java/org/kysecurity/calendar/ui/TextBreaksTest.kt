package org.kysecurity.calendar.ui

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TextBreaksTest {
    @Test
    fun breaksBesideSpacesAndDashesAreBetweenWords() {
        // "Work week" laid out as "Work " / "week".
        assertTrue(TextBreaks.onlyBetweenWords("Work week", listOf(5, 9)))
        // "Dec 21 – 25" as "Dec 21 –" / " 25" and as "Dec 21 – " / "25".
        assertTrue(TextBreaks.onlyBetweenWords("Dec 21 – 25", listOf(8, 11)))
        assertTrue(TextBreaks.onlyBetweenWords("Dec 21 – 25", listOf(9, 11)))
        assertTrue(TextBreaks.onlyBetweenWords("Mon-Fri", listOf(4, 7)))
        // One line, and an empty layout, never break.
        assertTrue(TextBreaks.onlyBetweenWords("Agenda", listOf(6)))
        assertTrue(TextBreaks.onlyBetweenWords("", emptyList()))
    }

    @Test
    fun aBreakInsideAWordIsCaught() {
        // The device findings: "Mon" / "th", "Wee" / "k", "Wor" / "k week".
        assertFalse(TextBreaks.onlyBetweenWords("Month", listOf(3, 5)))
        assertFalse(TextBreaks.onlyBetweenWords("Week", listOf(3, 4)))
        assertFalse(TextBreaks.onlyBetweenWords("Work week", listOf(3, 9)))
        // An hour label wrapped as "8" / "AM" breaks at the space, so it is between words;
        // hour labels are held to one line by their own check.
        assertTrue(TextBreaks.onlyBetweenWords("8 AM", listOf(2, 4)))
        assertFalse(TextBreaks.onlyBetweenWords("Team sync", listOf(2, 9)))
    }
}
