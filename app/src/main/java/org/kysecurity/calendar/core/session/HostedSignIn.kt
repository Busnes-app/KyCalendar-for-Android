package org.kysecurity.calendar.core.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.kysecurity.calendar.core.keyring.AcceptedCallback
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import org.kysecurity.calendar.core.keyring.AppLinkPreflightResult
import org.kysecurity.calendar.core.keyring.BrowserSelection
import org.kysecurity.calendar.core.keyring.CallbackParseResult
import org.kysecurity.calendar.core.keyring.KeyringException
import org.kysecurity.calendar.core.keyring.KeyringProtocol
import org.kysecurity.calendar.core.keyring.KeyringUiState
import org.kysecurity.calendar.core.keyring.NativeSignIn
import org.kysecurity.calendar.core.keyring.PendingFlows
import org.kysecurity.calendar.core.keyring.PendingNativeFlow
import java.util.concurrent.locks.ReentrantLock

/** What the sign-in needs from the phone. */
interface SignInDevice {
    /** Whether the callback link reaches this app and no other. */
    fun preflight(): AppLinkPreflightResult
    fun browsers(): BrowserSelection
    fun open(url: String, browser: AllowedBrowser): Boolean
}

/** Opens the account with the key a sign-in brought, and keeps what the phone needs later. */
interface SignInKeys {
    /** Throws a [SignInException] while the phone can't keep keys. */
    fun check()

    /** Blocks on the network. Throws a [SignInException]; [appKey] stays the caller's to zero. */
    fun unlock(session: HostedSession, appKey: ByteArray): UnlockedAccount
}

interface UnlockedAccount : AutoCloseable {
    /**
     * Runs [save], which calls `keep` with the new sign-in's ID just before it stores the session.
     * When [save] throws, no keys of this sign-in stay.
     */
    fun hold(save: (keep: (signInId: String) -> Unit) -> Unit)
}

/**
 * The hosted sign-in (Wave 3 §2.3), after KyMessages-for-Android's `KeyringLifecycle` but without
 * its key cache: start, browser, App Link callback, exchange, key handoff, session.
 *
 * The session is kept only when all of it succeeds. A sign-in that ends early ends the session the
 * server may have made, too. The app key from the handoff opens the account once ([SignInKeys]) and
 * is zeroed; it is never stored.
 *
 * Calls block on disk and network. One runs at a time; a second is ignored. Only [cancel] is never
 * lost: the step under way sees it before it opens a browser and before it keeps a session, and a
 * session it saved meanwhile is ended again.
 */
class HostedSignIn(
    /** False in every build but staging: nothing starts, and no callback is acted on. */
    private val enabled: Boolean,
    private val origin: String,
    private val issuer: String,
    private val clientId: String,
    private val auth: AuthApi,
    private val pending: PendingFlows,
    private val callbacks: NativeSignIn,
    private val keeper: SessionKeeper,
    private val device: SignInDevice,
    private val keys: SignInKeys,
    private val describe: (SignInFailure) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val running = ReentrantLock()

    /** Held only to read and change [cancels] and [kept] together, never while a step works. A
     *  sign-in is complete or cancelled, whichever takes [kept] first. */
    private val outcome = Any()

    /** How often the person has cancelled, counted without waiting for [running]. */
    private var cancels = 0

    /** [cancels] when the present sign-in began. */
    private var begunAt = 0

    /** The session the step under way has saved, until that step is over. */
    private var kept: HostedSession? = null

    /** Null outside tests. Called just before a step is found complete, then again in the middle. */
    internal var completing: ((decided: Boolean) -> Unit)? = null
    private val mutableState = MutableStateFlow<KeyringUiState>(KeyringUiState.Idle)
    val state: StateFlow<KeyringUiState> = mutableState
    private val redirectUri = origin + KeyringProtocol.CALLBACK_PATH

    fun begin(fresh: Boolean = false) {
        val now = synchronized(outcome) { cancels }
        once {
            synchronized(outcome) { begunAt = now }
            start(fresh)
        }
    }

    private fun start(fresh: Boolean) {
        mutableState.value = KeyringUiState.Starting
        keys.check()
        when (val link = device.preflight()) {
            AppLinkPreflightResult.Verified -> Unit
            is AppLinkPreflightResult.LinkHandlingDisabled -> return show(KeyringUiState.LinkHandlingDisabled(origin, link.host, link.packageName, fresh))
            is AppLinkPreflightResult.UnverifiedBuild -> return show(KeyringUiState.UnverifiedBuild(origin, link.host))
        }
        val browsers = device.browsers()
        if (browsers is BrowserSelection.InstallRequired) {
            return show(KeyringUiState.BrowserInstallRequired(browsers.candidates, origin, fresh))
        }
        val url = authorizeUrl(fresh)
        when (browsers) {
            is BrowserSelection.Direct -> open(url, browsers.browser, fresh)
            is BrowserSelection.Picker -> show(KeyringUiState.BrowserPicker(origin, url, browsers.browsers))
        }
    }

    fun pick(browser: AllowedBrowser) = once {
        val picker = mutableState.value as? KeyringUiState.BrowserPicker ?: return@once
        open(picker.authorizeUrl, browser, fresh = false)
    }

    private fun authorizeUrl(fresh: Boolean): String {
        val creds = KeyringProtocol.generateEphemeralCredentials()
        try {
            val started = auth.start(creds.keyringPk, creds.codeChallenge, fresh)
            val url = KeyringProtocol.assertNativeAuthorizeUrl(
                started.authorizeUrl, issuer, redirectUri, creds.keyringPk, creds.codeChallenge, started.state,
            )
            val flow = PendingNativeFlow(
                origin = origin, pin = null, expectedIssuer = issuer, expectedClientId = clientId, redirectUri = redirectUri,
                state = started.state, keyringPk = creds.keyringPk, seed = creds.seed, codeVerifier = creds.codeVerifier,
                codeChallenge = creds.codeChallenge, expiresAtMs = clock() + KeyringProtocol.SEED_TTL_MS, fresh = fresh,
            )
            callbacks.cancel()
            try {
                pending.save(flow)
            } catch (_: Exception) {
                throw SignInException(SignInFailure.STORAGE)
            }
            return url
        } finally {
            creds.wipe()
        }
    }

    private fun open(url: String, browser: AllowedBrowser, fresh: Boolean) {
        if (cancelled()) return
        show(KeyringUiState.AwaitingBrowser(origin, url, browser.packageName, fresh))
        if (!device.open(url, browser)) {
            callbacks.cancel()
            show(KeyringUiState.NoCallback(origin, fresh))
        }
    }

    /** Finishes the sign-in if its callback has arrived; true when there was one. */
    fun resume(): Boolean {
        if (!enabled) return false
        var found = false
        once {
            val callback = callbacks.takeCallback() ?: return@once
            found = true
            show(KeyringUiState.Exchanging)
            try {
                finish(callback)
            } finally {
                callback.wipe()
            }
            show(KeyringUiState.Idle)
        }
        return found
    }

    /** The person came back from the browser and no callback followed. */
    fun returnedWithoutCallback() = once {
        val waiting = mutableState.value as? KeyringUiState.AwaitingBrowser ?: return@once
        callbacks.cancel()
        show(KeyringUiState.NoCallback(origin, waiting.fresh))
    }

    /**
     * Ends the sign-in and returns to the start screen. While a step is running, that step does it
     * at its end; a session it may have got by then is ended on the server too.
     */
    fun cancel() {
        val saved = synchronized(outcome) {
            cancels++
            takeKept()
        }
        saved?.let(keeper::undo)
        once {}
    }

    internal fun cancelled() = synchronized(outcome) { cancels != begunAt }

    private fun takeKept(): HostedSession? = synchronized(outcome) { kept.also { kept = null } }

    private fun finish(callback: AcceptedCallback) {
        if (cancelled()) return
        val flow = callback.flow
        val success = when (val r = callback.result) {
            is CallbackParseResult.Success -> r
            is CallbackParseResult.OAuthError -> throw SignInException(SignInFailure.CANCELLED)
            is CallbackParseResult.FragmentRejected, CallbackParseResult.Ignored -> throw SignInException(SignInFailure.NO_KEY)
        }
        // Without a key there is nothing to sign in for, so the code isn't spent.
        val fragment = success.fragment ?: throw SignInException(SignInFailure.NO_KEY)
        val asked = keeper.phoneTime()
        val session = auth.exchange(origin, success.code, flow.state, flow.codeVerifier, flow.keyringPk)
        try {
            val binding = auth.claimBinding(session.token)
            // The handoff must be for the account that was signed in, not merely for some account.
            if (!binding.handoffExpected || binding.orgId != session.orgId || binding.userId != session.subject) {
                throw SignInException(SignInFailure.NO_KEY)
            }
            val appKey = KeyringProtocol.openHandoffPacket(
                flow.seed, binding, fragment, flow.expectedIssuer, flow.expectedClientId, flow.redirectUri, flow.keyringPk,
            )
            val account = try {
                keys.unlock(session, appKey)
            } finally {
                appKey.fill(0)
            }
            account.use { it.hold { keep -> keeper.signedIn(session, asked, keep) { !cancelled() } } }
            synchronized(outcome) { kept = session }
        } catch (e: Exception) {
            keeper.discard(session)
            throw e
        }
    }

    private fun show(state: KeyringUiState) {
        mutableState.value = state
    }

    private fun once(step: () -> Unit) {
        if (!enabled || !running.tryLock()) return
        val saved: HostedSession?
        try {
            step()
        } catch (e: Exception) {
            val failure = when (e) {
                is SignInException -> e.failure
                is KeyringException -> if (mutableState.value is KeyringUiState.Exchanging) SignInFailure.NO_KEY else SignInFailure.SERVER
                else -> SignInFailure.SERVER
            }
            show(KeyringUiState.Locked(describe(failure), origin, errorCode = failure.name))
        } finally {
            if (cancelled()) {
                // Left on disk, the flow still brings no session: every later step looks here first.
                runCatching { callbacks.cancel() }
                takeKept()?.let(keeper::undo)
                show(KeyringUiState.Idle)
            }
            saved = synchronized(outcome) { kept }
            running.unlock()
        }
        // It came after that look and before the unlock. Without one, the sign-in is complete.
        completing?.invoke(false)
        val complete = synchronized(outcome) {
            (!cancelled()).also { complete ->
                completing?.invoke(true)
                // Another step may have saved its own by now.
                if (complete && kept === saved) kept = null
            }
        }
        if (!complete && (saved != null || mutableState.value != KeyringUiState.Idle)) once {}
    }
}
