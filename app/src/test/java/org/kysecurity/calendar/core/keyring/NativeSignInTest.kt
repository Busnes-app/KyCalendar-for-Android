package org.kysecurity.calendar.core.keyring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeSignInTest {
    private class FakeFlows(var flow: PendingNativeFlow?) : PendingFlows {
        var cleared = 0
        override fun load(nowMs: Long): PendingNativeFlow? = flow?.takeIf { it.expiresAtMs > nowMs }?.let { it.copy(seed = it.seed.copyOf()) }
        override fun clear() {
            cleared++
            flow = null
        }
    }

    private val host = "calendar.krotri.app"
    private fun flow(state: String = "s".repeat(43)) = PendingNativeFlow(
        origin = "https://calendar.krotri.app", pin = null, expectedIssuer = "https://id.krotri.app",
        expectedClientId = "kycalendar", redirectUri = "https://$host/auth/android/callback", state = state,
        keyringPk = "pk", seed = ByteArray(32) { 7 }, codeVerifier = "v", codeChallenge = "c", expiresAtMs = 10_000,
    )

    @Test
    fun acceptsOnlyTheLiveFlowsCallback() {
        val flows = FakeFlows(flow())
        val signIn = NativeSignIn(flows, host) { 1_000 }
        val state = "s".repeat(43)
        // Forged: another state, another host, another path, a custom scheme.
        for (uri in listOf(
            "https://$host/auth/android/callback?code=c&state=${"x".repeat(43)}",
            "https://evil.example/auth/android/callback?code=c&state=$state",
            "https://$host/other?code=c&state=$state",
            "kycalendar://auth/android/callback?code=c&state=$state",
            null,
        )) {
            assertFalse(signIn.deliverCallback(uri), "accepted $uri")
        }
        assertEquals(0, flows.cleared, "a forged callback touched the pending seed")
        assertNull(signIn.takeCallback())

        assertTrue(signIn.deliverCallback("https://$host/auth/android/callback?code=the-code&state=$state"))
        val got = signIn.takeCallback()
        assertTrue(got is CallbackParseResult.Success && got.code == "the-code", "got $got")
        assertNull(signIn.takeCallback(), "a callback was handed out twice")
    }

    @Test
    fun noPendingFlowAcceptsNothing() {
        val expired = NativeSignIn(FakeFlows(flow()), host) { 20_000 }
        assertFalse(expired.deliverCallback("https://$host/auth/android/callback?code=c&state=${"s".repeat(43)}"))
        val none = NativeSignIn(FakeFlows(null), host) { 0 }
        assertFalse(none.deliverCallback("https://$host/auth/android/callback?code=c&state=${"s".repeat(43)}"))
    }

    @Test
    fun cancelClearsTheSeedAndTheHeldCallback() {
        val flows = FakeFlows(flow())
        val signIn = NativeSignIn(flows, host) { 1_000 }
        assertTrue(signIn.deliverCallback("https://$host/auth/android/callback?code=c&state=${"s".repeat(43)}"))
        signIn.cancel()
        assertEquals(1, flows.cleared)
        assertNull(signIn.takeCallback())
    }
}
