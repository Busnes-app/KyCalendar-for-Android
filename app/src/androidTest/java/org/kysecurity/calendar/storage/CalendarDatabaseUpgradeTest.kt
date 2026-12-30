package org.kysecurity.calendar.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** A database an installed version left is opened by this one with everything in it. */
class CalendarDatabaseUpgradeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val file = context.getDatabasePath("${CalendarDatabase.PREFIX}upgrade.db")

    @Before
    @After
    fun clean() { SQLiteDatabase.deleteDatabase(file) }

    @Test
    fun version4KeepsItsRowsAndKnowsNoNewestKeyYet() {
        val schema = InstrumentationRegistry.getInstrumentation().context.assets
            .open("${CalendarDatabase::class.java.name}/4.json").use { JSONObject(it.readBytes().decodeToString()) }.getJSONObject("database")
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val tables = schema.getJSONArray("entities")
            for (i in 0 until tables.length()) tables.getJSONObject(i).let { db.execSQL(it.getString("createSql").replace("\${TABLE_NAME}", it.getString("tableName"))) }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO sync_state (calendar, token, restoring) VALUES ('cal', 't7', 1)")
            db.execSQL("INSERT INTO objects VALUES ('cal', 'n1', 'e1', 2, x'01', x'02', 1, 0)")
            db.version = 4
        }
        val db = CalendarDatabase.open(context, "upgrade")!!
        try {
            val dao = db.dao()
            assertEquals("t7", dao.token("cal"))
            assertEquals(1, dao.restoring("cal"))
            assertEquals(0L, dao.newestKey("cal"))
            assertEquals("e1", dao.objectRow("cal", "n1")!!.etag)
            dao.setNewestKey("cal", 3)
            dao.setToken("cal", "t8")
            assertEquals("a new token forgot the newest key", 3L, dao.newestKey("cal"))
        } finally {
            db.close()
        }
    }
}
