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
 *
 * With [writing] the phone also gets its own signing key for this sign-in ([PhoneWriter]). Without one, or when
 * the server doesn't take it, the account opens all the same and can only be read.
 */
class AccountUnlock(
    private val core: CalendarCore,
    private val phone: PhoneLock,
    private val keysOf: (storeId: String) -> CalendarKeys,
    private val api: (HostedSession) -> SyncApi,
    private val opening: Any,
    private val signedIn: (storeId: String, address: String) -> Unit = { _, _ -> },
    private val writing: Writing? = null,
) : SignInKeys {
    class Writing(
        val writerOf: (storeId: String) -> PhoneWriter,
        val register: (HostedSession, body: ByteArray) -> ApiResult<Unit>,
        val nowMs: () -> Long,
    )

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
        var key: PhoneWriter.Key? = null
        val account = try {
            key = newKey(session)
            core.unlock(served, payload, key?.let { NewWriter(session.proofBinding!!, it.publicKey, writing!!.nowMs()) })
        } catch (_: CoreRefused) {
            forget(session, key)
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
        return Unlocked(session, account, key)
    }

    private val ApiResult<Unit>.unclear get() = this == ApiResult.Unreachable || (this is ApiResult.Failed && status >= 500)

    private fun newKey(session: HostedSession): PhoneWriter.Key? {
        val writers = writing?.writerOf ?: return null
        if (session.proofBinding == null) return null
        return synchronized(opening) { runCatching { writers(session.storeId).make() }.getOrNull() }
    }

    private fun forget(session: HostedSession, key: PhoneWriter.Key?) {
        if (key != null) synchronized(opening) { runCatching { writing!!.writerOf(session.storeId).forget(key) } }
    }

    private inner class Unlocked(private val session: HostedSession, private val account: FreshAccount, private val key: PhoneWriter.Key?) :
        UnlockedAccount {
        override fun hold(save: (keep: (signInId: String) -> Unit) -> Unit) {
            val asked = synchronized(opening) { store(save) } ?: return
            // Outside the lock: opening the calendars doesn't wait for the server.
            val sent = runCatching {
                writing!!.register(session, asked).let { if (it.unclear) writing.register(session, asked) else it }
            }.getOrDefault(ApiResult.Unreachable)
            // With no clear answer the server may have taken the key: a refused save will say if it didn't.
            if (sent is ApiResult.Failed && !sent.unclear) forget(session, key)
        }

        /** Null when there is no key to register. */
        private fun store(save: (keep: (signInId: String) -> Unit) -> Unit): ByteArray? {
            var signIn: String? = null
            check()
            val files = keysOf(session.storeId)
            var storing = false
            try {
                save { signInId ->
                    signIn = signInId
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
            if (writing == null) return null
            val writer = writing.writerOf(session.storeId)
            // An earlier sign-in's key has no use left.
            return runCatching {
                val asked = account.registration()
                val body = asked.signed(writer.signWith(key!!, asked.message))
                writer.keep(key, signIn!!)
                body
            }.onFailure { runCatching { writer.delete() } }.getOrNull()
        }

        /** Closes its calendars too. A key that no sign-in kept goes. */
        override fun close() {
            account.close()
            forgetUnkept(session, key)
        }
    }

    private fun forgetUnkept(session: HostedSession, key: PhoneWriter.Key?) {
        if (key != null) synchronized(opening) { runCatching { writing!!.writerOf(session.storeId).forgetUnkept(key) } }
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
