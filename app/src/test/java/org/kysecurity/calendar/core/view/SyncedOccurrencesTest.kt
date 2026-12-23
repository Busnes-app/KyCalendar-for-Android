package org.kysecurity.calendar.core.view

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.sync.MemoryStore
import org.kysecurity.calendar.core.sync.ServerObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class SyncedOccurrencesTest {
    private val zone = ZoneId.of("Europe/London")
    private val day = LocalDate.of(2026, 12, 21)
    private val store = MemoryStore()
    private val asked = mutableListOf<Triple<String, Instant, Instant>>()

    /** Each skeleton is the JSON the fake core returns for it. */
    private val expander = SkeletonExpander { skeleton, from, to, _ ->
        val s = String(skeleton)
        asked += Triple(s, from, to)
        if (s == "THROW") throw IllegalStateException("core refused") else s
    }

    private fun put(name: String, skeleton: String, verified: Boolean = true) {
        val o = ServerObject("cal_w", name, "e-$name", 1, skeleton, byteArrayOf(1), "u-$name", "VEVENT")
        store.putServed(o)
        if (verified) store.markVerified("cal_w", name, o.etag)
    }

    private val timed = """[{"uid":"u1","recurrence_id":"20261221T090000Z","start_ms":${Instant.parse("2026-12-21T09:00:00Z").toEpochMilli()},"end_ms":${Instant.parse("2026-12-21T09:30:00Z").toEpochMilli()},"all_day":false}]"""
    private val allDay = """[{"uid":"u2","all_day":true,"first_date":"2026-12-25","end_date":"2026-12-27"}]"""

    @Test
    fun verifiedObjectsExpandOverTheWindowWithAPlaceholderTitle() {
        put("a.ics", timed)
        put("b.ics", allDay)
        put("unverified.ics", timed.replace("u1", "u9"), verified = false)
        val got = SyncedOccurrences(store, expander).occurrences(listOf(CalendarRef("cal_w", "Work")), day, 7, zone, "Event")
        assertEquals(listOf("cal_w/a.ics/u1/20261221T090000Z", "cal_w/b.ics/u2/"), got.map { it.key }.sorted())
        assertTrue(got.all { it.title == "Event" && it.calendar == "Work" })
        assertEquals(Occurrence.AllDay(LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 27)), got.single { it.allDay }.time)
        assertEquals(2, asked.size, "an unverified row reached the core")
        assertTrue(asked.all { it.second == day.atStartOfDay(zone).toInstant() && it.third == day.plusDays(7).atStartOfDay(zone).toInstant() })
    }

    @Test
    fun oneBadObjectNeverHidesTheRest() {
        put("good.ics", timed)
        put("refused.ics", "THROW")
        put("malformed.ics", """[{"uid":"x","all_day":false,"start_ms":"soon","end_ms":1}]""")
        put("backwards.ics", """[{"uid":"y","all_day":false,"start_ms":2000,"end_ms":1000}]""")
        val got = SyncedOccurrences(store, expander).occurrences(listOf(CalendarRef("cal_w", "Work")), day, 7, zone, "Event")
        assertEquals(listOf("cal_w/good.ics/u1/20261221T090000Z"), got.map { it.key })
    }

    @Test
    fun theCoresJsonIsReadStrictly() {
        for (bad in listOf(
            """[{"uid":"","all_day":false,"start_ms":1,"end_ms":2}]""",
            """[{"uid":"u","all_day":"no","start_ms":1,"end_ms":2}]""",
            """[{"uid":"u","all_day":false,"start_ms":1.5,"end_ms":2}]""",
            """[{"uid":"u","all_day":true,"first_date":"2026-12-25"}]""",
            """[{"uid":"u","all_day":true,"first_date":"2026-12-25","end_date":"2026-12-25"}]""",
            """{"uid":"u"}""",
        )) {
            assertThrows(Exception::class.java, { OccurrenceJson.parse(bad, "p", "t", "c") }, bad)
        }
    }
}
