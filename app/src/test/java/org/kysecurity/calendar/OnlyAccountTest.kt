package org.kysecurity.calendar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.IOException

class OnlyAccountTest {
    @Test
    fun oneOfSeveralAccountsIsNeverPicked() {
        assertNull(onlyAccountIn(listOf("androidx.work.workdb")))
        assertEquals("aa", onlyAccountIn(listOf("calendar-aa.db", "calendar-aa.db-wal", "androidx.work.workdb")))
        assertThrows(IOException::class.java) { onlyAccountIn(listOf("calendar-aa.db", "calendar-bb.db")) }
    }
}
