package org.kysecurity.calendar.storage

import org.kysecurity.calendar.core.session.DurableMark
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Set while [file] exists. Keep it in `noBackupFilesDir`: a restored phone has nothing to finish. */
class MarkFile(private val file: File) : DurableMark {
    private val tmp = File(file.path + ".tmp")

    override fun read(): String? = if (file.exists()) runCatching { file.readText() }.getOrDefault("") else null

    /** In one step: a crash leaves the mark as it was or whole, never half of it. */
    override fun set(text: String) {
        try {
            FileOutputStream(tmp).use {
                it.write(text.toByteArray())
                it.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Could not set ${file.name}.")
        } finally {
            tmp.delete()
        }
    }

    override fun clear() {
        file.delete()
        if (file.exists()) throw IOException("Could not clear ${file.name}.")
    }
}
