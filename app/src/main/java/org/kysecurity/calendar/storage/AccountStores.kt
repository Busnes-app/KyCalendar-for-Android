package org.kysecurity.calendar.storage

import android.content.Context
import org.kysecurity.calendar.core.sync.RowSeal
import java.io.File
import java.io.IOException

/** Each account's database and the key its rows are sealed with, by the account's store ID. */
class AccountStores(private val context: Context) {
    fun any(): Boolean = databases("").isNotEmpty()

    /**
     * The seal for one account's rows. Null while its key can't be read or stored, or is missing
     * beside its database: nothing opens then and nothing is deleted.
     */
    fun seal(storeId: String): RowSeal? =
        runCatching { RowSeal.load(key(storeId), fresh = { databases(storeId).isEmpty() }) }.getOrNull()

    /** Deletes one account's files and no other's. Throws when any is left. */
    fun delete(storeId: String) {
        key(storeId).delete() // first: without it the rows can't be read
        deleteDatabases(storeId)
    }

    /** Deletes every account's files. Throws when any is left. */
    fun deleteAll() {
        context.noBackupFilesDir.list().orEmpty().filter { it.startsWith(KEY) }
            .map { it.removeSuffix(".tmp").removeSuffix(".bin") }.distinct()
            .forEach { KeystoreSealedFile(context, it).delete() }
        deleteDatabases("")
    }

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
    }
}
