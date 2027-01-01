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
    private val opened = mutableListOf<String>()
    private var view: (ServerObject) -> EventView? = { event(it.name) }

    private fun event(title: String, rest: String = "") = EventView.parse("""{"title":"$title","notes":"n","location":"l","alone":false$rest}""")

    private fun occurrences() = SyncedOccurrences(store, expander).occurrences(listOf(CalendarRef("cal_w", "Work")), day, 7, zone, "No title") {
        opened += it.name
        view(it)
    }

    /** Each skeleton is the JSON the fake core returns for it. */
    private val expander = SkeletonExpander { skeleton, from, to, _, _ ->
        val s = String(skeleton)
        asked += Triple(s, from, to)
        if (s == "THROW") throw IllegalStateException("core refused") else s
    }

    private fun put(name: String, skeleton: String, verified: Boolean = true, component: String = "VEVENT") {
        val o = ServerObject("cal_w", name, "e-$name", 1, skeleton, byteArrayOf(1), "u-$name", component, late = emptyList())
        store.putServed(o)
        if (verified) store.markVerified("cal_w", name, o.etag)
    }

    private val timed = """[{"uid":"u1","recurrence_id":"20261221T090000Z","start_ms":${Instant.parse("2026-12-21T09:00:00Z").toEpochMilli()},"end_ms":${Instant.parse("2026-12-21T09:30:00Z").toEpochMilli()},"all_day":false}]"""
    private val allDay = """[{"uid":"u2","all_day":true,"first_date":"2026-12-25","end_date":"2026-12-27"}]"""

    @Test
    fun openedObjectsExpandOverTheWindowWithTheirText() {
        put("a.ics", timed)
        put("b.ics", allDay, verified = false)
        val got = occurrences()
        assertEquals(listOf("cal_w/a.ics/u1/20261221T090000Z", "cal_w/b.ics/u2/"), got.map { it.key }.sorted())
        assertEquals(setOf("20261221T090000Z", ""), got.map { it.recurrenceId }.toSet())
        assertEquals(listOf("a.ics", "b.ics"), got.map { it.title }.sorted())
        assertTrue(got.all { it.calendar == "Work" && it.details == EventDetails("l", "n") })
        assertEquals(Occurrence.AllDay(LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 27)), got.single { it.allDay }.time)
        assertTrue(asked.all { it.second == day.atStartOfDay(zone).toInstant() && it.third == day.plusDays(7).atStartOfDay(zone).toInstant() })
    }

    @Test
    fun oneBadObjectNeverHidesTheRest() {
        put("good.ics", timed)
        put("refused.ics", "THROW")
        put("malformed.ics", """[{"uid":"x","all_day":false,"start_ms":"soon","end_ms":1}]""")
        put("backwards.ics", """[{"uid":"y","all_day":false,"start_ms":2000,"end_ms":1000}]""")
        put("closed.ics", timed.replace("u1", "u3"))
        put("throws.ics", timed.replace("u1", "u4"))
        view = { if (it.name == "closed.ics") null else if (it.name == "throws.ics") error("no") else event("t") }
        assertEquals(listOf("cal_w/good.ics/u1/20261221T090000Z"), occurrences().map { it.key })
    }

    @Test
    fun onlyEventsInTheWindowAreOpened() {
        put("empty.ics", "[]")
        put("task.ics", timed, component = "VTODO")
        put("bad.ics", timed, verified = false)
        store.quarantine(store.unverified().single { it.name == "bad.ics" })
        put("good.ics", timed)
        assertEquals(1, occurrences().size)
        assertEquals(listOf("good.ics"), opened)
    }

    @Test
    fun aChangedOccurrenceHasItsOwnTextAndOneWithNoneIsLeftOut() {
        put("a.ics", timed)
        view = { event("", ""","overrides":{"20261221T090000Z":{"title":"Moved","notes":"","location":"","cancelled":true}}""") }
        val got = occurrences().single()
        assertEquals("Moved" to EventDetails(cancelled = true), got.title to got.details)
        view = { event(" ") }
        assertEquals("No title", occurrences().single().title)
        view = { EventView.parse("""{"title":"s","notes":"","location":"","alone":true}""") }
        assertTrue(occurrences().isEmpty())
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
            assertThrows(Exception::class.java, { OccurrenceJson.parse(bad, EventId("c", "o"), "c") { "t" to null } }, bad)
        }
    }
}
