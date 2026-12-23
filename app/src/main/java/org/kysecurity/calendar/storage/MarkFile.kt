package org.kysecurity.calendar.storage

import org.kysecurity.calendar.core.session.DurableMark
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Set while [file] exists. Keep it in `noBackupFilesDir`: a restored phone has nothing to finish. */
class MarkFile(private val file: File) : DurableMark {
    override fun isSet() = file.exists()

    override fun set() {
        try {
            FileOutputStream(file).use { it.fd.sync() }
        } catch (e: IOException) {
            // Reported as not set, so it mustn't be found later. If it can't go either, it is set.
            file.delete()
            if (!file.exists()) throw e
        }
    }

    override fun clear() {
        file.delete()
        if (file.exists()) throw IOException("Could not clear ${file.name}.")
    }
}
