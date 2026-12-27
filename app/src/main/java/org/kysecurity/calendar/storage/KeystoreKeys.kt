package org.kysecurity.calendar.storage

import org.kysecurity.calendar.core.open.KeyBox
import org.kysecurity.calendar.core.open.RecordFile
import java.io.File
import java.security.KeyStore

/** The Android Keystore as a [KeyBox]. With [unlockedDeviceRequired] a key works only while the phone is unlocked. */
class KeystoreKeys(private val unlockedDeviceRequired: Boolean) : KeyBox {
    private val keystore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun cipher(name: String) = KeystoreCipher(name, unlockedDeviceRequired)

    override fun names(prefix: String) = keystore.aliases().toList().filter { it.startsWith(prefix) }
    override fun seal(name: String, plain: ByteArray, aad: ByteArray) = cipher(name).seal(plain, aad)
    override fun open(name: String, sealed: ByteArray, aad: ByteArray) = cipher(name).open(sealed, aad)
    override fun delete(name: String) {
        cipher(name).deleteKey()
        check(!cipher(name).hasKey()) { "a key is still there" }
    }
}

/** A [SyncedFile] as a [RecordFile]. */
class SyncedRecordFile(file: File) : RecordFile {
    private val file = SyncedFile(file)

    override fun read() = if (file.exists) file.read() else null
    override fun write(bytes: ByteArray) = file.write(bytes)
    override fun delete() = file.delete()
}
