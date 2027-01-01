package org.kysecurity.calendar.core.remind

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** What rings, when, and what never does. */
class RemindersTest {
    private class Phone : ReminderPhone {
        override var allowed = true
        val rang = mutableListOf<String>()
        val onScreen = mutableSetOf<String>()
        var alarm: Pair<Long, Boolean>? = null

        /** Runs while Android shows one. */
        var onShow: () -> Unit = {}
        override fun shown() = onScreen.toSet()
        override fun show(slot: Slot, forMs: Long) {
            if (!allowed) return
            assertTrue(forMs >= 0)
            onShow()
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
        store.putServed(ServerObject(cal, name, etag, 1, JSONArray(occurrences.toList()).toString(), byteArrayOf(1), "u", component, late = emptyList()))
        store.markVerified(cal, name, etag)
    }

    private fun tickAt(ms: Long) {
        now = ms
        reminders.tick()
    }

    @BeforeEach
    fun signedIn() {
        store.putCalendars(listOf(calendar("cal"), calendar("theirs", role = "reader"), calendar("team", kind = "group")))
        reminders.signedInAs("aa", "mailto:me@example.com")
    }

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
        val tag = "day-${Instant.parse("2026-12-29T00:00:00Z").toEpochMilli()}"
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
        reminders.answer(true)
        assertEquals(setOf("mailto:me@example.com"), selves)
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
    fun `events that start together ring at each time that was chosen for one`() {
        val start = now + 2 * hour
        put("a", timed(start))
        put("b", timed(start))
        reminders.answer(true)
        reminders.setEvent(EventId("cal", "a"), 60)
        tickAt(start - 60 * minute)
        assertEquals(listOf("at-$start"), phone.rang)
        assertEquals(start - 10 * minute to true, phone.alarm)
        repeat(2) { tickAt(start - 10 * minute + it) }
        assertEquals(listOf("at-$start", "at-$start"), phone.rang)
    }

    @Test
    fun `an event that arrives late rings although another rang meanwhile`() {
        val start = now + hour
        put("a", timed(start + 5 * minute))
        reminders.answer(true)
        tickAt(start - 5 * minute)
        assertEquals(listOf("at-${start + 5 * minute}"), phone.rang)
        put("b", timed(start))
        repeat(2) { tickAt(start - 4 * minute + it) }
        assertEquals(listOf("at-${start + 5 * minute}", "at-$start"), phone.rang)
    }

    @Test
    fun `an event that arrives late rings although a choice changed meanwhile`() {
        val start = now + 5 * minute
        put("a", timed(start + minute))
        reminders.answer(true)
        put("b", timed(start))
        repeat(2) { tickAt(now + minute) }
        assertEquals(listOf("at-$start"), phone.rang)
    }

    @Test
    fun `one event's choice never passes over another's reminder`() {
        val start = now + 5 * minute
        val a = EventId("cal", "a")
        put("a", timed(start))
        reminders.answer(true)
        now += minute
        // Both are due. The second one came with a sync that hasn't looked at the reminders yet.
        for ((n, change) in listOf<() -> Unit>({ reminders.setEvent(a, null) }, { reminders.setEvent(a, 30) }, { reminders.followDefault(a) }).withIndex()) {
            val other = start + (n + 1) * minute
            put("b$n", timed(other))
            change()
            assertEquals("at-$other", phone.rang.last())
            assertEquals(n + 1, phone.rang.size)
        }
        // Also one that starts with it, before or after the change.
        put("same", timed(start))
        reminders.setEvent(a, 15)
        assertEquals("at-$start", phone.rang.last())
        repeat(2) { tickAt(now + minute) }
        assertEquals(4, phone.rang.size)
    }

    @Test
    fun `the choice for all passes over only the events that follow it`() {
        val start = now + 16 * minute
        put("own", timed(start))
        put("other", timed(start + minute))
        reminders.answer(true)
        reminders.setEvent(EventId("cal", "own"), 15)
        now += 2 * minute // its own reminder came due since
        reminders.setLead(30)
        assertEquals(listOf("at-$start"), phone.rang)
        repeat(2) { tickAt(now + minute) }
        assertEquals(listOf("at-$start"), phone.rang)
    }

    @Test
    fun `the first choice for one event turns the others on without ringing for what is due`() {
        put("a", timed(now + 5 * minute))
        put("b", timed(now + 6 * minute))
        reminders.setEvent(EventId("cal", "a"), 5)
        repeat(2) { tickAt(now + minute) }
        assertEquals(emptyList<String>(), phone.rang)
    }

    @Test
    fun `a reminder that Android didn't show rings once it is allowed, while it is of use`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        phone.allowed = false
        tickAt(start - 10 * minute)
        assertEquals(emptyMap<String, Long>(), saved.rang)
        phone.allowed = true
        repeat(2) { tickAt(now + minute) }
        assertEquals(listOf("at-$start"), phone.rang)

        put("b", timed(start + 5 * hour))
        phone.allowed = false
        tickAt(start + 5 * hour)
        phone.allowed = true
        tickAt(start + 5 * hour + ReminderPlan.LATE_MS + 1)
        assertEquals(listOf("at-$start"), phone.rang)
    }

    @Test
    fun `a changed choice is forgotten after a day and a clock set back doesn't silence it`() {
        val a = EventId("cal", "a")
        reminders.answer(true)
        reminders.setEvent(a, 5)
        assertEquals(mapOf(a to now), saved.passed)
        tickAt(now - 5 * hour)
        assertEquals(mapOf(a to now), saved.passed)
        tickAt(now + Reminders.REMEMBER_MS)
        assertEquals(emptyMap<EventId, Long>(), saved.passed)
    }

    @Test
    fun `what rang is forgotten after a day`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        tickAt(start - 10 * minute)
        assertEquals(mapOf("at-$start" to start - 10 * minute), saved.rang)
        tickAt(now + Reminders.REMEMBER_MS)
        assertEquals(emptyMap<String, Long>(), saved.rang)
    }

    @Test
    fun `an all-day event rings once when the person travels east`() {
        put("a", day("2026-12-29"))
        reminders.answer(true)
        tickAt(at("2026-12-29T09:30"))
        zone = ZoneId.of("Europe/Helsinki")
        reminders.tick()
        assertEquals(1, phone.rang.size)
        assertEquals(phone.rang.toSet(), phone.onScreen)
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
        store.putServed(ServerObject("cal", "f", "1", 1, JSONArray(listOf(timed(start))).toString(), byteArrayOf(1), "u", "VEVENT", late = emptyList()))
        reminders.tick()
        assertEquals(start - 10 * minute to true, phone.alarm)
    }

    @Test
    fun `one that can't be read is left out alone`() {
        val start = now + hour
        put("a", JSONObject().put("all_day", "x"))
        put("b", timed(start).put("cancelled", "no"))
        store.putServed(ServerObject("cal", "c", "1", 1, "no", byteArrayOf(1), "u", "VEVENT", late = emptyList()))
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
        reminders.signedInAs("aa", "mailto:x@example.com")
        assertEquals("mailto:me@example.com", saved.address)
    }

    @Test
    fun `each account has its own choices, and a new sign-in keeps them`() {
        reminders.setLead(30)
        reminders.signedInAs("aa", "mailto:new@example.com")
        assertEquals("mailto:new@example.com" to 30, saved.address to saved.lead)
        account = "bb"
        reminders.signedInAs("aa", "mailto:x@example.com")
        reminders.tick()
        assertEquals("mailto:new@example.com", saved.address)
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
    fun `it rings with a full disk`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        file().writeFails = true
        tickAt(start - 10 * minute)
        assertEquals(1, phone.rang.size)
        // A choice that wasn't saved doesn't count, and the person hears of it.
        reminders.setLead(null)
        assertEquals(Reminders.Problem.UNSAVED, reminders.problem.value)
        assertEquals(10, reminders.choices.value?.lead)
        file().writeFails = false
        reminders.setLead(null)
        assertNull(reminders.problem.value)
        assertNull(saved.lead)
    }

    @Test
    fun `choices that can't be read are kept and read again`() {
        val start = now + hour
        put("a", timed(start))
        reminders.answer(true)
        reminders.setLead(30)
        tickAt(start - 30 * minute)
        val before = file().bytes
        for (damaged in listOf(false, true)) {
            if (damaged) file().bytes = "no".toByteArray() else file().readFails = true
            val there = file().bytes
            reminders.tick()
            reminders.answer(false)
            reminders.setLead(5)
            reminders.signedInAs("aa", "mailto:new@example.com")
            assertTrue(there === file().bytes, "it was replaced")
            assertNull(reminders.choices.value)
            assertEquals(Reminders.Problem.UNREADABLE, reminders.problem.value)
            assertEquals(setOf("at-$start"), phone.onScreen)
            assertEquals(now + Reminders.RETRY_MS to false, phone.alarm)
            file().readFails = false
            file().bytes = before
            reminders.tick()
            assertNull(reminders.problem.value)
            assertEquals("mailto:new@example.com" to 30, saved.address to saved.lead)
        }
        assertEquals(1, phone.rang.size)
    }

    @Test
    fun `nothing rings while the account's address isn't known`() {
        val start = now + hour
        put("a", timed(start))
        file().bytes = ReminderChoices(answered = true).encode()
        reminders().tick()
        assertNull(phone.alarm)
        assertEquals(emptySet<String>(), selves)
        // One that couldn't be saved counts from now on, and is saved later.
        file().writeFails = true
        reminders.signedInAs("aa", "mailto:me@example.com")
        assertEquals(start - 10 * minute to true, phone.alarm)
        assertNull(saved.address)
        file().writeFails = false
        reminders.tick()
        assertEquals("mailto:me@example.com", saved.address)
        assertEquals(setOf("mailto:me@example.com"), selves)
    }

    @Test
    fun `a write that outlasts the end of the sign-in leaves nothing on the phone`() {
        val start = now + hour
        put("a", timed(start))
        val steps = listOf<() -> Unit>({ tickAt(start - 10 * minute) }, { reminders.setLead(30) }, { reminders.answer(false) })
        for (step in steps) {
            now = start - hour
            reminders.signedInAs("aa", "mailto:me@example.com")
            reminders.answer(true)
            phone.rang.clear()
            file().onWrite = {
                file().onWrite = {}
                generation.raise()
                account = null
                reminders.clear()
            }
            step()
            assertEquals(emptyList<String>(), phone.rang)
            assertEquals(emptySet<String>(), phone.onScreen)
            assertNull(phone.alarm)
            assertNull(reminders.choices.value)
            assertNull(reminders.problem.value)
            account = "aa"
            file().delete()
        }
    }

    @Test
    fun `an end of the sign-in while a reminder is being shown takes it away again`() {
        val start = now + hour
        put("a", timed(start))
        put("b", timed(start + minute))
        reminders.answer(true)
        phone.onShow = {
            phone.onShow = {}
            generation.raise()
            account = null
            reminders.clear()
        }
        tickAt(start - 9 * minute)
        assertEquals(emptySet<String>(), phone.onScreen)
        assertNull(phone.alarm)
        assertNull(reminders.choices.value)
    }

    @Test
    fun `an alarm is set before the look at the calendar begins`() {
        put("a", timed(now + 5 * hour))
        reminders.answer(true)
        val during = mutableListOf<Pair<Long, Boolean>?>()
        whileExpanding = { during += phone.alarm }
        reminders.tick()
        assertEquals(listOf<Pair<Long, Boolean>?>(now + Reminders.RETRY_MS to false), during)
        assertEquals(now + 5 * hour - 10 * minute to true, phone.alarm)
    }
}
