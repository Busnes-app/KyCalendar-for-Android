package org.kysecurity.calendar

import org.json.JSONArray
import org.json.JSONObject
import org.kysecurity.calendar.core.open.CalendarCore
import org.kysecurity.calendar.core.open.CalendarOpener
import org.kysecurity.calendar.core.open.CoreRefused
import org.kysecurity.calendar.core.open.FreshAccount
import org.kysecurity.calendar.core.open.KeptAccount
import org.kysecurity.calendar.core.open.KeptRecords
import org.kysecurity.calendar.core.open.NewWriter
import org.kysecurity.calendar.core.open.OpenCalendar
import org.kysecurity.calendar.core.open.Refusal
import org.kysecurity.calendar.core.open.SealedParts
import org.kysecurity.calendar.core.open.ToSign
import org.kysecurity.calendar.core.sync.LateParts
import org.kysecurity.calendar.gocore.mobile.Account
import org.kysecurity.calendar.gocore.mobile.Calendar
import org.kysecurity.calendar.gocore.mobile.Mobile
import org.kysecurity.calendar.gocore.mobile.SealedEntry
import java.util.Base64

/** [CalendarCore] through the Go core AAR. Its errors carry one fixed word and nothing of the content. */
object GoCalendarCore : CalendarCore, LateParts {
    override fun of(sealed: ByteArray, before: ByteArray, late: List<Int>, newest: Long): List<Int>? = try {
        val base64 = Base64.getEncoder()
        val asked = JSONObject().put("Sealed", base64.encodeToString(sealed)).put("Before", base64.encodeToString(before))
            .put("Late", JSONArray(late)).put("Newest", newest)
        when (val said = String(Mobile.lateParts(asked.toString().toByteArray()))) {
            "null" -> emptyList() // how Go writes an empty list
            else -> JSONArray(said).let { all -> (0 until all.length()).map(all::getInt) }
        }
    } catch (_: Exception) {
        null
    }

    /** The name of a new entry; the UID in it is the entry's own. */
    fun newName(): String = Mobile.newUID() + CalendarOpener.NAME_END

    override fun unlock(served: ByteArray, payload: ByteArray, writer: NewWriter?): FreshAccount = Fresh(
        asked {
            if (writer == null) Mobile.unlockAccount(served, payload)
            else Mobile.unlockAccountForWriting(served, payload, writer.binding, writer.publicKey, writer.nowMs)
        },
    )

    override fun writeToSign(request: ByteArray, body: ByteArray, nowMs: Long): ToSign = Signable(asked { Mobile.writeToSign(request, body, nowMs) })

    override fun openKept(served: ByteArray, floor: ByteArray, keys: ByteArray): KeptAccount = Kept(asked { Mobile.openKept(served, floor, keys) })

    private class Signable(private val it: org.kysecurity.calendar.gocore.mobile.ToSign) : ToSign {
        override val message: ByteArray = it.message()
        override fun signed(signature: ByteArray): ByteArray = asked { it.signed(signature) }
    }

    private class Fresh(private val account: Account) : FreshAccount {
        override val address: String = account.address()
        override val safetyNumber: String = account.safetyNumber()
        override fun openCalendar(served: ByteArray): OpenCalendar = Opened(asked { account.openCalendar(served) })
        override fun registration(): ToSign = Signable(asked { account.writerRegistration() })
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
        override fun writeRefusal(): String = calendar.writeRefusal()
        override fun sealNew(component: String, uid: String, fields: ByteArray, nowMs: Long): SealedParts = parts(
            asked { if (component == TASK) calendar.sealNewTask(uid, fields, nowMs) else calendar.sealNewEvent(uid, fields, nowMs) },
        )
        override fun sealEdit(component: String, served: ByteArray, edit: ByteArray, zone: String, nowMs: Long): SealedParts = parts(
            asked { if (component == TASK) calendar.sealEditTask(served, edit, zone, nowMs) else calendar.sealEditEvent(served, edit, nowMs) },
        )
        override fun sealWithout(served: ByteArray, recurrenceId: String, nowMs: Long): SealedParts? =
            asked { calendar.sealDeleteOccurrence(served, recurrenceId, nowMs) }?.let(::parts)
        private fun parts(it: SealedEntry) = SealedParts(String(it.skeleton(), Charsets.UTF_8), it.sealed())
        override fun close() = calendar.close()
    }

    private const val TASK = "VTODO"

    /** gomobile throws a plain Exception whose message is the Go error's text. */
    private fun <T> asked(call: () -> T): T = try {
        call()
    } catch (e: Exception) {
        throw CoreRefused(Refusal.of(e.message))
    }
}
