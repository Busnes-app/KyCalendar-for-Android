package org.kysecurity.calendar

import android.app.Application
import androidx.annotation.VisibleForTesting
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy
import org.kysecurity.calendar.core.keyring.NativeSignIn
import org.kysecurity.calendar.core.keyring.PendingFlows
import org.kysecurity.calendar.core.keyring.PendingNativeFlow
import org.kysecurity.calendar.core.sync.SyncRunner
import org.kysecurity.calendar.keyring.SignInBrowser
import org.kysecurity.calendar.storage.PendingSeedStore
import org.kysecurity.calendar.sync.SyncHost
import org.kysecurity.calendar.ui.SignInConfig

class CalendarApp : Application(), SyncHost {
    /** The native sign-in coordinator; its pending seed survives process death in Keystore. */
    val signIn: NativeSignIn by lazy {
        NativeSignIn(pending = pending, callbackHost = KeyringOriginPolicy.callbackHost(BuildConfig.IS_STAGING).orEmpty())
    }

    private val pending: PendingFlows by lazy {
        val store = PendingSeedStore(this)
        object : PendingFlows {
            override fun save(flow: PendingNativeFlow) = store.save(flow)
            override fun load(nowMs: Long): PendingNativeFlow? = store.load(nowMs)
            override fun clear() = store.clear()
        }
    }

    /** The screen the sign-in page opens from. */
    val signInBrowser = SignInBrowser()

    /** Hosted sign-in, in the staging build only; every other build has the demo alone. */
    val hosted: HostedAccount? by lazy { if (SignInConfig.offered(BuildConfig.HOSTED_ORIGIN, BuildConfig.IS_STAGING)) HostedAccount(this, pending, signIn, signInBrowser) else null }

    override fun syncRunner(): SyncRunner? = hosted?.syncRunner()
    override fun signedIn(): Boolean = hosted?.signedIn() == true
    override fun checkSession() {
        hosted?.checkSession()
    }
    override fun askAfterEnd() {
        hosted?.askAfterEnd()
    }
    override fun replanReminders() = tickReminders()

    /** Replaced only by the device test: no build with a hosted account runs there. */
    @VisibleForTesting
    @Volatile
    internal var tickReminders: () -> Unit = { hosted?.reminders?.tick() }
}
