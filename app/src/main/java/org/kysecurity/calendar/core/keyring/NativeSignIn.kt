package org.kysecurity.calendar.core.keyring

/** The pending native sign-in, as the coordinator sees it. Android implements it over Keystore. */
interface PendingFlows {
    fun load(nowMs: Long): PendingNativeFlow?
    fun clear()
}

/**
 * Receives the keyring App Link callback (Wave 3 §2.3 step 6) for Calendar's native sign-in.
 *
 * A callback is accepted only when its scheme, host, path and `state` match the live pending
 * flow (checked in constant time by [KeyringProtocol.parseCallbackUri]). Anything else is
 * ignored without touching the pending seed, so a forged Intent sent to the exported callback
 * Activity can neither wipe nor replace a live sign-in. An accepted callback is held in memory
 * only, for the exchange step; it is never written to disk.
 */
class NativeSignIn(
    private val pending: PendingFlows,
    private val callbackHost: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var accepted: CallbackParseResult? = null

    /** True when the callback belongs to the live pending flow and is now held for the exchange. */
    @Synchronized
    fun deliverCallback(rawUri: String?): Boolean {
        val flow = pending.load(clock()) ?: return false
        try {
            val result = KeyringProtocol.parseCallbackUri(rawUri, expectedHost = callbackHost, expectedState = flow.state)
            if (result is CallbackParseResult.Ignored) return false
            (accepted as? CallbackParseResult.Success)?.fragment?.wipe()
            accepted = result
            return true
        } finally {
            flow.wipe()
        }
    }

    /** Hands the accepted callback to the exchange once, and forgets it. */
    @Synchronized
    fun takeCallback(): CallbackParseResult? = accepted.also { accepted = null }

    /** Ends the sign-in: drops the held callback (wiping its handoff packet) and the pending seed. */
    @Synchronized
    fun cancel() {
        (accepted as? CallbackParseResult.Success)?.fragment?.wipe()
        accepted = null
        pending.clear()
    }
}
