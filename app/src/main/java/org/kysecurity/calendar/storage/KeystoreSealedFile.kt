package org.kysecurity.calendar.storage

import android.content.Context
import org.kysecurity.calendar.core.session.SealedFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * One small secret in `noBackupFilesDir`, sealed under its own Keystore key. The key works while
 * the phone is locked, because background sync reads the session then; the file is useless on any
 * other device. A file written with one [binding] doesn't open with another.
 */
class KeystoreSealedFile(context: Context, private val name: String, binding: String = "") : SealedFile {
    private val file = File(context.noBackupFilesDir, "$name.bin")
    private val tmp = File(context.noBackupFilesDir, "$name.bin.tmp")
    private val cipher = KeystoreCipher("org.kysecurity.calendar.$name.v1")
    private val aad = "$name/v1${if (binding.isEmpty()) "" else "/$binding"}".toByteArray()

    @Synchronized
    override fun read(): ByteArray? = if (file.exists()) cipher.open(file.readBytes(), aad) else null

    @Synchronized
    override fun write(bytes: ByteArray) {
        val sealed = cipher.seal(bytes, aad)
        FileOutputStream(tmp).use {
            it.write(sealed)
            it.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Could not replace $name.")
        }
    }

    @Synchronized
    override fun delete() {
        file.delete()
        tmp.delete()
        if (file.exists() || tmp.exists()) throw IOException("Could not delete $name.")
        runCatching { cipher.deleteKey() } // it seals nothing any more
    }
}
