package org.kysecurity.calendar.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** A version 1 store opens as version 2 with its rows and queued writes kept. */
@RunWith(AndroidJUnit4::class)
class CalendarMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val account = "migration-test"

    @After
    fun delete() {
        context.deleteDatabase("calendar-$account.db")
    }

    @Test
    fun v1OpensAsV2() {
        val file = context.getDatabasePath("calendar-$account.db").also { it.parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            // The version 1 tables, from schemas/…/1.json.
            db.execSQL("CREATE TABLE objects (calendar TEXT NOT NULL, name TEXT NOT NULL, etag TEXT NOT NULL, partsVersion INTEGER NOT NULL, skeleton TEXT NOT NULL, sealed BLOB NOT NULL, verified INTEGER NOT NULL, PRIMARY KEY(calendar, name))")
            db.execSQL("CREATE TABLE quarantine (calendar TEXT NOT NULL, name TEXT NOT NULL, etag TEXT NOT NULL, PRIMARY KEY(calendar, name, etag))")
            db.execSQL("CREATE TABLE outbox (seq INTEGER NOT NULL, calendar TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, ifMatch TEXT, body BLOB, PRIMARY KEY(seq))")
            db.execSQL("CREATE TABLE sync_state (calendar TEXT NOT NULL, token TEXT NOT NULL, PRIMARY KEY(calendar))")
            db.execSQL("INSERT INTO objects VALUES ('cal', 'a', 'e1', 1, 'skel', x'0102', 1)")
            db.execSQL("INSERT INTO outbox VALUES (1, 'cal', 'a', 'DELETE', 'e1', NULL)")
            db.execSQL("INSERT INTO sync_state VALUES ('cal', 't1')")
            db.version = 1
        }
        val db = CalendarDatabase.open(context, account)
        try {
            val store = RoomLocalStore(db.dao())
            val row = store.get("cal", "a")!!
            assertEquals("e1", row.obj.etag)
            assertFalse("a row that can't be opened stayed verified", row.verified)
            assertEquals("a", store.outbox().single().name)
            assertNull("the feed doesn't start again", store.syncToken("cal"))
        } finally {
            db.close()
        }
    }
}
