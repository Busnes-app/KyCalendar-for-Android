package org.kysecurity.calendar.core.open

import org.json.JSONObject
import org.kysecurity.calendar.core.session.SignedIn
import org.kysecurity.calendar.core.sync.ProofSource
import org.kysecurity.calendar.core.sync.WriteRequest
import org.kysecurity.calendar.core.sync.strictString
import java.security.SecureRandom

/** The phone's P-256 signing keys, by name (Keystore in the app). None can be read out. */
interface SigningKeys {
    fun names(prefix: String): List<String>

    /** Makes the key [name]. Returns its public half as an uncompressed point. */
    fun create(name: String): ByteArray

    /** SHA256withECDSA, in DER. Throws while the phone is locked or when there is no such key. */
    fun sign(name: String, message: ByteArray): ByteArray

    /** Throws unless the key is gone. */
    fun delete(name: String)
}

/**
 * One account's signing key: what the server takes changes from this phone by. It belongs to one sign-in;
 * the next one makes another. [file] says which key and which sign-in, and holds no secret.
 *
 * [prefix] belongs to this account's writer alone. A key that [file] doesn't name is left from a sign-in
 * cut short, and goes when the next key is made.
 */
class PhoneWriter(private val prefix: String, private val file: RecordFile, private val keys: SigningKeys) {
    class Key internal constructor(internal val name: String, val publicKey: ByteArray)

    private class Kept(val name: String, val signIn: String)

    /** A new key beside the one in use, which stays until [keep]. */
    fun make(): Key {
        dropAllBut(kept()?.name)
        val name = prefix + ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        return Key(name, keys.create(name))
    }

    fun signWith(key: Key, message: ByteArray): ByteArray = keys.sign(key.name, message)

    /** From now on [key] signs, for the sign-in [signInId] only. */
    fun keep(key: Key, signInId: String) {
        file.write(JSONObject().put("v", 1).put("key", key.name).put("sign_in", signInId).toString().toByteArray())
        dropAllBut(key.name)
    }

    /** The server didn't take [key]. A key kept since is left alone. */
    fun forget(key: Key) {
        keys.delete(key.name)
        if (kept()?.name == key.name) file.delete()
    }

    fun forgetUnkept(key: Key) {
        if (kept()?.name != key.name) keys.delete(key.name)
    }

    /** Whether the sign-in [signInId] has a key here. The server may still refuse it. */
    fun has(signInId: String): Boolean = kept()?.signIn == signInId

    /** Null when [signInId] has no key here, or it can't be used now. */
    fun sign(signInId: String, message: ByteArray): ByteArray? {
        val key = kept()?.takeIf { it.signIn == signInId } ?: return null
        return runCatching { keys.sign(key.name, message) }.getOrNull()
    }

    /** The keys first: without them the file is nothing. */
    fun delete() {
        dropAllBut(null)
        file.delete()
    }

    private fun dropAllBut(name: String?) = keys.names(prefix).filter { it != name }.forEach(keys::delete)

    /** A file that doesn't say, or names a key that isn't this account's, keeps none. */
    private fun kept(): Kept? = runCatching {
        val j = JSONObject(String(file.read()!!, Charsets.UTF_8))
        Kept(j.strictString("key"), j.strictString("sign_in")).takeIf { it.name.startsWith(prefix) }
    }.getOrNull()
}

/** Proves each write with the key of the sign-in shown now. Every request gets a proof of its own. */
class WriterProofs(
    private val core: CalendarCore,
    private val shown: () -> SignedIn?,
    private val writerOf: (storeId: String) -> PhoneWriter,
    private val nowMs: () -> Long,
) : ProofSource {
    override fun proof(write: WriteRequest): String? {
        val now = shown() ?: return null
        val binding = now.session.proofBinding ?: return null
        val request = JSONObject().put("org", now.session.orgId).put("account", now.session.userId).put("binding", binding)
            .put("method", write.method).put("path", write.path)
            .put("query", write.query ?: "").put("if_match", write.ifMatch ?: "").put("if_none_match", write.ifNoneMatch ?: "")
        return try {
            val asked = core.writeToSign(request.toString().toByteArray(), write.body, nowMs())
            writerOf(now.session.storeId).sign(now.id, asked.message)?.let { String(asked.signed(it), Charsets.US_ASCII) }
        } catch (_: CoreRefused) {
            null
        }
    }
}
