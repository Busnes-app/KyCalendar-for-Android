package org.kysecurity.calendar.core.keyring

/** The pending native sign-in, as the coordinator sees it. Android implements it over Keystore. */
interface PendingFlows {
    fun save(flow: PendingNativeFlow)
    fun load(nowMs: Long): PendingNativeFlow?
    fun clear()
}

/** An accepted callback and the flow it belongs to (the seed and PKCE verifier the exchange needs). */
class AcceptedCallback(val flow: PendingNativeFlow, val result: CallbackParseResult) {
    /** Zeroes the seed and any handoff packet. */
    fun wipe() {
        flow.wipe()
        (result as? CallbackParseResult.Success)?.fragment?.wipe()
    }
}

/**
 * Receives the keyring App Link callback (Wave 3 §2.3 step 6) for Calendar's native sign-in.
 *
 * A callback is accepted only when its scheme, host, path and `state` match the live pending
 * flow (checked in constant time by [KeyringProtocol.parseCallbackUri]). Anything else is
 * ignored without touching the pending seed, so a forged Intent sent to the exported callback
 * Activity can neither wipe nor replace a live sign-in.
 *
 * The first matching callback spends the flow, as KyMessages' lifecycle does: the sealed seed
 * is deleted from disk at once and the flow is held only in memory, with the callback, for the
 * exchange. Any later callback finds no pending flow and is dropped.
 */
class NativeSignIn(
    private val pending: PendingFlows,
    private val callbackHost: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var accepted: AcceptedCallback? = null

    /** True when the callback belongs to the live pending flow; it is then held for the exchange. */
    @Synchronized
    fun deliverCallback(rawUri: String?): Boolean {
        if (accepted != null) return false
        val flow = pending.load(clock()) ?: return false
        val result = KeyringProtocol.parseCallbackUri(rawUri, expectedHost = callbackHost, expectedState = flow.state)
        if (result is CallbackParseResult.Ignored) {
            flow.wipe()
            return false
        }
        // Single use: nothing on disk can be unwrapped again. A failed delete tombstones the flow,
        // so it is never loaded again either.
        runCatching { pending.clear() }
        accepted = AcceptedCallback(flow, result)
        return true
    }

    /** Hands the accepted callback and its flow to the exchange once; the caller wipes it. */
    @Synchronized
    fun takeCallback(): AcceptedCallback? = accepted.also { accepted = null }

    /** Ends the sign-in: wipes the held callback and flow and the pending seed. */
    @Synchronized
    fun cancel() {
        accepted?.wipe()
        accepted = null
        runCatching { pending.clear() }
    }
}
