package org.kysecurity.calendar.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.OutboxOp
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.StoredObject

/**
 * The offline store (design §5.2): Room on SQLite in credential-encrypted storage. Rows keep the
 * server's bytes as served (the readable skeleton and the sealed parts) with a `verified` flag;
 * nothing opened is ever written here. Quarantined rows live in their own table, never shown and
 * never sent back.
 */
@Entity(tableName = "objects", primaryKeys = ["calendar", "name"])
data class ObjectRow(
    val calendar: String,
    val name: String,
    val etag: String,
    val partsVersion: Long,
    val skeleton: String,
    val sealed: ByteArray,
    val verified: Boolean,
)

@Entity(tableName = "quarantine", primaryKeys = ["calendar", "name", "etag"])
data class QuarantineRow(val calendar: String, val name: String, val etag: String)

@Entity(tableName = "outbox", primaryKeys = ["seq"])
data class OutboxRow(
    val seq: Long,
    val calendar: String,
    val name: String,
    val kind: String,
    val ifMatch: String?,
    val body: ByteArray?,
)

@Entity(tableName = "sync_state", primaryKeys = ["calendar"])
data class SyncStateRow(val calendar: String, val token: String)

@Dao
interface CalendarDao {
    @Query("SELECT token FROM sync_state WHERE calendar = :calendar")
    fun token(calendar: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putToken(row: SyncStateRow)

    @Query("DELETE FROM sync_state WHERE calendar = :calendar")
    fun dropToken(calendar: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putObject(row: ObjectRow)

    @Query("DELETE FROM objects WHERE calendar = :calendar AND name = :name")
    fun deleteObject(calendar: String, name: String)

    @Query("DELETE FROM objects WHERE calendar = :calendar AND name = :name AND etag = :etag")
    fun deleteVersion(calendar: String, name: String, etag: String)

    @Query("DELETE FROM objects WHERE calendar = :calendar")
    fun clearCalendar(calendar: String)

    @Query("SELECT * FROM objects WHERE calendar = :calendar AND name = :name")
    fun objectRow(calendar: String, name: String): ObjectRow?

    @Query("SELECT * FROM objects WHERE NOT verified")
    fun unverified(): List<ObjectRow>

    @Query("SELECT * FROM objects WHERE calendar = :calendar AND verified")
    fun verified(calendar: String): List<ObjectRow>

    @Query("UPDATE objects SET verified = 1 WHERE calendar = :calendar AND name = :name AND etag = :etag")
    fun markVerified(calendar: String, name: String, etag: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putQuarantine(row: QuarantineRow)

    @Query("SELECT COUNT(*) FROM quarantine WHERE calendar = :calendar AND name = :name AND etag = :etag")
    fun quarantined(calendar: String, name: String, etag: String): Int

    @Query("SELECT COALESCE(MAX(seq), 0) FROM outbox")
    fun maxSeq(): Long

    @Insert
    fun insertOp(row: OutboxRow)

    @Query("SELECT * FROM outbox ORDER BY seq")
    fun outbox(): List<OutboxRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun replaceOp(row: OutboxRow)

    @Query("DELETE FROM outbox WHERE seq = :seq")
    fun dropOp(seq: Long)

    @Transaction
    fun quarantine(obj: ObjectRow) {
        // Only the version that failed: a newer one stored since stays, to be verified itself.
        deleteVersion(obj.calendar, obj.name, obj.etag)
        putQuarantine(QuarantineRow(obj.calendar, obj.name, obj.etag))
    }

    @Transaction
    fun enqueue(calendar: String, name: String, kind: String, ifMatch: String?, body: ByteArray?): Long {
        val seq = maxSeq() + 1
        insertOp(OutboxRow(seq, calendar, name, kind, ifMatch, body))
        return seq
    }
}

@Database(entities = [ObjectRow::class, QuarantineRow::class, OutboxRow::class, SyncStateRow::class], version = 1, exportSchema = true)
abstract class CalendarDatabase : RoomDatabase() {
    abstract fun dao(): CalendarDao

    companion object {
        /** The store for one signed-in account, in the app's credential-encrypted data directory. */
        fun open(context: Context, account: String): CalendarDatabase =
            Room.databaseBuilder(context, CalendarDatabase::class.java, "calendar-$account.db").build()
    }
}

/** [LocalStore] over Room; every call is one transaction. */
class RoomLocalStore(private val dao: CalendarDao) : LocalStore {
    override fun syncToken(calendar: String) = dao.token(calendar)
    override fun setSyncToken(calendar: String, token: String?) {
        if (token == null) dao.dropToken(calendar) else dao.putToken(SyncStateRow(calendar, token))
    }
    override fun putServed(obj: ServerObject) = dao.putObject(obj.row(verified = false))
    override fun delete(calendar: String, name: String) = dao.deleteObject(calendar, name)
    override fun clearCalendar(calendar: String) = dao.clearCalendar(calendar)
    override fun get(calendar: String, name: String) = dao.objectRow(calendar, name)?.let { StoredObject(it.served(), it.verified) }
    override fun unverified() = dao.unverified().map { it.served() }
    override fun verified(calendar: String) = dao.verified(calendar).map { it.served() }
    override fun markVerified(calendar: String, name: String, etag: String) = dao.markVerified(calendar, name, etag)
    override fun quarantine(obj: ServerObject) = dao.quarantine(obj.row(verified = false))
    override fun isQuarantined(calendar: String, name: String, etag: String) = dao.quarantined(calendar, name, etag) > 0
    override fun enqueue(calendar: String, name: String, kind: OutboxOp.Kind, ifMatch: String?, body: ByteArray?) =
        dao.enqueue(calendar, name, kind.name, ifMatch, body)
    override fun outbox() = dao.outbox().map { OutboxOp(it.seq, it.calendar, it.name, OutboxOp.Kind.valueOf(it.kind), it.ifMatch, it.body) }
    override fun replaceOp(op: OutboxOp) = dao.replaceOp(OutboxRow(op.seq, op.calendar, op.name, op.kind.name, op.ifMatch, op.body))
    override fun dropOp(seq: Long) = dao.dropOp(seq)

    private fun ServerObject.row(verified: Boolean) = ObjectRow(calendar, name, etag, partsVersion, skeleton, sealed, verified)
    private fun ObjectRow.served() = ServerObject(calendar, name, etag, partsVersion, skeleton, sealed)
}
