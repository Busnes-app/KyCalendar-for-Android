package org.kysecurity.calendar.storage

import android.content.Context
import androidx.room.AutoMigration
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
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.json.JSONArray
import org.json.JSONObject
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ChainRecord
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.OutboxOp
import org.kysecurity.calendar.core.sync.PinSeal
import org.kysecurity.calendar.core.sync.RowSeal
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.StoredObject
import org.kysecurity.calendar.core.sync.WorkerKeyJson
import org.kysecurity.calendar.core.sync.strings
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * The offline store (design §5.2): Room on SQLite in credential-encrypted storage. Rows keep the
 * server's bytes as served with a `verified` flag; nothing opened is ever written here. What the
 * server serves readable about an event goes in sealed ([RowSeal]) as [details], and [nameId]
 * stands in for its name. Quarantined rows live in their own table, never shown and never sent back.
 */
@Entity(tableName = "objects", primaryKeys = ["calendar", "nameId"])
data class ObjectRow(
    val calendar: String,
    val nameId: String,
    val etag: String,
    val partsVersion: Long,
    /** Name, skeleton, UID, component, worker keys and late parts, sealed for this calendar, name and ETag. */
    val details: ByteArray,
    val sealed: ByteArray,
    val verified: Boolean,
    /** Stored before the feed had to start over, and not read again since. */
    val stale: Boolean = false,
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
    val listed: Boolean,
)

@Entity(tableName = "quarantine", primaryKeys = ["calendar", "nameId", "etag"])
data class QuarantineRow(val calendar: String, val nameId: String, val etag: String)

@Entity(tableName = "outbox", primaryKeys = ["seq"])
data class OutboxRow(
    val seq: Long,
    val calendar: String,
    /** Name, kind, condition and body, sealed for this calendar and [seq]. */
    val details: ByteArray,
)

@Entity(tableName = "sync_state", primaryKeys = ["calendar"])
data class SyncStateRow(
    val calendar: String,
    val token: String,
    /** The server's objects have to be read again before the feed goes on from [token], or a row didn't open. */
    val restoring: Boolean = false,
    /** [LocalStore.newestKey]. */
    @ColumnInfo(defaultValue = "0") val newestKey: Long = 0,
)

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

    @Query("UPDATE wraps SET listed = 0")
    fun unlistWraps()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putWrapRows(rows: List<WrapRow>)

    @Transaction
    fun putWraps(rows: List<WrapRow>) {
        unlistWraps()
        putWrapRows(rows)
    }

    @Query("SELECT * FROM wraps WHERE calendar = :calendar AND listed ORDER BY version")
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

    @Query("SELECT COUNT(*) FROM sync_state WHERE calendar = :calendar AND restoring")
    fun restoring(calendar: String): Int

    @Query("UPDATE sync_state SET restoring = :restoring WHERE calendar = :calendar")
    fun setRestoring(calendar: String, restoring: Boolean)

    @Transaction
    fun setToken(calendar: String, token: String) = putToken(SyncStateRow(calendar, token, restoring(calendar) > 0, newestKey(calendar)))

    @Query("SELECT COALESCE(MAX(newestKey), 0) FROM sync_state WHERE calendar = :calendar")
    fun newestKey(calendar: String): Long

    @Query("UPDATE sync_state SET newestKey = :version WHERE calendar = :calendar")
    fun setNewestKey(calendar: String, version: Long)

    @Query("UPDATE objects SET stale = 1 WHERE calendar = :calendar")
    fun markAllStale(calendar: String)

    @Query("UPDATE objects SET stale = 1 WHERE calendar = :calendar AND nameId = :nameId")
    fun markStale(calendar: String, nameId: String)

    @Query("DELETE FROM objects WHERE calendar = :calendar AND stale")
    fun deleteStale(calendar: String)

    @Query("UPDATE objects SET stale = 0 WHERE calendar = :calendar AND nameId = :nameId")
    fun markCurrent(calendar: String, nameId: String)

    /** Both or neither: the new token with rows still counted as current would hide what they missed. */
    @Transaction
    fun startOver(row: SyncStateRow) {
        markAllStale(row.calendar)
        putToken(row.copy(newestKey = newestKey(row.calendar)))
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putObject(row: ObjectRow)

    @Query("DELETE FROM objects WHERE calendar = :calendar AND nameId = :nameId")
    fun deleteObject(calendar: String, nameId: String)

    @Query("SELECT etag FROM objects WHERE calendar = :calendar AND nameId = :nameId")
    fun etag(calendar: String, nameId: String): String?

    @Transaction
    fun replaceObject(calendar: String, nameId: String, was: String?, now: ObjectRow?): Boolean {
        if (etag(calendar, nameId) != was) return false
        if (now == null) deleteObject(calendar, nameId) else putObject(now)
        return true
    }

    @Query("DELETE FROM objects WHERE calendar = :calendar AND nameId = :nameId AND etag = :etag")
    fun deleteVersion(calendar: String, nameId: String, etag: String)

    @Query("SELECT * FROM objects WHERE calendar = :calendar AND nameId = :nameId")
    fun objectRow(calendar: String, nameId: String): ObjectRow?

    /** Without the sealed bytes, which [ObjectRow.details] doesn't need to open. */
    @Query("SELECT calendar, nameId, etag, partsVersion, details, x'' AS sealed, verified, stale FROM objects WHERE calendar = :calendar")
    fun detailRows(calendar: String): List<ObjectRow>

    /** The next [limit] of [detailRows] after [after], by name ID. */
    @Query(
        "SELECT calendar, nameId, etag, partsVersion, details, x'' AS sealed, verified, stale FROM objects " +
            "WHERE calendar = :calendar AND nameId > :after ORDER BY nameId LIMIT :limit",
    )
    fun detailPage(calendar: String, after: String, limit: Int): List<ObjectRow>

    @Query("SELECT nameId FROM objects WHERE calendar = :calendar")
    fun nameIds(calendar: String): List<String>

    @Transaction
    fun markUnlisted(calendar: String, nameIds: Set<String>) {
        for (id in nameIds(calendar)) if (id !in nameIds) markStale(calendar, id)
        setRestoring(calendar, true)
    }

    /** [LocalStore.readToEnd]. */
    @Transaction
    fun readToEnd(calendar: String, token: String, newest: Long) {
        setToken(calendar, token)
        if (restoring(calendar) > 0) {
            deleteStale(calendar)
            setRestoring(calendar, false)
        }
        if (newest > newestKey(calendar)) setNewestKey(calendar, newest)
    }

    @Query("SELECT * FROM objects WHERE NOT verified")
    fun unverified(): List<ObjectRow>

    @Query("SELECT * FROM objects WHERE calendar = :calendar AND verified")
    fun verified(calendar: String): List<ObjectRow>

    @Query("UPDATE objects SET verified = 1 WHERE calendar = :calendar AND nameId = :nameId AND etag = :etag")
    fun markVerified(calendar: String, nameId: String, etag: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putQuarantine(row: QuarantineRow)

    @Query("SELECT COUNT(*) FROM quarantine WHERE calendar = :calendar AND nameId = :nameId AND etag = :etag")
    fun quarantined(calendar: String, nameId: String, etag: String): Int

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
        deleteVersion(obj.calendar, obj.nameId, obj.etag)
        putQuarantine(QuarantineRow(obj.calendar, obj.nameId, obj.etag))
    }

    @Transaction
    fun enqueue(calendar: String, details: (seq: Long) -> ByteArray): Long {
        val seq = maxSeq() + 1
        insertOp(OutboxRow(seq, calendar, details(seq)))
        return seq
    }
}

@Database(
    entities = [
        ObjectRow::class, QuarantineRow::class, OutboxRow::class, SyncStateRow::class,
        CalendarRow::class, ChainRow::class, WrapRow::class,
    ],
    // No migration from 1, 2 or 3: no release had them, and one could leave readable text in free pages.
    // 5 keeps every row of 4, which testers have.
    version = 5,
    autoMigrations = [AutoMigration(from = 4, to = 5)],
    exportSchema = true,
)
abstract class CalendarDatabase : RoomDatabase() {
    abstract fun dao(): CalendarDao

    companion object {
        /** Every store's file name starts with this; sign-out deletes them all by it. */
        const val PREFIX = "calendar-"

        /**
         * The store for one signed-in account, in the app's credential-encrypted data directory. Room
         * opens the file at the first use only, so this reads from it. Null when that fails; the file stays.
         */
        fun open(context: Context, account: String): CalendarDatabase? {
            val db = Room.databaseBuilder(context, CalendarDatabase::class.java, "$PREFIX$account.db")
                .openHelperFactory(::keepingDamaged)
                .build()
            return try {
                db.also { it.dao().calendars() }
            } catch (_: RuntimeException) {
                db.close()
                null
            }
        }

        /** Android deletes a database file that it finds damaged. Here only a sign-out deletes one. */
        private fun keepingDamaged(c: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val room = c.callback
            val keeping = object : SupportSQLiteOpenHelper.Callback(room.version) {
                override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
                override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = room.onUpgrade(db, oldVersion, newVersion)
                override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = room.onDowngrade(db, oldVersion, newVersion)
                override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)
                override fun onCorruption(db: SupportSQLiteDatabase) = Unit
            }
            return FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration(c.context, c.name, keeping, c.useNoBackupDirectory, c.allowDataLossOnRecovery),
            )
        }
    }
}

/** [LocalStore] over Room; every call is one transaction. */
class RoomLocalStore(private val dao: CalendarDao, private val seal: RowSeal) : LocalStore {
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
        dao.putWraps(wraps.map { WrapRow(it.calendar, it.version, it.wrapRecord, it.wrappedSeed, it.former, listed = true) })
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
    override fun setSyncToken(calendar: String, token: String) = dao.setToken(calendar, token)
    override fun startOver(calendar: String, token: String) = dao.startOver(SyncStateRow(calendar, token, restoring = true))
    override fun newestKey(calendar: String) = dao.newestKey(calendar)
    override fun readToEnd(calendar: String, token: String, newest: Long) = dao.readToEnd(calendar, token, newest)
    override fun restoring(calendar: String) = dao.restoring(calendar) > 0
    override fun markCurrent(calendar: String, name: String) = dao.markCurrent(calendar, seal.nameId(calendar, name))
    override fun markUnlisted(calendar: String, names: Set<String>) = dao.markUnlisted(calendar, names.mapTo(mutableSetOf()) { seal.nameId(calendar, it) })
    override fun putServed(obj: ServerObject) = dao.putObject(obj.row(verified = false))
    override fun delete(calendar: String, name: String) = dao.deleteObject(calendar, seal.nameId(calendar, name))
    override fun replace(calendar: String, name: String, was: String?, now: ServerObject?): Boolean =
        dao.replaceObject(calendar, seal.nameId(calendar, name), was, now?.row(verified = false))
    /** The calendars [checkRows] is done with. */
    private val checked = ConcurrentHashMap.newKeySet<String>()
    override fun checkRows(calendar: String) {
        if (calendar in checked) return
        dao.detailRows(calendar).any { it.served() == null } // the first damaged one is enough: the mark covers all
        checked += calendar
    }
    override fun etag(calendar: String, name: String) = dao.etag(calendar, seal.nameId(calendar, name))
    override fun get(calendar: String, name: String) = dao.objectRow(calendar, seal.nameId(calendar, name))?.let { row -> row.served()?.let { StoredObject(it, row.verified, row.stale) } }
    override fun unverified() = dao.unverified().mapNotNull { it.served() }
    override fun verified(calendar: String) = dao.verified(calendar).mapNotNull { it.served() }
    override fun eachWithoutSealed(calendar: String, each: (ServerObject) -> Unit) {
        var after = ""
        while (true) {
            val page = dao.detailPage(calendar, after, PAGE)
            page.forEach { row -> row.served()?.let(each) }
            after = page.lastOrNull()?.nameId ?: return
        }
    }
    override fun markVerified(calendar: String, name: String, etag: String) = dao.markVerified(calendar, seal.nameId(calendar, name), etag)
    override fun quarantine(obj: ServerObject) = dao.quarantine(obj.row(verified = false))
    override fun isQuarantined(calendar: String, name: String, etag: String) = dao.quarantined(calendar, seal.nameId(calendar, name), etag) > 0
    override fun enqueue(calendar: String, name: String, kind: OutboxOp.Kind, ifMatch: String?, body: ByteArray?) =
        dao.enqueue(calendar) { seq -> op(seq, name, kind, ifMatch, body, calendar) }
    override fun outbox() = dao.outbox().map { it.op() }
    override fun replaceOp(op: OutboxOp) = dao.replaceOp(OutboxRow(op.seq, op.calendar, op(op.seq, op.name, op.kind, op.ifMatch, op.body, op.calendar)))
    override fun dropOp(seq: Long) = dao.dropOp(seq)

    private fun ServerObject.row(verified: Boolean): ObjectRow {
        val id = seal.nameId(calendar, name)
        val details = JSONObject()
            .put("name", name).put("skeleton", skeleton).put("uid", uid).put("component", component)
            .put("worker_keys", WorkerKeyJson.encode(workerKeys))
            .put("late", late?.let(::JSONArray) ?: JSONObject.NULL)
        return ObjectRow(calendar, id, etag, partsVersion, seal.seal(details.toString().toByteArray(), listOf(OBJECTS, calendar, id, etag)), sealed, verified)
    }

    /**
     * Null for a row that doesn't open: damaged or changed on disk. One such row never hides the rest,
     * and the next pull repairs it.
     */
    private fun ObjectRow.served(): ServerObject? =
        opened() ?: null.also { if (dao.restoring(calendar) == 0) dao.setRestoring(calendar, true) }

    private fun ObjectRow.opened(): ServerObject? = try {
        val d = JSONObject(String(seal.open(details, listOf(OBJECTS, calendar, nameId, etag)), Charsets.UTF_8))
        ServerObject(
            calendar, d.getString("name"), etag, partsVersion, d.getString("skeleton"), sealed,
            d.getString("uid"), d.getString("component"), WorkerKeyJson.parse(JSONArray(d.getString("worker_keys"))),
            // A row without the field counts as a first reading: with nothing to compare with, that calls nothing late.
            // Reading the same version again would answer the same. A check that failed is kept as null, not left out.
            late = if (d.has("late")) d.optJSONArray("late")?.let { all -> (0 until all.length()).map(all::getInt) } else emptyList(),
        )
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null // too short to be sealed
    }

    /**
     * Sealed to its number too, so that two rows can't trade places. A number comes again once the last
     * op is dropped, so an old copy put back under it would open, as putting back the whole file would.
     */
    private fun op(seq: Long, name: String, kind: OutboxOp.Kind, ifMatch: String?, body: ByteArray?, calendar: String): ByteArray {
        val details = JSONObject().put("name", name).put("kind", kind.name).putOpt("if_match", ifMatch)
            .putOpt("body", body?.let(Base64.getEncoder()::encodeToString))
        return seal.seal(details.toString().toByteArray(), listOf(OUTBOX, calendar, seq.toString()))
    }

    /** Throws when it doesn't open: a queued write is never skipped. */
    private fun OutboxRow.op(): OutboxOp {
        val d = JSONObject(String(seal.open(details, listOf(OUTBOX, calendar, seq.toString())), Charsets.UTF_8))
        return OutboxOp(
            seq, calendar, d.getString("name"), OutboxOp.Kind.valueOf(d.getString("kind")),
            if (d.has("if_match")) d.getString("if_match") else null,
            if (d.has("body")) Base64.getDecoder().decode(d.getString("body")) else null,
        )
    }

    private companion object {
        const val OBJECTS = "objects"
        const val OUTBOX = "outbox"
        const val PAGE = 100
    }
}
