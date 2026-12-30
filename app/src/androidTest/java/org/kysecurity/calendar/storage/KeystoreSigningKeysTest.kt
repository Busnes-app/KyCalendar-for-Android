package org.kysecurity.calendar.storage

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kysecurity.calendar.GoCalendarCore
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64

/** The phone's signing key in the real Keystore, and its signatures in the real Go core. */
class KeystoreSigningKeysTest {
    private val prefix = "org.kysecurity.calendar.test_writer."
    private val keys = KeystoreSigningKeys

    @After
    fun clean() = keys.names(prefix).forEach(keys::delete)

    /** Verifies as the server does: from the 65 bytes of the point. */
    private fun verifies(point: ByteArray, message: ByteArray, der: ByteArray): Boolean {
        val curve = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
        val w = ECPoint(BigInteger(1, point.copyOfRange(1, 33)), BigInteger(1, point.copyOfRange(33, 65)))
        val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(w, curve))
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(message)
            verify(der)
        }
    }

    @Test
    fun aKeySignsButCannotBeReadAndGoesForGood() {
        // Several, as a coordinate that starts with a zero byte is rare.
        val points = List(3) { keys.create("$prefix$it") }
        for ((i, point) in points.withIndex()) {
            assertEquals(65, point.size)
            assertEquals(4.toByte(), point[0])
            assertTrue(verifies(point, "m$i".toByteArray(), keys.sign("$prefix$i", "m$i".toByteArray())))
        }
        assertFalse(verifies(points[0], "m".toByteArray(), keys.sign("${prefix}1", "m".toByteArray())))
        assertNull(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("${prefix}0", null).encoded)
        keys.delete("${prefix}0")
        keys.delete("${prefix}0")
        assertEquals(setOf("${prefix}1", "${prefix}2"), keys.names(prefix).toSet())
        assertThrows(IllegalStateException::class.java) { keys.sign("${prefix}0", byteArrayOf(1)) }
    }

    @Test
    fun theCoreMakesAProofOfItsSignature() {
        val point = keys.create("${prefix}a")
        val request = JSONObject().put("org", "o1").put("account", "u1").put("binding", "b1").put("method", "DELETE")
            .put("path", "/api/e2ee/v1/calendars/cal/objects/a.ics").put("query", "expect_parts_version=2")
            .put("if_match", "a".repeat(64)).put("if_none_match", "")
        val asked = GoCalendarCore.writeToSign(request.toString().toByteArray(), ByteArray(0), 1_800_000_000_000)
        val der = keys.sign("${prefix}a", asked.message)
        assertTrue(verifies(point, asked.message, der))
        val proof = JSONObject(String(Base64.getUrlDecoder().decode(asked.signed(der))))
        assertArrayEquals(arrayOf("nonce", "sig", "ts"), proof.keys().asSequence().toList().sorted().toTypedArray())
        // The header is base64url, the signature inside it standard base64, as Go writes bytes in JSON.
        assertArrayEquals(der, Base64.getDecoder().decode(proof.getString("sig")))
    }
}
