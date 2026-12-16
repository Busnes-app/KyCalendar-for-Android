package org.kysecurity.calendar.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.core.keyring.PendingNativeFlow
import java.io.File

/** The pending seed survives under Keystore until cleared, and clearing leaves nothing behind. */
@RunWith(AndroidJUnit4::class)
class PendingSeedStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = PendingSeedStore(context)

    @After
    fun clear() {
        runCatching { store.clear() }
    }

    private fun flow(expires: Long) = PendingNativeFlow(
        origin = "https://calendar.krotri.app", pin = null, expectedIssuer = "https://id.krotri.app",
        expectedClientId = "kycalendar", redirectUri = "https://calendar.krotri.app/auth/android/callback",
        state = "s".repeat(43), keyringPk = "pk", seed = ByteArray(32) { 7 }, codeVerifier = "v".repeat(43),
        codeChallenge = "c", expiresAtMs = expires,
    )

    @Test
    fun savesLoadsAndClears() {
        store.save(flow(System.currentTimeMillis() + 60_000))
        val loaded = store.load(System.currentTimeMillis())!!
        assertArrayEquals(ByteArray(32) { 7 }, loaded.seed)
        assertEquals("v".repeat(43), loaded.codeVerifier)
        store.clear()
        assertNull(store.load(System.currentTimeMillis()))
        assertFalse(File(context.noBackupFilesDir, PendingSeedStore.PENDING_SEED_FILENAME).exists())
    }

    @Test
    fun clearingRemovesHalfWrittenFiles() {
        val dir = context.noBackupFilesDir
        val stray = listOf(
            File(dir, PendingSeedStore.PENDING_SEED_FILENAME + ".tmp"),
            File(dir, PendingSeedStore.PENDING_META_FILENAME + ".tmp"),
        )
        stray.forEach { it.writeBytes(byteArrayOf(1)) }
        store.clear()
        stray.forEach { assertFalse("${it.name} survived a clear", it.exists()) }
    }

    @Test
    fun anExpiredFlowIsClearedOnLoad() {
        store.save(flow(System.currentTimeMillis() + 1_000))
        assertNull(store.load(System.currentTimeMillis() + 2_000))
        assertFalse(File(context.noBackupFilesDir, PendingSeedStore.PENDING_META_FILENAME).exists())
    }
}
