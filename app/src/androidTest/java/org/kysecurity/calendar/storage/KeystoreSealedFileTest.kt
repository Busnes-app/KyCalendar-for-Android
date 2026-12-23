package org.kysecurity.calendar.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** The files a sign-out relies on, on a real file system: writing out a directory must work there. */
class KeystoreSealedFileTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun aSealedFileIsReplacedAndDeleted() {
        val file = KeystoreSealedFile(context, "sealed_test")
        file.delete()
        assertNull(file.read())
        file.write(byteArrayOf(1))
        file.write(byteArrayOf(2))
        assertArrayEquals(byteArrayOf(2), KeystoreSealedFile(context, "sealed_test").read())
        file.delete()
        assertNull(file.read())
    }

    @Test
    fun aMarkIsSetAndCleared() {
        val file = File(context.noBackupFilesDir, "mark_test")
        MarkFile(file).set("a")
        assertEquals("a", MarkFile(file).read())
        MarkFile(file).clear()
        assertNull(MarkFile(file).read())
    }
}
