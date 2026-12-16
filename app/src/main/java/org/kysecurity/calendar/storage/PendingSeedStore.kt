package org.kysecurity.calendar.storage

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject
import org.kysecurity.calendar.core.keyring.KeyringProtocol
import org.kysecurity.calendar.core.keyring.PendingNativeFlow
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The pending sign-in seed (Wave 3 §3.2), copied from the pending-flow half of
 * KyMessages-for-Android `KeyringSubkeyStore`. It survives process death while the Custom Tab is
 * in front: the ephemeral X-Wing seed, PKCE verifier and challenge are sealed under a fresh
 * Keystore AES-256-GCM key per flow (`setUnlockedDeviceRequired`), in `noBackupFilesDir`.
 *
 * Calendar never caches the keyring subkey (Android design §3.2 step 5): there is no subkey
 * record here, and none anywhere else.
 */
class PendingSeedStore(
    private val context: Context,
    /** Keystore access for the pending-seed keys; replaceable only so tests can make deletes fail. */
    private val pendingKeys: PendingKeys = KeystorePendingKeys,
) {
    /** The Keystore keys sealing pending sign-in seeds, one per flow. */
    interface PendingKeys {
        fun delete(alias: String)
        fun aliases(): List<String>
    }

    private object KeystorePendingKeys : PendingKeys {
        private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        override fun delete(alias: String) {
            val ks = keyStore()
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
        override fun aliases(): List<String> =
            keyStore().aliases().toList().filter { it == PENDING_SEED_KEY_ALIAS || it.startsWith("$PENDING_SEED_KEY_ALIAS.") }
    }

    /** Flow ids whose cleanup failed: never loaded again, across restarts. */
    private val tombstones = context.getSharedPreferences("keyring_pending_tombstones", Context.MODE_PRIVATE)
    private val dir: File = context.noBackupFilesDir
    private val pendingFile = File(dir, PENDING_SEED_FILENAME)
    private val pendingMetaFile = File(dir, PENDING_META_FILENAME)
    private val lock = ReentrantLock()

    fun save(flow: PendingNativeFlow): Unit = lock.withLock {
        // A fresh id and Keystore key per flow, so one flow's leftovers can never open another's.
        runCatching { clearLocked() }
        val flowId = UUID.randomUUID().toString()
        val meta = JSONObject()
            .put("flow_id", flowId)
            .put("origin", flow.origin)
            .put("pin", flow.pin ?: "")
            .put("expected_issuer", flow.expectedIssuer)
            .put("expected_client_id", flow.expectedClientId)
            .put("redirect_uri", flow.redirectUri)
            .put("state", flow.state)
            .put("keyring_pk", flow.keyringPk)
            .put("expires_at_ms", flow.expiresAtMs)
            .put("fresh", flow.fresh)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        val secretJson = JSONObject()
            .put("seed", KeyringProtocol.encodeBase64UrlNoPad(flow.seed))
            .put("code_verifier", flow.codeVerifier)
            .put("code_challenge", flow.codeChallenge)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        try {
            val sealed = cipher(flowId).seal(secretJson, aad(flow.state, flow.keyringPk))
            atomicWrite(pendingMetaFile, meta)
            atomicWrite(pendingFile, sealed)
        } catch (e: Exception) {
            // Leave nothing half-written: no metadata, key alias or temporary file.
            runCatching { clearLocked() }
            throw e
        } finally {
            secretJson.fill(0)
        }
    }

    /** The live pending flow, or null; an expired, tombstoned or unreadable one is cleared. */
    fun load(nowMs: Long): PendingNativeFlow? = lock.withLock {
        if (!pendingFile.exists() || !pendingMetaFile.exists()) return null
        return try {
            val meta = JSONObject(String(pendingMetaFile.readBytes(), StandardCharsets.UTF_8))
            val expiresAtMs = meta.getLong("expires_at_ms")
            if (expiresAtMs <= nowMs) {
                runCatching { clearLocked() }
                return null
            }
            val flowId = meta.getString("flow_id")
            if (flowId in tombstoned()) return null
            val state = meta.getString("state")
            val keyringPk = meta.getString("keyring_pk")
            val raw = cipher(flowId).open(pendingFile.readBytes(), aad(state, keyringPk))
            try {
                val sec = JSONObject(String(raw, StandardCharsets.UTF_8))
                val seed = KeyringProtocol.decodeStrictBase64UrlNoPad(sec.getString("seed")) ?: run {
                    runCatching { clearLocked() }
                    return null
                }
                PendingNativeFlow(
                    origin = meta.getString("origin"),
                    pin = meta.optString("pin", "").ifBlank { null },
                    expectedIssuer = meta.getString("expected_issuer"),
                    expectedClientId = meta.getString("expected_client_id"),
                    redirectUri = meta.getString("redirect_uri"),
                    state = state,
                    keyringPk = keyringPk,
                    seed = seed,
                    codeVerifier = sec.getString("code_verifier"),
                    codeChallenge = sec.getString("code_challenge"),
                    expiresAtMs = expiresAtMs,
                    fresh = meta.optBoolean("fresh", false),
                )
            } finally {
                raw.fill(0)
            }
        } catch (_: Exception) {
            runCatching { clearLocked() }
            null
        }
    }

    fun clear(): Unit = lock.withLock { clearLocked() }

    /**
     * Deletes both files and every pending-seed key, then checks they are gone. If anything
     * survives, the flow is tombstoned durably (never loaded again) and the failure is reported.
     */
    private fun clearLocked() {
        val flowId = runCatching {
            JSONObject(String(pendingMetaFile.readBytes(), StandardCharsets.UTF_8)).optString("flow_id", "")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        pendingFile.delete()
        pendingMetaFile.delete()
        tmp(pendingFile).delete()
        tmp(pendingMetaFile).delete()
        runCatching { pendingKeys.aliases().forEach { runCatching { pendingKeys.delete(it) } } }
        val keysLeft = runCatching { pendingKeys.aliases().isNotEmpty() }.getOrDefault(true)
        if (pendingFile.exists() || pendingMetaFile.exists() || tmp(pendingFile).exists() || tmp(pendingMetaFile).exists() || keysLeft) {
            flowId?.let { id -> tombstones.edit(commit = true) { putStringSet(TOMBSTONES, tombstoned() + id) } }
            throw java.io.IOException("Could not delete the pending sign-in.")
        }
    }

    private fun tombstoned(): Set<String> = tombstones.getStringSet(TOMBSTONES, emptySet()).orEmpty()

    private fun cipher(flowId: String) = KeystoreCipher(
        alias = "$PENDING_SEED_KEY_ALIAS.$flowId",
        unlockedDeviceRequired = true,
        userAuthenticationRequired = false,
    )

    private fun aad(state: String, keyringPk: String): ByteArray =
        "keyring-pending-seed/v1|$state|$keyringPk".toByteArray(StandardCharsets.UTF_8)

    private fun tmp(target: File) = File(dir, "${target.name}.tmp")

    private fun atomicWrite(target: File, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = tmp(target)
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw java.io.IOException("Could not replace ${target.name}.")
        }
    }

    companion object {
        const val PENDING_SEED_KEY_ALIAS = "org.kysecurity.calendar.keyring_pending_seed.v1"
        const val PENDING_SEED_FILENAME = "keyring-pending-seed.bin"
        const val PENDING_META_FILENAME = "keyring-pending-seed-meta.json"
        private const val TOMBSTONES = "tombstones"
    }
}
