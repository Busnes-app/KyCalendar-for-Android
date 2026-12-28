package org.kysecurity.calendar.remind

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.CalendarApp
import org.kysecurity.calendar.GoCoreExpander
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.remind.Reminders
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.SealedFile
import org.kysecurity.calendar.core.sync.RowSeal
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.storage.CalendarDatabase
import org.kysecurity.calendar.storage.RoomLocalStore
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

/** Android's alarm wakes the app, and what then shows says only when something starts. */
@RunWith(AndroidJUnit4::class)
class ReminderDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<CalendarApp>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val db = Room.inMemoryDatabaseBuilder(app, CalendarDatabase::class.java).build()
    private val store = RoomLocalStore(db.dao(), RowSeal(ByteArray(32) { 7 }))
    private val phone = ReminderNotifications(app)
    private val file = object : SealedFile {
        @Volatile
        var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) {
            this.bytes = bytes
        }
        override fun delete() {
            bytes = null
        }
    }
    private val reminders = Reminders(
        { "aa" }, Generation(), { file }, { store }, GoCoreExpander, phone, System::currentTimeMillis, ZoneId::systemDefault,
    )
    private val woken = AtomicInteger()

    @Before
    fun start() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        phone.clear()
        app.tickReminders = {
            reminders.tick()
            woken.incrementAndGet()
        }
        store.putCalendars(listOf(ServerCalendar("cal", "personal", "owner", "", listOf("VEVENT"), null, rotateRequired = false, subscribed = false, archived = false)))
        reminders.signedInAs("aa", "mailto:me@example.com")
        reminders.answer(true)
        reminders.setLead(0)
    }

    @After
    fun stop() {
        app.tickReminders = {}
        phone.clear()
        db.close()
    }

    private fun event(start: Instant) = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).let { utc ->
        ServerObject(
            "cal", "a", "1", 1,
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//test//EN\r\nBEGIN:VEVENT\r\nUID:secret-uid\r\nDTSTAMP:20261201T000000Z\r\n" +
                "DTSTART:${utc.format(start)}\r\nDTEND:${utc.format(start.plusSeconds(3600))}\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n",
            byteArrayOf(1), "secret-uid", "VEVENT",
        )
    }

    private fun until(what: String, done: () -> Boolean) {
        val limit = System.currentTimeMillis() + 60_000
        while (!done()) {
            assertTrue(what, System.currentTimeMillis() < limit)
            Thread.sleep(100)
        }
    }

    @Test
    fun theAlarmRingsAtTheStartAndSaysOnlyTheTime() {
        assertTrue("Android lets a calendar ring on time", phone.exact)
        assertTrue(phone.allowed)
        val start = Instant.ofEpochSecond(System.currentTimeMillis() / 1000 + 5)
        store.putServed(event(start))
        reminders.tick()
        assertEquals(emptySet<String>(), phone.shown())

        until("the alarm didn't ring") { phone.shown().isNotEmpty() }
        assertTrue("it rang before the start", System.currentTimeMillis() >= start.toEpochMilli())
        assertEquals(setOf("at-${start.toEpochMilli()}"), phone.shown())
        val shown = notifications.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_PRIVATE, shown.visibility)
        assertEquals(app.getString(R.string.reminder_channel), shown.publicVersion.extras.getString(Notification.EXTRA_TITLE))
        val title = shown.extras.getString(Notification.EXTRA_TITLE).orEmpty()
        assertTrue(title, title.startsWith(app.getString(R.string.reminder_at, "")))
        for (one in listOf(shown, shown.publicVersion)) assertFalse("secret" in one.toString() + one.extras.toString())

        store.delete("cal", "a")
        reminders.tick()
        until("a deleted event's reminder stayed") { phone.shown().isEmpty() }
    }

    @Test
    fun anEventDeletedMeanwhileDoesNotRing() {
        store.putServed(event(Instant.ofEpochSecond(System.currentTimeMillis() / 1000 + 4)))
        reminders.tick()
        store.delete("cal", "a")
        // The alarm set for it still comes.
        until("the alarm didn't come") { woken.get() > 0 }
        assertEquals(emptySet<String>(), phone.shown())
    }
}
