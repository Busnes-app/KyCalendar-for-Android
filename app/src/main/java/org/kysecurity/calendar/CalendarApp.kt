package org.kysecurity.calendar

import android.app.Application
import org.kysecurity.calendar.core.keyring.KeyringOriginPolicy
import org.kysecurity.calendar.core.keyring.NativeSignIn
import org.kysecurity.calendar.core.keyring.PendingFlows
import org.kysecurity.calendar.core.keyring.PendingNativeFlow
import org.kysecurity.calendar.storage.PendingSeedStore

class CalendarApp : Application() {
    /** The native sign-in coordinator; its pending seed survives process death in Keystore. */
    val signIn: NativeSignIn by lazy {
        val store = PendingSeedStore(this)
        NativeSignIn(
            pending = object : PendingFlows {
                override fun load(nowMs: Long): PendingNativeFlow? = store.load(nowMs)
                override fun clear() = store.clear()
            },
            callbackHost = KeyringOriginPolicy.callbackHost(BuildConfig.IS_STAGING).orEmpty(),
        )
    }
}
