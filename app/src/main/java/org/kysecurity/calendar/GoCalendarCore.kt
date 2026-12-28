package org.kysecurity.calendar

import org.kysecurity.calendar.core.open.CalendarCore
import org.kysecurity.calendar.core.open.CoreRefused
import org.kysecurity.calendar.core.open.FreshAccount
import org.kysecurity.calendar.core.open.KeptAccount
import org.kysecurity.calendar.core.open.KeptRecords
import org.kysecurity.calendar.core.open.OpenCalendar
import org.kysecurity.calendar.core.open.Refusal
import org.kysecurity.calendar.gocore.mobile.Account
import org.kysecurity.calendar.gocore.mobile.Calendar
import org.kysecurity.calendar.gocore.mobile.Mobile

/** [CalendarCore] through the Go core AAR. Its errors carry one fixed word and nothing of the content. */
object GoCalendarCore : CalendarCore {
    override fun unlock(served: ByteArray, payload: ByteArray): FreshAccount = Fresh(asked { Mobile.unlockAccount(served, payload) })

    override fun openKept(served: ByteArray, floor: ByteArray, keys: ByteArray): KeptAccount = Kept(asked { Mobile.openKept(served, floor, keys) })

    private class Fresh(private val account: Account) : FreshAccount {
        override val address: String = account.address()
        override val safetyNumber: String = account.safetyNumber()
        override fun openCalendar(served: ByteArray): OpenCalendar = Opened(asked { account.openCalendar(served) })
        override fun keep(floor: ByteArray): KeptRecords = asked {
            val kept = account.keep(floor)
            try {
                KeptRecords(kept.floor(), kept.takeKeys())
            } finally {
                kept.close()
            }
        }
        override fun close() = account.close()
    }

    private class Kept(private val account: org.kysecurity.calendar.gocore.mobile.KeptAccount) : KeptAccount {
        override fun openCalendar(served: ByteArray): OpenCalendar = Opened(asked { account.openCalendar(served) })
        override fun floor(): ByteArray = asked { account.floor() }
        override fun close() = account.close()
    }

    private class Opened(private val calendar: Calendar) : OpenCalendar {
        override fun name(): String = asked { calendar.name() }
        override fun openObject(served: ByteArray): ByteArray = asked { calendar.openObject(served) }
        override fun close() = calendar.close()
    }

    /** gomobile throws a plain Exception whose message is the Go error's text. */
    private fun <T> asked(call: () -> T): T = try {
        call()
    } catch (e: Exception) {
        throw CoreRefused(Refusal.of(e.message))
    }
}
