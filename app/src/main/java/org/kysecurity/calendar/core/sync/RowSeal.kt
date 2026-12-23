package org.kysecurity.calendar.core.sync

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.kysecurity.calendar.core.session.SealedFile
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seals what the local store would otherwise keep readable: event names, UIDs, dates, addresses.
 * One random key per account does it, held in memory once opened, so a row costs no Keystore call.
 * It protects a copy of the files, not against code running as the app. It is never a calendar key:
 * sync must store rows while the phone is locked.
 */
class RowSeal(key: ByteArray) {
    private val names = SecretKeySpec(derive(key, "names"), HMAC)
    private val rows = SecretKeySpec(derive(key, "rows"), "AES")

    /** Stands in for an object's name in the store: the same for the same name, readable by nobody. */
    fun nameId(calendar: String, name: String): String =
        mac(names, JSONArray(listOf(calendar, name)).toString()).joinToString("") { "%02x".format(it) }

    /** [place] says where the bytes belong; [open] refuses them anywhere else. */
    fun seal(bytes: ByteArray, place: List<String>): ByteArray {
        val cipher = Cipher.getInstance(GCM).apply {
            init(Cipher.ENCRYPT_MODE, rows)
            updateAAD(JSONArray(place).toString().toByteArray())
        }
        return cipher.iv + cipher.doFinal(bytes)
    }

    fun open(sealed: ByteArray, place: List<String>): ByteArray = Cipher.getInstance(GCM).run {
        init(Cipher.DECRYPT_MODE, rows, GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        updateAAD(JSONArray(place).toString().toByteArray())
        doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    companion object {
        private const val HMAC = "HmacSHA256"
        private const val GCM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val KEY_BYTES = 32
        private const val PURPOSE = "calendar-rows"

        private fun mac(key: SecretKeySpec, text: String) = Mac.getInstance(HMAC).run {
            init(key)
            doFinal(text.toByteArray())
        }

        private fun derive(key: ByteArray, use: String) = mac(SecretKeySpec(key, HMAC), "$PURPOSE/v1/$use")

        /**
         * The seal whose key is in [file]. A new key is made only while [fresh]: there is no store
         * yet. A key that is missing beside its store, or can't be read, throws and nothing is
         * deleted: only the person's own sign-out gives the store up.
         */
        fun load(file: SealedFile, fresh: () -> Boolean): RowSeal {
            val key = file.read()?.let(::decode) ?: run {
                check(fresh()) { "the store's key is missing" }
                ByteArray(KEY_BYTES).also {
                    SecureRandom().nextBytes(it)
                    file.write(encode(it))
                }
            }
            return RowSeal(key).also { key.fill(0) }
        }

        private fun encode(key: ByteArray) =
            JSONObject().put("v", 1).put("purpose", PURPOSE).put("key", Base64.getEncoder().encodeToString(key)).toString().toByteArray()

        private fun decode(bytes: ByteArray): ByteArray {
            val j = JSONObject(String(bytes, Charsets.UTF_8))
            if (j.strictLong("v") != 1L || j.strictString("purpose") != PURPOSE) throw JSONException("not a store key")
            return j.bytes("key").also { if (it.size != KEY_BYTES) throw JSONException("not a store key") }
        }
    }
}
