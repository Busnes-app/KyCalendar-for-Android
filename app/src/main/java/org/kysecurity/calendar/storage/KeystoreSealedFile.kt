package org.kysecurity.calendar.storage

import android.content.Context
import org.kysecurity.calendar.core.session.SealedFile
import java.io.File

/**
 * One small secret in `noBackupFilesDir`, sealed under its own Keystore key. The key works while
 * the phone is locked, because background sync reads the session then; the file is useless on any
 * other device.
 */
class KeystoreSealedFile(context: Context, name: String) : SealedFile {
    private val file = SyncedFile(File(context.noBackupFilesDir, "$name.bin"))
    private val cipher = KeystoreCipher("org.kysecurity.calendar.$name.v1")
    private val aad = "$name/v1".toByteArray()

    @Synchronized
    override fun read(): ByteArray? = if (file.exists) cipher.open(file.read(), aad) else null

    @Synchronized
    override fun write(bytes: ByteArray) = file.write(cipher.seal(bytes, aad))

    @Synchronized
    override fun delete() {
        file.delete()
        runCatching { cipher.deleteKey() } // it seals nothing any more
    }
}
