package org.kysecurity.calendar.storage

import android.content.Context
import org.kysecurity.calendar.core.open.CalendarKeys
import org.kysecurity.calendar.core.open.PhoneWriter
import org.kysecurity.calendar.core.open.SealedRecord
import org.kysecurity.calendar.core.session.DurableMark
import org.kysecurity.calendar.core.session.SealedFile
import org.kysecurity.calendar.core.sync.RowSeal
import java.io.File
import java.io.IOException

/**
 * Each account's database, the key its rows are sealed with, what opens its calendars ([CalendarKeys])
 * its reminder choices, this phone's signing key ([PhoneWriter]) and unfinished text ([draft]), by the account's store ID.
 */
class AccountStores(private val context: Context) {
    /** Whether anything of any account is here. */
    fun any(): Boolean = anyDatabase() || listOf(FLOOR, KEYS, REMINDERS, WRITER, DRAFT, DRAFT_OVER).any { files(it).isNotEmpty() }

    fun anyDatabase(): Boolean = databases("").isNotEmpty()

    /** The calendar keys work only while the phone is unlocked, the floor whenever it was unlocked once. */
    fun calendarKeys(storeId: String) = CalendarKeys(record(FLOOR + storeId, floorKeys), record(KEYS + storeId, calendarKeys))

    /** The key that signs this phone's changes. Works only while the phone is unlocked. */
    fun writer(storeId: String) = PhoneWriter("$ALIAS$WRITER$storeId.", file(WRITER + storeId), KeystoreSigningKeys)

    /** What the person was typing. Readable only while the phone is unlocked. It outlasts a sign-in that expired. */
    fun draft(storeId: String) = record(DRAFT + storeId, calendarKeys)

    /** Set while that text has ended and is still to be deleted. Says nothing else. */
    fun draftOver(storeId: String): DurableMark = MarkFile(File(context.noBackupFilesDir, "$DRAFT_OVER$storeId.bin"))

    /** The account's own address and its reminder choices. Readable whenever the phone was unlocked once, also while it is locked. */
    fun reminders(storeId: String): SealedFile = KeystoreSealedFile(context, REMINDERS + storeId)

    /**
     * The seal for one account's rows. Null while its key can't be read or stored, or is missing
     * beside its database: nothing opens then and nothing is deleted.
     */
    fun seal(storeId: String): RowSeal? =
        runCatching { RowSeal.load(key(storeId), fresh = { databases(storeId).isEmpty() }) }.getOrNull()

    /** Deletes one account's files and no other's, except its floor with [keepFloor]. Throws when any is left. */
    fun delete(storeId: String, keepFloor: Boolean) {
        // The keys first: without them nothing can be read.
        calendarKeys(storeId).deleteKeys()
        writer(storeId).delete()
        draft(storeId).delete()
        draftOver(storeId).clear()
        key(storeId).delete()
        reminders(storeId).delete()
        deleteDatabases(storeId)
        if (!keepFloor) calendarKeys(storeId).deleteFloor()
    }

    /** Deletes the calendar and signing keys of one account, or with null of every one, and nothing else. Throws when any is left. */
    fun dropCalendarKeys(storeId: String?) {
        if (storeId == null) {
            drop(KEYS, calendarKeys)
            drop(WRITER, KeystoreSigningKeys::names, KeystoreSigningKeys::delete)
        } else {
            calendarKeys(storeId).deleteKeys()
            writer(storeId).delete()
        }
    }

    /** Deletes every account's files. Throws when any is left. */
    fun deleteAll() {
        dropCalendarKeys(null)
        drop(DRAFT, calendarKeys)
        files(DRAFT_OVER).forEach { file(it).delete() }
        (files(KEY) + files(REMINDERS)).forEach { KeystoreSealedFile(context, it).delete() }
        deleteDatabases("")
        drop(FLOOR, floorKeys)
    }

    /** Also keys that no file names. */
    private fun drop(kind: String, keys: KeystoreKeys) = drop(kind, keys::names, keys::delete)

    private fun drop(kind: String, names: (String) -> List<String>, delete: (String) -> Unit) {
        names(ALIAS + kind).forEach(delete)
        files(kind).forEach { file(it).delete() }
    }

    /** The names of the [kind]'s files, half-written ones too, without what comes after the store ID. */
    private fun files(kind: String) = context.noBackupFilesDir.list().orEmpty().filter { it.startsWith(kind) }
        .map { it.removeSuffix(".tmp").removeSuffix(".bin") }.distinct()

    private fun file(name: String) = SyncedRecordFile(File(context.noBackupFilesDir, "$name.bin"))

    /** The dot ends the store ID, so that no account's keys begin with another's. */
    private fun record(name: String, keys: KeystoreKeys) = SealedRecord("$ALIAS$name.", file(name), keys)

    private fun key(storeId: String) = KeystoreSealedFile(context, KEY + storeId)

    private fun databases(storeId: String) = context.databaseList().filter { it.startsWith(CalendarDatabase.PREFIX + storeId) }

    private fun deleteDatabases(storeId: String) {
        databases(storeId).forEach { context.deleteDatabase(it) }
        if (databases(storeId).isNotEmpty()) throw IOException("Could not delete the calendar store.")
        // On disk before the mark that asks for it goes.
        context.getDatabasePath(CalendarDatabase.PREFIX).parentFile?.takeIf(File::isDirectory)?.let(::syncDirectory)
    }

    private companion object {
        const val KEY = "store_key."
        const val FLOOR = "calendar_floor."
        const val KEYS = "calendar_keys."
        const val REMINDERS = "reminders."
        const val WRITER = "calendar_writer."
        const val DRAFT = "calendar_draft."
        const val DRAFT_OVER = "calendar_draft_over."
        const val ALIAS = "org.kysecurity.calendar."
        val floorKeys = KeystoreKeys(unlockedDeviceRequired = false)
        val calendarKeys = KeystoreKeys(unlockedDeviceRequired = true)
    }
}
