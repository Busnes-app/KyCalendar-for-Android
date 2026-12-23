package org.kysecurity.calendar.storage

import org.kysecurity.calendar.core.session.DurableMark
import java.io.File

/** Set while [file] exists. Keep it in `noBackupFilesDir`: a restored phone has nothing to finish. */
class MarkFile(file: File, syncDirectory: (File) -> Unit = ::syncDirectory) : DurableMark {
    private val file = SyncedFile(file, syncDirectory)

    override fun read(): String? = if (file.exists) runCatching { String(file.read()) }.getOrDefault("") else null
    override fun set(text: String) = file.write(text.toByteArray())
    override fun clear() = file.delete()
}
