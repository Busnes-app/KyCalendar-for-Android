package org.kysecurity.calendar.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.gocore.mobile.Mobile

/** The Go core AAR (design §3.1) loads on the phone and answers: libgojni is packaged and links. */
@RunWith(AndroidJUnit4::class)
class GoCoreLoadsTest {
    @Test
    fun generatesAKeyPairAndHandsTheSeedOverOnce() {
        val generated = Mobile.generateKey()
        try {
            assertNotNull(generated.publicKey())
            val seed = generated.takeSeed()
            assertEquals(32, seed.size)
            seed.fill(0)
            // JUnit's assertion, not Kotlin's assert: ART runs with assertions disabled.
            val failed = runCatching { generated.takeSeed() }
            assertTrue("a second takeSeed handed the seed over again", failed.isFailure)
        } finally {
            generated.close()
        }
    }
}
