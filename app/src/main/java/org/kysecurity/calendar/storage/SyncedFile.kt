package org.kysecurity.calendar.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * One small file whose changes are on disk once a call returns, even if the power goes a moment
 * later: after a rename or a deletion its directory is written out too. A crash on the way leaves
 * the file as it was or whole, never half of it.
 */
class SyncedFile(private val file: File, private val syncDirectory: (File) -> Unit = ::syncDirectory) {
    private val tmp = File(file.path + ".tmp")
    private val directory = file.absoluteFile.parentFile!!

    val exists get() = file.exists()

    fun read(): ByteArray = file.readBytes()

    /** Throws unless [bytes] are there to stay. A file that is new and isn't is taken away again. */
    fun write(bytes: ByteArray) {
        val fresh = !file.exists()
        try {
            FileOutputStream(tmp).use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Could not replace ${file.name}.")
        } finally {
            tmp.delete()
        }
        try {
            syncDirectory(directory)
        } catch (e: IOException) {
            if (fresh) file.delete()
            throw e
        }
    }

    /** Throws unless the file, and one left half-written, are gone for good. */
    fun delete() {
        file.delete()
        tmp.delete()
        if (file.exists() || tmp.exists()) throw IOException("Could not delete ${file.name}.")
        syncDirectory(directory)
    }
}

/** Writes out what was renamed or deleted in [directory]. */
fun syncDirectory(directory: File) = FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
