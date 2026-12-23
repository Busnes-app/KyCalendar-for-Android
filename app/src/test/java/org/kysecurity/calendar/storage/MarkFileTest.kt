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

    @Test
    fun everyRenameAndDeletionIsWrittenOutInItsDirectory() {
        val file = File(dir, "mark")
        val synced = mutableListOf<String>()
        val mark = MarkFile(file) { d ->
            assertEquals(dir, d)
            synced += if (file.exists()) file.readText() else "gone"
        }
        mark.set("a")
        mark.set("b")
        mark.clear()
        assertEquals(listOf("a", "b", "gone"), synced)
    }

    @Test
    fun aMarkThatMayNotLastIsNotSetAndOneThatMayComeBackIsNotCleared() {
        val file = File(dir, "mark")
        var fails = true
        val mark = MarkFile(file) { if (fails) throw IOException("disk") }
        assertThrows(IOException::class.java) { mark.set("a") }
        assertNull(mark.read(), "a mark that was reported as not set is there")
        fails = false
        mark.set("a")
        fails = true
        assertThrows(IOException::class.java) { mark.clear() }
    }

    @Test
    fun aWriteStoppedOnTheWayLeavesTheMarkAsItWas() {
        val file = File(dir, "mark")
        for (half in listOf("", "ha", "whole")) {
            File(dir, "mark.tmp").writeText(half) // stopped before the rename
            assertNull(MarkFile(file).read())
        }
        MarkFile(file).set("a")
        File(dir, "mark.tmp").writeText("ha")
        assertEquals("a", MarkFile(file).read())
        MarkFile(file).clear()
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }
}
