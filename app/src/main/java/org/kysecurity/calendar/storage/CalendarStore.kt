package org.kysecurity.calendar.storage

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ChainRecord
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.OutboxOp
import org.kysecurity.calendar.core.sync.PinSeal
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.StoredObject
import org.kysecurity.calendar.core.sync.WorkerKeyJson
import org.kysecurity.calendar.core.sync.strings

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
    @ColumnInfo(defaultValue = "") val uid: String,
    @ColumnInfo(defaultValue = "") val component: String,
    /** [WorkerKeyJson]: keys as wrapped by the server, never opened ones. */
    @ColumnInfo(defaultValue = "[]") val workerKeys: String,
)

/** A calendar as last listed. [listed] is false once the server's list leaves it out. */
@Entity(tableName = "calendars", primaryKeys = ["id"])
data class CalendarRow(
    val id: String,
    val kind: String,
    val role: String,
    val color: String,
    val components: String,
    val sealedMetadata: ByteArray?,
    val rotateRequired: Boolean,
    val subscribed: Boolean,
    val archived: Boolean,
    val listed: Boolean,
)

/**
 * A signed chain record as served. [calendar] is empty for the account's own chains. The pins
 * chain also keeps the pins, sealed, and the account key version that opens them.
 */
@Entity(tableName = "chains", primaryKeys = ["calendar", "kind", "seq"])
data class ChainRow(
    val calendar: String,
    val kind: String,
    val seq: Long,
    val record: ByteArray,
    val sealed: ByteArray?,
    val accountKeyVersion: Long?,
)

/** A calendar key version, wrapped to the account key: ciphertext, never the seed itself. */
@Entity(tableName = "wraps", primaryKeys = ["calendar", "version"])
data class WrapRow(
    val calendar: String,
    val version: Long,
    val wrapRecord: ByteArray,
    val wrappedSeed: ByteArray,
    val former: Boolean,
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
    @Query("UPDATE calendars SET listed = 0")
    fun unlistCalendars()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putCalendarRows(rows: List<CalendarRow>)

    @Transaction
    fun putCalendars(rows: List<CalendarRow>) {
        unlistCalendars()
        putCalendarRows(rows)
    }

    @Query("SELECT * FROM calendars WHERE listed ORDER BY id")
    fun calendars(): List<CalendarRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putWraps(rows: List<WrapRow>)

    @Query("SELECT * FROM wraps WHERE calendar = :calendar ORDER BY version")
    fun wraps(calendar: String): List<WrapRow>

    @Query("SELECT COALESCE(MAX(seq), 0) FROM chains WHERE calendar = :calendar AND kind = :kind")
    fun chainHead(calendar: String, kind: String): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun appendChain(rows: List<ChainRow>)

    @Query("SELECT * FROM chains WHERE calendar = :calendar AND kind = :kind ORDER BY seq")
    fun chain(calendar: String, kind: String): List<ChainRow>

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
    fun clearObjects(calendar: String)

    /** Both or neither: rows gone with the old token kept would never be delivered again. */
    @Transaction
    fun clearCalendar(calendar: String) {
        clearObjects(calendar)
        dropToken(calendar)
    }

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

/**
 * v1 to v2: what opening needs. Nothing is dropped: rows and queued writes stay. A v1 row lacks its
 * UID, component and worker keys, so it can't be opened: it goes back to unverified, and the sync
 * tokens are cleared so that each feed starts again and delivers the row in full.
 */
val MIGRATION_1_2_SQL = listOf(
    "ALTER TABLE `objects` ADD COLUMN `uid` TEXT NOT NULL DEFAULT ''",
    "ALTER TABLE `objects` ADD COLUMN `component` TEXT NOT NULL DEFAULT ''",
    "ALTER TABLE `objects` ADD COLUMN `workerKeys` TEXT NOT NULL DEFAULT '[]'",
    "UPDATE `objects` SET `verified` = 0",
    "DELETE FROM `sync_state`",
    "CREATE TABLE IF NOT EXISTS `calendars` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `role` TEXT NOT NULL, `color` TEXT NOT NULL, " +
        "`components` TEXT NOT NULL, `sealedMetadata` BLOB, `rotateRequired` INTEGER NOT NULL, `subscribed` INTEGER NOT NULL, " +
        "`archived` INTEGER NOT NULL, `listed` INTEGER NOT NULL, PRIMARY KEY(`id`))",
    "CREATE TABLE IF NOT EXISTS `chains` (`calendar` TEXT NOT NULL, `kind` TEXT NOT NULL, `seq` INTEGER NOT NULL, " +
        "`record` BLOB NOT NULL, `sealed` BLOB, `accountKeyVersion` INTEGER, PRIMARY KEY(`calendar`, `kind`, `seq`))",
    "CREATE TABLE IF NOT EXISTS `wraps` (`calendar` TEXT NOT NULL, `version` INTEGER NOT NULL, `wrapRecord` BLOB NOT NULL, " +
        "`wrappedSeed` BLOB NOT NULL, `former` INTEGER NOT NULL, PRIMARY KEY(`calendar`, `version`))",
)

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) = MIGRATION_1_2_SQL.forEach(db::execSQL)
}

@Database(
    entities = [
        ObjectRow::class, QuarantineRow::class, OutboxRow::class, SyncStateRow::class,
        CalendarRow::class, ChainRow::class, WrapRow::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class CalendarDatabase : RoomDatabase() {
    abstract fun dao(): CalendarDao

    companion object {
        /** Every store's file name starts with this; sign-out deletes them all by it. */
        const val PREFIX = "calendar-"

        /** The store for one signed-in account, in the app's credential-encrypted data directory. */
        fun open(context: Context, account: String): CalendarDatabase =
            Room.databaseBuilder(context, CalendarDatabase::class.java, "$PREFIX$account.db")
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}

/** [LocalStore] over Room; every call is one transaction. */
class RoomLocalStore(private val dao: CalendarDao) : LocalStore {
    override fun putCalendars(calendars: List<ServerCalendar>) = dao.putCalendars(
        calendars.map {
            CalendarRow(
                it.id, it.kind, it.role, it.color, JSONArray(it.components).toString(), it.sealedMetadata,
                it.rotateRequired, it.subscribed, it.archived, listed = true,
            )
        },
    )
    override fun calendars() = dao.calendars().map {
        ServerCalendar(
            it.id, it.kind, it.role, it.color, JSONArray(it.components).strings(), it.sealedMetadata,
            it.rotateRequired, it.subscribed, it.archived,
        )
    }
    override fun putWraps(wraps: List<CalendarWrap>) =
        dao.putWraps(wraps.map { WrapRow(it.calendar, it.version, it.wrapRecord, it.wrappedSeed, it.former) })
    override fun wraps(calendar: String) =
        dao.wraps(calendar).map { CalendarWrap(it.calendar, it.version, it.wrapRecord, it.wrappedSeed, it.former) }
    override fun chainHead(kind: ChainKind, calendar: String?) = dao.chainHead(calendar.orEmpty(), kind.wire)
    override fun appendChain(kind: ChainKind, calendar: String?, records: List<ChainRecord>) = dao.appendChain(
        records.map { ChainRow(calendar.orEmpty(), kind.wire, it.seq, it.record, it.seal?.sealed, it.seal?.accountKeyVersion) },
    )
    override fun chain(kind: ChainKind, calendar: String?) = dao.chain(calendar.orEmpty(), kind.wire).map { r ->
        ChainRecord(r.seq, r.record, r.sealed?.let { PinSeal(it, r.accountKeyVersion!!) })
    }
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

    private fun ServerObject.row(verified: Boolean) = ObjectRow(
        calendar, name, etag, partsVersion, skeleton, sealed, verified, uid, component, WorkerKeyJson.encode(workerKeys),
    )
    private fun ObjectRow.served() = ServerObject(
        calendar, name, etag, partsVersion, skeleton, sealed, uid, component, WorkerKeyJson.parse(JSONArray(workerKeys)),
    )
}
