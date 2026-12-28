package org.kysecurity.calendar.core.remind

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.MemoryFile
import org.kysecurity.calendar.core.sync.MemoryStore
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.calendar
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.SkeletonExpander
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** What rings, when, and what never does. */
class RemindersTest {
    private class Phone : ReminderPhone {
        val rang = mutableListOf<String>()
        val onScreen = mutableSetOf<String>()
        var alarm: Pair<Long, Boolean>? = null
        override fun shown() = onScreen.toSet()
        override fun show(slot: Slot, forMs: Long) {
            assertTrue(forMs >= 0)
            rang += slot.tag
            onScreen += slot.tag
        }
        override fun cancel(tag: String) {
            onScreen -= tag
        }
        override fun wakeAt(atMs: Long, exact: Boolean) {
            alarm = atMs to exact
        }
        override fun clear() {
            onScreen.clear()
            alarm = null
        }
    }

    private val minute = 60_000L
    private val hour = 60 * minute
    private var zone: ZoneId = ZoneId.of("Europe/Berlin")
    private fun at(text: String) = ZonedDateTime.of(java.time.LocalDateTime.parse(text), zone).toInstant().toEpochMilli()
    private var now = at("2026-12-28T10:00")

    private val phone = Phone()
    private val store = MemoryStore()
    private val files = mutableMapOf<String, MemoryFile>()
    private val generation = Generation(waitMs = 300)
    private var account: String? = "aa"
    private var opens = true
    private var whileExpanding: () -> Unit = {}
    private val selves = mutableSetOf<String>()

    /** As the core does: only what touches the range. A skeleton here is the list of its occurrences. */
    private val expander = SkeletonExpander { skeleton, from, to, _, self ->
        whileExpanding()
        selves += self
        val all = JSONArray(String(skeleton))
        JSONArray((0 until all.length()).map(all::getJSONObject).filter {
            it.optBoolean("all_day") || it.getLong("end_ms") >= from.toEpochMilli() && it.getLong("start_ms") < to.toEpochMilli()
        }).toString()
    }

    private fun file(id: String = "aa") = files.getOrPut(id) { MemoryFile() }
    private fun reminders() = Reminders({ account }, generation, ::file, { store.takeIf { opens } }, expander, phone, { now }, { zone })
    private val reminders = reminders()
    private val saved get() = ReminderChoices.decode(file().bytes!!)

    private fun timed(start: Long) = JSONObject().put("uid", "u").put("all_day", false).put("start_ms", start).put("end_ms", start + hour)
    private fun day(date: String) = JSONObject().put("uid", "u").put("all_day", true)
        .put("first_date", date).put("end_date", LocalDate.parse(date).plusDays(1).toString())

    private fun put(name: String, vararg occurrences: JSONObject, cal: String = "cal", component: String = "VEVENT", etag: String = "1") {
        store.putServed(ServerObject(cal, name, etag, 1, JSONArray(occurrences.toList()).toString(), byteArrayOf(1), "u", component))
        store.markVerified(cal, name, etag)
    }

    private fun tickAt(ms: Long) {
        now = ms
        reminders.tick()
    }

    @BeforeEach
    fun calendars() = store.putCalendars(listOf(calendar("cal"), calendar("theirs", role = "reader"), calendar("team", kind = "group")))

    @Test
    fun `an event rings once, 10 minutes before`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        assertEquals(start - 10 * minute to true, phone.alarm)
        assertEquals(emptyList<String>(), phone.rang)
        tickAt(start - 10 * minute)
        assertEquals(listOf("at-$start"), phone.rang)
        repeat(3) { tickAt(now + minute) }
        reminders().tick() // the app was started again
        assertEquals(listOf("at-$start"), phone.rang)
        assertEquals(setOf("at-$start"), phone.onScreen)
        tickAt(start + ReminderPlan.LATE_MS + 1)
        assertEquals(emptySet<String>(), phone.onScreen)
        assertEquals(now + Reminders.LOOK_AGAIN_MS to false, phone.alarm)
    }

    @Test
    fun `nothing rings before the person agreed or after not now`() {
        put("a", timed(now + 5 * minute))
        reminders.tick()
        assertEquals(false, reminders.choices.value?.answered)
        assertNull(phone.alarm)
        reminders.answer(false)
        tickAt(now + minute)
        assertEquals(emptyList<String>(), phone.rang)
        assertNull(phone.alarm)
        assertEquals(true, reminders.choices.value?.answered)
        assertNull(reminders.choices.value?.lead)
    }

    @Test
    fun `an event has its own time, or none`() {
        val start = now + 3 * hour
        for (name in listOf("early", "off", "late")) put(name, timed(start + name.length * minute))
        reminders.answer(true)
        reminders.setEvent(EventId("cal", "early"), 60)
        reminders.setEvent(EventId("cal", "off"), null)
        reminders.setEvent(EventId("cal", "late"), 0)
        assertEquals(start + 5 * minute - hour to true, phone.alarm)
        tickAt(start + 5 * minute - hour)
        assertEquals(listOf("at-${start + 5 * minute}"), phone.rang)
        tickAt(start + 4 * minute)
        assertEquals(listOf("at-${start + 5 * minute}", "at-${start + 4 * minute}"), phone.rang)
        reminders.followDefault(EventId("cal", "off"))
        assertEquals(setOf("early", "late"), saved.events.keys.map { it.name }.toSet())
    }

    @Test
    fun `one event may ring while all others are off`() {
        put("a", timed(now + hour))
        put("b", timed(now + 2 * hour))
        reminders.answer(false)
        reminders.setEvent(EventId("cal", "b"), 30)
        assertEquals(now + 90 * minute to true, phone.alarm)
    }

    @Test
    fun `an all-day event rings at 9 until noon`() {
        put("a", day("2026-12-29"))
        reminders.answer(true)
        assertEquals(at("2026-12-29T09:00") to true, phone.alarm)
        tickAt(at("2026-12-29T11:59")) // the phone was off
        val tag = "day-${at("2026-12-29T00:00")}"
        assertEquals(listOf(tag), phone.rang)
        tickAt(at("2026-12-29T12:01"))
        assertEquals(emptySet<String>(), phone.onScreen)

        put("b", day("2026-12-30"))
        tickAt(at("2026-12-30T12:01"))
        assertEquals(listOf(tag), phone.rang, "it rang after noon")
    }

    @Test
    fun `an event just after midnight rings on the day before`() {
        put("a", timed(at("2026-12-29T00:05")))
        reminders.answer(true)
        assertEquals(at("2026-12-28T23:55") to true, phone.alarm)
    }

    @Test
    fun `another time zone moves the all-day reminder and rings no timed one again`() {
        val start = now + 5 * minute
        put("a", timed(start))
        put("b", day("2026-12-29"))
        reminders.answer(true)
        tickAt(now + 1)
        reminders.setLead(5)
        tickAt(start - 5 * minute + 2)
        val before = phone.rang.toList()
        zone = ZoneId.of("America/New_York")
        reminders.tick()
        assertEquals(before, phone.rang)
        assertEquals(at("2026-12-29T09:00") to true, phone.alarm)
    }

    @Test
    fun `each time of a repeating event rings and a cancelled or declined one doesn't`() {
        val first = now + hour
        put(
            "a", timed(first), timed(first + 24 * hour), timed(first + 25 * hour).put("cancelled", true),
            timed(first + 26 * hour).put("declined", true),
        )
        reminders.signedInAs("aa", "me@example.com")
        reminders.answer(true)
        assertEquals(setOf("me@example.com"), selves)
        tickAt(first - 10 * minute)
        assertEquals(first + 24 * hour - 10 * minute to true, phone.alarm)
        tickAt(first + 24 * hour - 10 * minute)
        for (h in 25..26) tickAt(first + h * hour)
        assertEquals(listOf("at-$first", "at-${first + 24 * hour}"), phone.rang)
    }

    @Test
    fun `events that start together ring as one`() {
        val start = now + hour
        put("a", timed(start))
        put("b", timed(start))
        reminders.answer(true)
        tickAt(start - 10 * minute)
        assertEquals(listOf("at-$start"), phone.rang)
    }

    @Test
    fun `only events of the account's own calendars ring`() {
        val start = now + hour
        put("a", timed(start), cal = "theirs")
        put("b", timed(start), cal = "team")
        put("c", timed(start), component = "VTODO")
        put("d", timed(start), cal = "unlisted")
        put("e", timed(start))
        store.quarantined += Triple("cal", "e", "1")
        reminders.answer(true)
        assertEquals(false, phone.alarm?.second)
        // One not checked yet does: the phone may be locked.
        store.putServed(ServerObject("cal", "f", "1", 1, JSONArray(listOf(timed(start))).toString(), byteArrayOf(1), "u", "VEVENT"))
        reminders.tick()
        assertEquals(start - 10 * minute to true, phone.alarm)
    }

    @Test
    fun `one that can't be read is left out alone`() {
        val start = now + hour
        put("a", JSONObject().put("all_day", "x"))
        put("b", timed(start).put("cancelled", "no"))
        store.putServed(ServerObject("cal", "c", "1", 1, "no", byteArrayOf(1), "u", "VEVENT"))
        put("d", timed(start))
        reminders.answer(true)
        assertEquals(start - 10 * minute to true, phone.alarm)
    }

    @Test
    fun `a moved or deleted event leaves the screen`() {
        val start = now + hour
        put("a", timed(start))
        put("b", timed(start + minute))
        reminders.answer(true)
        tickAt(start - 9 * minute)
        assertEquals(setOf("at-$start", "at-${start + minute}"), phone.onScreen)
        put("a", timed(start + 5 * hour), etag = "2")
        store.delete("cal", "b")
        reminders.tick()
        assertEquals(emptySet<String>(), phone.onScreen)
        assertEquals(start + 5 * hour - 10 * minute to true, phone.alarm)
    }

    @Test
    fun `what is already due when a choice changes doesn't ring for it`() {
        put("a", timed(now + 20 * minute))
        reminders.answer(true)
        reminders.setLead(30)
        assertEquals(emptyList<String>(), phone.rang)
    }

    @Test
    fun `a clock set back rings again and a small correction doesn't`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        tickAt(start - 10 * minute)
        tickAt(now - 30_000)
        tickAt(start - 10 * minute)
        assertEquals(1, phone.rang.size)
        tickAt(now - 5 * hour)
        tickAt(start - 10 * minute)
        assertEquals(2, phone.rang.size)
    }

    @Test
    fun `a store that doesn't open is tried again soon`() {
        put("a", timed(now + hour))
        reminders.answer(true)
        opens = false
        reminders.tick()
        assertEquals(now + Reminders.RETRY_MS to false, phone.alarm)
        opens = true
        reminders.tick()
        assertEquals(now + 50 * minute to true, phone.alarm)
    }

    @Test
    fun `nothing shows or is written once the sign-in ended meanwhile`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        whileExpanding = {
            whileExpanding = {}
            generation.raise()
            account = null
            file().delete()
            reminders.clear()
        }
        tickAt(start - 10 * minute)
        assertEquals(emptyList<String>(), phone.rang)
        assertNull(phone.alarm)
        assertNull(file().bytes)
        assertNull(reminders.choices.value)
    }

    @Test
    fun `with nobody signed in nothing stays`() {
        put("a", timed(now + hour))
        reminders.answer(true)
        tickAt(now + 50 * minute)
        account = null
        reminders.tick()
        assertEquals(emptySet<String>(), phone.onScreen)
        assertNull(phone.alarm)
        assertNull(reminders.choices.value)
        reminders.answer(true)
        reminders.signedInAs("aa", "x@example.com")
        assertNull(saved.address)
    }

    @Test
    fun `each account has its own choices, and a new sign-in keeps them`() {
        reminders.signedInAs("aa", "me@example.com")
        reminders.setLead(30)
        reminders.signedInAs("aa", "new@example.com")
        assertEquals("new@example.com" to 30, saved.address to saved.lead)
        account = "bb"
        reminders.signedInAs("aa", "x@example.com")
        reminders.tick()
        assertEquals("new@example.com", saved.address)
        assertEquals(ReminderChoices(), reminders.choices.value)
    }

    @Test
    fun `the choice of a deleted event goes and one that may come back stays`() {
        for (name in listOf("a", "b")) put(name, timed(now + 100 * hour))
        put("t", timed(now + hour), cal = "theirs")
        reminders.answer(true)
        for (name in listOf("a", "b")) reminders.setEvent(EventId("cal", name), 5)
        reminders.setEvent(EventId("unlisted", "x"), 5)
        store.delete("cal", "a")
        store.restoring += "cal"
        reminders.tick()
        assertEquals(3, saved.events.size)
        store.restoring -= "cal"
        reminders.tick()
        assertEquals(setOf(EventId("cal", "b"), EventId("unlisted", "x")), saved.events.keys)
    }

    @Test
    fun `it rings with a full disk, and an unreadable file asks the person again`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        file().writeFails = true
        tickAt(start - 10 * minute)
        assertEquals(1, phone.rang.size)
        file().writeFails = false
        file().bytes = "no".toByteArray()
        reminders.tick()
        assertEquals(false, reminders.choices.value?.answered)
        assertFalse(phone.onScreen.any())
    }
}
