package org.kysecurity.calendar.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
        MarkFile(file).set("a")
        MarkFile(file).set("b") // again is fine
        assertEquals("b", MarkFile(file).read())
        assertEquals(listOf("mark"), dir.list()!!.toList())
        MarkFile(file).clear()
        MarkFile(file).clear()
        assertNull(MarkFile(file).read())
    }

    @Test
    fun aMarkThatCannotBeWrittenIsNotSet() {
        val mark = MarkFile(File(dir, "missing/mark"))
        assertThrows(IOException::class.java) { mark.set("a") }
        assertNull(mark.read())
    }

    @Test
    fun aMarkThatCannotBeReadStillCounts() {
        val file = File(dir, "mark").also { it.mkdir() } // reading a directory fails
        assertEquals("", MarkFile(file).read())
        assertThrows(IOException::class.java) { MarkFile(File(dir, "mark")).also { File(file, "x").writeText("") }.set("a") }
        assertEquals("", MarkFile(file).read())
        assertEquals(listOf("mark"), dir.list()!!.toList(), "a half-written mark stayed")
    }
}
