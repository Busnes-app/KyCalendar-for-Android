package org.kysecurity.calendar.core.open

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ChainRecord
import org.kysecurity.calendar.core.sync.KeyringSlot
import org.kysecurity.calendar.core.sync.PinSeal
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.WorkerKey
import java.time.ZoneId

/** The field names and forms are `clientcore`'s; the Go core refuses what doesn't fit them. */
class ServedTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun record(v: Int, seal: PinSeal? = null) = ChainRecord(v.toLong(), b(v), seal)
    private fun json(bytes: ByteArray) = JSONObject(String(bytes))
    private fun same(expected: String, bytes: ByteArray?) = assertEquals(plain(JSONObject(expected)), plain(json(bytes!!)))
    private fun plain(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().associateWith { plain(v.get(it)) }
        is JSONArray -> (0 until v.length()).map { plain(v.get(it)) }
        is Number -> v.toLong()
        else -> v
    }

    private val chain = { kind: ChainKind ->
        when (kind) {
            ChainKind.BUNDLE -> listOf(record(1), record(2))
            ChainKind.DEVICE -> listOf(record(3))
            ChainKind.SLOT -> listOf(record(4))
            ChainKind.PINS -> listOf(record(5, PinSeal(b(6), 7)))
            else -> error("not an account chain")
        }
    }

    @Test
    fun `a sign-in sends the wraps and pins, kept keys do without`() {
        same(
            """{"Org":"o","Account":"a","Bundles":["AQ==","Ag=="],"Devices":["Aw=="],"Slots":["BA=="],
               "Pins":[{"record":"BQ==","sealed":"Bg==","account_key_version":7}],
               "AccountWrapRecord":"Cw==","AccountWrap":"Cg==","InboxWrap":"CQ=="}""",
            Served.account("o", "a", KeyringSlot(b(8), b(9), b(10), b(11)), chain),
        )
        same("""{"Org":"o","Account":"a","Bundles":["AQ==","Ag=="],"Devices":["Aw=="],"Slots":["BA=="]}""", Served.account("o", "a", chain = chain))
    }

    @Test
    fun `the newest live key comes first and the others as older ones`() {
        val calendar = ServerCalendar("c", "personal", "owner", "#fff", listOf("VEVENT"), b(1), rotateRequired = false, subscribed = false, archived = false)
        fun wrap(version: Long, former: Boolean = false, of: String = "c") = CalendarWrap(of, version, b(version.toInt()), b(version.toInt() + 10), former)
        same(
            """{"ID":"c","Chain":["AQ=="],"WrapRecord":"Aw==","WrappedSeed":"DQ==","Metadata":"AQ==",
               "Older":[{"WrapRecord":"Ag==","WrappedSeed":"DA=="},{"WrapRecord":"AQ==","WrappedSeed":"Cw=="}],"Grants":["Ag=="],"Contacts":{}}""",
            Served.calendar(calendar, listOf(wrap(1), wrap(3), wrap(4, former = true), wrap(2), wrap(9, of = "d")), listOf(record(1)), listOf(record(2))),
        )
        assertTrue(Served.isWrapped(calendar, listOf(wrap(1))))
        val none = listOf(wrap(1, former = true), wrap(1, of = "d"))
        assertFalse(Served.isWrapped(calendar, none))
        same(
            """{"ID":"c","Chain":["AQ=="],"WrapRecord":"","WrappedSeed":"","Metadata":"AQ==","Older":[],"Grants":[],"Contacts":{}}""",
            Served.calendar(calendar, none, listOf(record(1)), emptyList()),
        )
    }

    @Test
    fun `an object goes with its worker keys, feed and zone`() {
        val obj = ServerObject("c", "n", "e", 1, "S", b(1), "u", "VEVENT", listOf(WorkerKey("w", 2, b(3))))
        same(
            """{"UID":"u","Component":"VEVENT","Skeleton":"S","Sealed":"AQ==","feed":true,"late":[3],"zone":"Europe/Berlin",
               "worker_keys":[{"id":"w","key_version":2,"wrapped":"Aw=="}]}""",
            Served.item(obj, late = listOf(3), subscribed = true, ZoneId.of("Europe/Berlin")),
        )
    }
}
