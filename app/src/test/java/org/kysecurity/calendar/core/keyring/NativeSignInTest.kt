package org.kysecurity.calendar.core.keyring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.ui.SignInConfig

class NativeSignInTest {
    private class FakeFlows(var flow: PendingNativeFlow?) : PendingFlows {
        var cleared = 0
        override fun save(flow: PendingNativeFlow) {
            this.flow = flow
        }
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
        // Forged: another state, another host, another port, another path, a custom scheme.
        for (uri in listOf(
            "https://$host/auth/android/callback?code=c&state=${"x".repeat(43)}",
            "https://evil.example/auth/android/callback?code=c&state=$state",
            "https://$host:8443/auth/android/callback?code=c&state=$state",
            "https://$host/other?code=c&state=$state",
            "kycalendar://auth/android/callback?code=c&state=$state",
            null,
        )) {
            assertFalse(signIn.deliverCallback(uri), "accepted $uri")
        }
        assertEquals(0, flows.cleared, "a forged callback touched the pending seed")
        assertNull(signIn.takeCallback())

        val callback = "https://$host/auth/android/callback?code=the-code&state=$state"
        assertTrue(signIn.deliverCallback(callback))
        // The first matching callback spends the flow: the sealed seed is gone from disk at once.
        assertEquals(1, flows.cleared, "the accepted flow stayed on disk")
        assertFalse(signIn.deliverCallback(callback), "a second matching callback was accepted")
        val got = signIn.takeCallback()!!
        val result = got.result
        assertTrue(result is CallbackParseResult.Success && result.code == "the-code", "got $result")
        assertEquals("v", got.flow.codeVerifier)
        assertTrue(got.flow.seed.all { it == 7.toByte() }, "the held flow lost its seed")
        assertNull(signIn.takeCallback(), "a callback was handed out twice")
        assertFalse(signIn.deliverCallback(callback), "a replay after the hand-off was accepted")
    }

    @Test
    fun aBuildWithoutHostedSignInAcceptsNoCallback() {
        val flows = FakeFlows(flow())
        val signIn = NativeSignIn(flows, SignInConfig.callbackHost(origin = "", staging = false)) { 1_000 }
        val state = "s".repeat(43)
        for (uri in listOf("https://$host/auth/android/callback?code=c&state=$state", "https:///auth/android/callback?code=c&state=$state")) {
            assertFalse(signIn.deliverCallback(uri), "accepted $uri")
        }
        assertEquals(0, flows.cleared)
        assertEquals(host, SignInConfig.callbackHost(origin = "https://$host", staging = false))
        assertEquals("calendar.staging.krotri.app", SignInConfig.callbackHost(origin = "https://calendar.staging.krotri.app", staging = true))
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
        assertEquals(2, flows.cleared)
        assertNull(signIn.takeCallback())
    }
}
