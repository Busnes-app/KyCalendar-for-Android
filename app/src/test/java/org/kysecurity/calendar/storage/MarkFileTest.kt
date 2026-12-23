package org.kysecurity.calendar.storage

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class MarkFileTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun aMarkOutlivesItsObjectUntilCleared() {
        val file = File(dir, "mark")
        MarkFile(file).set()
        MarkFile(file).set() // again is fine
        assertTrue(MarkFile(file).isSet())
        MarkFile(file).clear()
        MarkFile(file).clear()
        assertFalse(MarkFile(file).isSet())
    }

    @Test
    fun aMarkThatCannotBeWrittenIsNotSet() {
        val mark = MarkFile(File(dir, "missing/mark"))
        assertThrows(IOException::class.java) { mark.set() }
        assertFalse(mark.isSet())
    }
}
