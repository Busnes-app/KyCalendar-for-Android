package org.kysecurity.calendar.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.kysecurity.calendar.core.open.AccountChanged
import org.kysecurity.calendar.core.open.UnreadableRecord
import org.kysecurity.calendar.core.remind.ReminderChoices
import org.kysecurity.calendar.core.session.HostedSession
import org.kysecurity.calendar.core.session.LocalData
import org.kysecurity.calendar.core.session.PhoneTime
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.session.SignOut
import java.io.File
import java.security.KeyStore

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
        CalendarDatabase.open(context, id)!!.close()
        return sealed
    }

    @Test
    fun deletingOneAccountKeepsTheOther() {
        make("aa")
        val sealed = make("bb")
        stores.delete("aa", keepFloor = false)
        assertFalse(keyFile("aa").exists() || database("aa").exists())
        assertTrue(database("bb").exists())
        assertArrayEquals(byteArrayOf(5), stores.seal("bb")!!.open(sealed, place))
        stores.deleteAll()
        assertFalse(stores.any() || keyFile("bb").exists())
    }

    private fun aliases(kind: String) = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .aliases().toList().filter { it.startsWith("org.kysecurity.calendar.$kind.") }

    private fun keep(id: String) = stores.calendarKeys(id).apply {
        raise("floor $id".toByteArray())
        store("sign-in $id", "123", byteArrayOf(7))
    }

    @Test
    fun aConfirmedRemovalLeavesTheFloorAloneAndTheOtherAccountWhole() {
        keep("aa")
        keep("bb")
        stores.delete("aa", keepFloor = true)
        assertNull(stores.calendarKeys("aa").open("sign-in aa"))
        assertEquals("floor aa", String(stores.calendarKeys("aa").floor()))
        assertArrayEquals(byteArrayOf(7), stores.calendarKeys("bb").open("sign-in bb")!!.secret)
        assertTrue("an account's floor counts as something left", stores.any())

        stores.delete("aa", keepFloor = false)
        assertEquals(0, stores.calendarKeys("aa").floor().size)
        assertEquals("floor bb", String(stores.calendarKeys("bb").floor()))
        stores.deleteAll()
        assertEquals(emptyList<String>(), aliases("calendar_floor") + aliases("calendar_keys"))
    }

    /** The one part of an account that stays readable while the phone is locked: its address and the reminder choices. */
    @Test
    fun theAddressAndReminderChoicesGoAtASignOutAndAtAConfirmedRemoval() {
        for (keepFloor in listOf(false, true)) {
            for (id in listOf("aa", "bb")) stores.reminders(id).write(ReminderChoices("mailto:$id@example.com", answered = true).encode())
            assertTrue("they count as something left", stores.any())
            stores.delete("aa", keepFloor)
            assertNull("keepFloor $keepFloor", stores.reminders("aa").read())
            assertEquals(emptyList<String>(), aliases("reminders.aa"))
            assertEquals(emptyList<String>(), context.noBackupFilesDir.list()!!.filter { "aa" in it })
            assertEquals("mailto:bb@example.com", ReminderChoices.decode(stores.reminders("bb").read()!!).address)
        }
        stores.deleteAll()
        assertNull(stores.reminders("bb").read())
        assertEquals(emptyList<String>(), aliases("reminders"))
        assertFalse(stores.any())
    }

    @Test
    fun theSigningKeyAndTheTextGoAtASignOutAndAtAConfirmedRemoval() {
        for (keepFloor in listOf(false, true)) {
            for (id in listOf("aa", "bb")) {
                stores.writer(id).run { keep(make(), "sign-in $id") }
                stores.draft(id).write("text $id".toByteArray())
                stores.draftOver(id).set("over")
            }
            // A sign-in cut short, with a key that no file names.
            stores.writer("aa").make()
            assertEquals(2, aliases("calendar_writer.aa").size)
            assertTrue("they count as something left", stores.any())
            stores.delete("aa", keepFloor)
            assertEquals(emptyList<String>(), aliases("calendar_writer.aa") + aliases("calendar_draft.aa"))
            assertEquals(emptyList<String>(), context.noBackupFilesDir.list()!!.filter { "aa" in it })
            assertTrue(stores.writer("bb").has("sign-in bb"))
            assertEquals("text bb", String(stores.draft("bb").read()!!))
            assertEquals("over", stores.draftOver("bb").read())
        }
        stores.deleteAll()
        assertEquals(emptyList<String>(), aliases("calendar_writer") + aliases("calendar_draft"))
        assertFalse(stores.any())
    }

    @Test
    fun oneAccountsTextDoesNotOpenAsAnothers() {
        stores.draft("aa").write("text aa".toByteArray())
        fun file(id: String) = File(context.noBackupFilesDir, "calendar_draft.$id.bin")
        file("aa").copyTo(file("bb"))
        assertThrows(UnreadableRecord::class.java) { stores.draft("bb").read() }
        assertEquals("text aa", String(stores.draft("aa").read()!!))
    }

    @Test
    fun droppingTheKeysLeavesEveryFloor() {
        keep("aa")
        keep("bb")
        stores.dropCalendarKeys("aa")
        assertEquals(emptyList<String>(), aliases("calendar_keys.aa"))
        assertEquals("another account's keys went", 1, aliases("calendar_keys.bb").size)
        stores.dropCalendarKeys(null)
        assertEquals(emptyList<String>(), aliases("calendar_keys"))
        for (id in listOf("aa", "bb")) assertEquals("floor $id", String(stores.calendarKeys(id).floor()))
    }

    @Test
    fun anEarlierFloorPutBackOpensNothing() {
        keep("aa")
        val file = File(context.noBackupFilesDir, "calendar_floor.aa.bin")
        val earlier = file.readBytes()
        stores.calendarKeys("aa").raise("newer".toByteArray())
        assertEquals("one key for the one floor", 1, aliases("calendar_floor.aa").size)
        file.writeBytes(earlier)
        assertThrows(AccountChanged::class.java) { stores.calendarKeys("aa").floor() }
        assertArrayEquals(earlier, file.readBytes())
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
    fun aDatabaseThatCannotBeReadIsNotOpenAndStaysAsItIs() {
        make("aa")
        make("bb")
        val whole = database("aa").readBytes()
        // Not a database at all, one damaged behind its header, and one from a version without a migration.
        val broken = listOf(
            ByteArray(8_192) { 5 },
            whole.copyOf().also { it.fill(5, 100, it.size) },
            whole.copyOf().also { it[63] = 1 },
        )
        for ((i, bytes) in broken.withIndex()) {
            database("aa").writeBytes(bytes)
            assertNull("$i", CalendarDatabase.open(context, "aa"))
            assertArrayEquals("$i: the file was changed", bytes, database("aa").readBytes())
            assertNotNull("$i", stores.seal("aa"))
        }
        database("aa").writeBytes(whole)
        CalendarDatabase.open(context, "aa")!!.close()
        CalendarDatabase.open(context, "bb")!!.close()
    }

    @Test
    fun oneAccountsKeyDoesNotOpenAsAnothers() {
        make("aa")
        keyFile("aa").copyTo(keyFile("bb"))
        assertNull(stores.seal("bb"))
    }

    @Test
    fun aStoreWithoutItsKeyIsNeitherDeletedNorGivenANewOne() {
        make("aa")
        make("bb")
        assertTrue(keyFile("aa").delete())
        assertNull(stores.seal("aa"))
        assertFalse(keyFile("aa").exists())
        assertTrue(database("aa").exists() && database("bb").exists())
        // As a wipe cut short after the key went: the next try finishes it.
        stores.delete("aa", keepFloor = false)
        assertFalse(database("aa").exists())
        assertNotNull(stores.seal("aa"))
        assertNotNull(stores.seal("bb"))
    }

    /** Keystore lost the key for good: signing out needs none, and the next sign-in starts afresh. */
    @Test
    fun signingOutAndInMendsAStoreWhoseKeystoreKeyIsGone() {
        fun mark(name: String) = MarkFile(File(context.noBackupFilesDir, name)).also { it.clear() }
        val sessionFile = KeystoreSealedFile(context, "test_session").also { it.delete() }
        val keeper = SessionKeeper(
            "https://calendar.example", sessionFile, mark("test_ending"), mark("test_account"), mark("test_paused"), mark("test_removed"),
            data = object : LocalData {
                override fun wipe(storeId: String, keepFloor: Boolean) = stores.delete(storeId, keepFloor)
                override fun dropKeys(storeId: String?) = stores.dropCalendarKeys(storeId)
                override fun any() = stores.any()
                override fun wipeAll() = stores.deleteAll()
            },
            logout = { true },
        ) { PhoneTime(1_000, 1_000, 1) }
        val session = HostedSession("https://calendar.example", "t1", "u1", "o1", "s1")
        val id = session.storeId
        try {
            keeper.signedIn(session)
            make(id)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.apply {
                val alias = aliases().toList().single { id in it }
                deleteEntry(alias)
            }
            assertNull(stores.seal(id))
            assertTrue("deleted without a sign-out", database(id).exists() && keyFile(id).exists())

            assertEquals(SignOut.DONE, keeper.signOut())
            assertFalse(database(id).exists() || keyFile(id).exists())
            keeper.signedIn(HostedSession("https://calendar.example", "t2", "u1", "o1", "s1"))
            assertArrayEquals(byteArrayOf(5), stores.seal(id)!!.let { it.open(it.seal(byteArrayOf(5), place), place) })
        } finally {
            keeper.signOut()
            sessionFile.delete()
        }
    }
}
