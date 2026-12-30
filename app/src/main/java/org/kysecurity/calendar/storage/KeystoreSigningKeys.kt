package org.kysecurity.calendar.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import org.kysecurity.calendar.core.open.SigningKeys
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/** P-256 keys in the Android Keystore. They sign only while the phone is unlocked, in StrongBox where there is one. */
object KeystoreSigningKeys : SigningKeys {
    private const val PROVIDER = "AndroidKeyStore"
    private const val COORDINATE = 32
    private val keystore get() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun names(prefix: String) = keystore.aliases().toList().filter { it.startsWith(prefix) }

    override fun create(name: String): ByteArray = point(
        try {
            generate(name, strongBox = true)
        } catch (_: StrongBoxUnavailableException) {
            generate(name, strongBox = false)
        },
    )

    override fun sign(name: String, message: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(keystore.getKey(name, null) as? PrivateKey ?: error("no such key"))
        update(message)
        sign()
    }

    override fun delete(name: String) {
        keystore.run { if (containsAlias(name)) deleteEntry(name) }
        check(!keystore.containsAlias(name)) { "a key is still there" }
    }

    private fun generate(name: String, strongBox: Boolean): PublicKey =
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(
                KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setUnlockedDeviceRequired(true)
                    .setIsStrongBoxBacked(strongBox)
                    .build(),
            )
            generateKeyPair().public
        }

    private fun point(key: PublicKey): ByteArray {
        val w = (key as ECPublicKey).w
        return byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY)
    }

    private fun fixed(n: BigInteger): ByteArray {
        val bytes = n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(COORDINATE - bytes.size) + bytes
    }
}
