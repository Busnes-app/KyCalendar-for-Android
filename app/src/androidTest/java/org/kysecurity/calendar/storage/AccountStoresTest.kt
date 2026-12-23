package org.kysecurity.calendar.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** One account's files go without touching another's, and an unreadable key deletes nothing. */
class AccountStoresTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stores = AccountStores(context)
    private val place = listOf("p")

    @Before
    @After
    fun clean() = stores.deleteAll()

    private fun keyFile(id: String) = File(context.noBackupFilesDir, "store_key.$id.bin")
    private fun database(id: String) = context.getDatabasePath("${CalendarDatabase.PREFIX}$id.db")

    private fun make(id: String): ByteArray {
        val sealed = stores.seal(id)!!.seal(byteArrayOf(5), place)
        CalendarDatabase.open(context, id).apply { openHelper.writableDatabase }.close()
        return sealed
    }

    @Test
    fun deletingOneAccountKeepsTheOther() {
        make("aa")
        val sealed = make("bb")
        stores.delete("aa")
        assertFalse(keyFile("aa").exists() || database("aa").exists())
        assertTrue(database("bb").exists())
        assertArrayEquals(byteArrayOf(5), stores.seal("bb")!!.open(sealed, place))
        stores.deleteAll()
        assertFalse(stores.any() || keyFile("bb").exists())
    }

    @Test
    fun anUnreadableKeyDeletesNothing() {
        make("aa")
        val damaged = keyFile("aa").readBytes().also { it[it.size - 1] = (it.last() + 1).toByte() }
        keyFile("aa").writeBytes(damaged)
        assertNull(stores.seal("aa"))
        assertTrue(database("aa").exists())
        assertArrayEquals(damaged, keyFile("aa").readBytes())
    }

    @Test
    fun oneAccountsKeyDoesNotOpenAsAnothers() {
        make("aa")
        keyFile("aa").copyTo(keyFile("bb"))
        assertNull(stores.seal("bb"))
    }

    @Test
    fun aStoreWithoutItsKeyIsReplacedAndNoOther() {
        make("aa")
        make("bb")
        assertTrue(keyFile("aa").delete())
        assertNotNull(stores.seal("aa"))
        assertEquals(listOf(false, true), listOf(database("aa").exists(), database("bb").exists()))
    }
}
