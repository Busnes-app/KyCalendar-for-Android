package org.kysecurity.calendar.core.open

import org.kysecurity.calendar.core.keyring.KeyringProtocol
import org.kysecurity.calendar.core.session.HostedSession
import org.kysecurity.calendar.core.session.SignInException
import org.kysecurity.calendar.core.session.SignInFailure
import org.kysecurity.calendar.core.session.SignInKeys
import org.kysecurity.calendar.core.session.UnlockedAccount
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ChainRecord
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.SyncEngine

/** The phone's screen lock. */
interface PhoneLock {
    /** A PIN, pattern or password is set. */
    val secure: Boolean
    val locked: Boolean
}

/**
 * Turns the key a sign-in brought into the calendar keys this phone keeps. The account opens in
 * memory, with what the server serves to the new [HostedSession]; only the calendars' own keys are
 * stored ([CalendarKeys]). The app key, the account's keys and what opens them are zeroed.
 *
 * [opening] is held while keys are stored, so nobody opens calendars from files half replaced. It
 * is taken before the session keeper's lock, never inside it. [signedIn] hears the account's own address
 * once its sign-in is kept; what it does with it never fails the sign-in.
 */
class AccountUnlock(
    private val core: CalendarCore,
    private val phone: PhoneLock,
    private val keysOf: (storeId: String) -> CalendarKeys,
    private val api: (HostedSession) -> SyncApi,
    private val opening: Any,
    private val signedIn: (storeId: String, address: String) -> Unit = { _, _ -> },
) : SignInKeys {
    override fun check() {
        if (!phone.secure) throw SignInException(SignInFailure.NO_SCREEN_LOCK)
        if (phone.locked) throw SignInException(SignInFailure.PHONE_LOCKED)
    }

    override fun unlock(session: HostedSession, appKey: ByteArray): UnlockedAccount {
        check()
        val server = api(session)
        val slot = server.slot().value() ?: throw SignInException(SignInFailure.NOT_SET_UP)
        val chains = ChainKind.entries.filter { !it.perCalendar }.associateWith { server.whole(it, null) }
        val served = Served.account(session.orgId, session.userId, slot, chains::getValue)
        val own = server.calendars().value().filter { it.own }
        val wraps = server.wraps().value()
        val snapshots = own.map { Served.calendar(it, wraps, server.whole(ChainKind.CALENDAR, it.id), server.whole(ChainKind.GRANT, it.id)) }

        val payload = KeyringProtocol.openSlotSeed(appKey, session.orgId, session.subject, slot.wrapped)
        val account = try {
            core.unlock(served, payload)
        } catch (_: CoreRefused) {
            throw SignInException(SignInFailure.SERVER)
        } finally {
            payload.fill(0)
        }
        // One that doesn't open, without a wrap for one, is left out here; the list then says what is wrong
        // with it. The core still remembers its records, so that it can't come back as it was before them.
        for (snapshot in snapshots) try {
            account.openCalendar(snapshot)
        } catch (_: CoreRefused) {
        }
        return Unlocked(session, account)
    }

    private inner class Unlocked(private val session: HostedSession, private val account: FreshAccount) : UnlockedAccount {
        override fun hold(save: (keep: (signInId: String) -> Unit) -> Unit) = synchronized(opening) {
            check()
            val files = keysOf(session.storeId)
            var storing = false
            try {
                save { signInId ->
                    val floor = files.floor()
                    val kept = account.keep(floor)
                    try {
                        files.raise(kept.floor, floor)
                        storing = true
                        files.store(signInId, account.safetyNumber, kept.keys)
                    } finally {
                        kept.keys.fill(0)
                    }
                }
            } catch (e: Exception) {
                // Keys without their session open nothing. The floor stays: what it says was verified.
                if (storing) runCatching { files.deleteKeys() }
                throw when {
                    e is AccountChanged || (e is CoreRefused && e.reason == Refusal.ACCOUNT) -> SignInException(SignInFailure.ACCOUNT_CHANGED)
                    e is SignInException -> e
                    else -> SignInException(SignInFailure.STORAGE)
                }
            }
            runCatching { signedIn(session.storeId, account.address) }
            Unit
        }

        /** Closes its calendars too. */
        override fun close() = account.close()
    }

    private fun SyncApi.whole(kind: ChainKind, calendar: String?): List<ChainRecord> {
        val all = mutableListOf<ChainRecord>()
        while (true) {
            val page = chain(kind, calendar, all.size.toLong()).value()
            if (page.withIndex().any { (i, r) -> r.seq != all.size + i + 1L } || all.size + page.size > SyncEngine.MAX_CHAIN) {
                throw SignInException(SignInFailure.SERVER)
            }
            all += page
            if (page.size < SyncApi.CHAIN_PAGE) return all
        }
    }

    private fun <T> ApiResult<T>.value(): T = when (this) {
        is ApiResult.Ok -> value
        is ApiResult.Failed -> throw SignInException(
            when (status) {
                429 -> SignInFailure.BUSY
                403 -> SignInFailure.REFUSED
                else -> SignInFailure.SERVER
            },
        )
        ApiResult.Unreachable -> throw SignInException(SignInFailure.OFFLINE)
    }
}
