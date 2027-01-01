package org.kysecurity.calendar.core.open

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.open.CalendarOpener.State
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.HostedSession
import org.kysecurity.calendar.core.session.SignedIn
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.LocalStore
import org.kysecurity.calendar.core.sync.MemoryStore
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.edit.Edit
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EditScope
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.WorkerKey
import org.kysecurity.calendar.core.sync.calendar
import org.kysecurity.calendar.core.sync.records
import java.time.ZoneId

class CalendarOpenerTest {
    private val core = FakeCore()
    private val phone = FakePhone()
    private val accounts = MemoryAccounts()
    private val generation = Generation()
    private val rows = MemoryStore()
    private var store: LocalStore? = rows
    private val session = HostedSession("https://c", "t1", "acc-1", "org", "user")
    private var shown: SignedIn? = SignedIn(session, "s1")
    private val files = accounts.of(session.storeId)
    private val zone = ZoneId.of("Europe/London")

    private val opener = CalendarOpener(core, phone, accounts::of, { shown }, generation, Any()) { store }

    private val state get() = opener.state.value
    private val open get() = state as State.Open
    private fun floor() = String(files.floor())

    private fun CalendarOpener.open() {
        want()
        refresh()
    }
    private fun sync(complete: Boolean = true) = opener.readingKeys()(complete)
    private fun row(name: String, calendar: String = "cal") = ServerObject(calendar, name, "e", 1, "{}", byteArrayOf(1), "u-$name", "VEVENT", late = emptyList())

    /** Calendars with their keys, as a sync leaves them. */
    private fun serve(calendars: List<ServerCalendar>) {
        rows.putCalendars(calendars)
        rows.putWraps(calendars.map { CalendarWrap(it.id, 1, byteArrayOf(4), byteArrayOf(5), false) })
    }

    @BeforeEach
    fun signedIn() {
        files.raise("state 1".toByteArray(), ByteArray(0))
        files.store("s1", "12345 67890", "keys of [cal]".toByteArray())
        serve(listOf(calendar("cal")))
    }

    @Test
    fun `calendars open with their names, and the keys are zeroed`() {
        core.names["cal"] = " "
        serve(listOf(calendar("cal"), calendar("two"), calendar("old", archived = true)))
        assertEquals(State.Closed, state)
        opener.open()
        assertEquals("12345 67890", open.safetyNumber)
        assertEquals(listOf("cal" to null, "two" to "Calendar two"), open.calendars.map { it.id to it.name })
        assertEquals("Title u-a", open.read(row("a"), zone)!!.at("")!!.first)
        assertTrue(core.secrets.isNotEmpty() && core.secrets.all { s -> s.all { it == 0.toByte() } })
    }

    @Test
    fun `a wrap the server no longer lists isn't shown to the core as served`() {
        opener.open()
        assertEquals("BA==", core.asked.last().getString("WrapRecord"))
        rows.putWraps(emptyList())
        sync()
        assertEquals("", core.asked.last().getString("WrapRecord"))
        assertNull(open.calendars.single().refusal)
    }

    @Test
    fun `closing lets go of everything`() {
        opener.open()
        val was = open
        assertNotNull(was.read(row("a"), zone))
        opener.close()
        assertEquals(State.Closed, state)
        assertEquals(0, core.openHandles)
        assertNull(was.read(row("a"), zone))
        // A sync in the background opens nothing.
        sync()
        assertEquals(State.Closed, state)
        assertEquals(1, core.keptOpened)
    }

    @Test
    fun `without a sign-in, a screen lock or an unlocked phone nothing opens`() {
        phone.locked = true
        opener.open()
        assertEquals(State.PhoneLocked, state)
        phone.secure = false
        opener.open()
        assertEquals(State.NoScreenLock, state)
        shown = null
        opener.open()
        assertEquals(State.Closed, state)
        assertEquals(0, core.keptOpened)
        assertNotNull(files.open("s1"))
    }

    @Test
    fun `a lock removed while calendars are open closes them at the next look`() {
        opener.open()
        phone.secure = false
        sync()
        assertEquals(State.NoScreenLock, state)
        assertEquals(0, core.openHandles)
    }

    @Test
    fun `keys of another sign-in or none ask for a new one`() {
        shown = SignedIn(session, "s2")
        opener.open()
        assertEquals(State.SignInAgain, state)
        files.deleteKeys()
        opener.open()
        assertEquals(State.SignInAgain, state)
        assertEquals("state 1", floor())
    }

    @Test
    fun `what one sign-in opened never stays for the next`() {
        opener.open()
        shown = SignedIn(session, "s2")
        opener.refresh()
        assertEquals(State.SignInAgain, state)
        assertEquals(0, core.openHandles)
    }

    @Test
    fun `one failure of the Keystore passes`() {
        accounts.keys.openFailures = 1
        opener.open()
        assertTrue(state is State.Open)
    }

    @Test
    fun `an unreadable floor is never replaced`() {
        val file = accounts.floorFile(session.storeId)
        file.bytes = byteArrayOf(9)
        opener.open()
        assertEquals(State.AccountChanged, state)
        assertEquals(listOf<Byte>(9), file.bytes!!.toList())
        file.bytes = null
        opener.open()
        assertEquals(State.AccountChanged, state)
        assertNull(file.bytes)
        assertEquals(0, core.keptOpened)
    }

    @Test
    fun `an older account waits for a complete sync and then stays closed`() {
        files.raise("state 5".toByteArray(), files.floor())
        opener.open()
        assertEquals(State.WaitingForSync, state)
        sync(complete = false)
        assertEquals(State.WaitingForSync, state)
        sync()
        assertEquals(State.AccountChanged, state)
        assertEquals("state 5", floor())
        assertNotNull(files.open("s1"))
        core.state = 5
        rows.appendChain(ChainKind.DEVICE, null, records(1L..1L))
        sync()
        assertTrue(state is State.Open)
    }

    @Test
    fun `keys read for a sign-in that was replaced don't count for the next`() {
        files.raise("state 5".toByteArray(), files.floor())
        val read = opener.readingKeys()
        files.store("s2", "1", "keys of [cal]".toByteArray())
        shown = SignedIn(session, "s2")
        opener.open()
        read(true)
        assertEquals(State.WaitingForSync, state)
    }

    @Test
    fun `the floor is raised before anything is shown`() {
        core.state = 3
        accounts.floorFile(session.storeId).beforeWrite = { assertEquals(State.Opening, state) }
        opener.open()
        assertTrue(state is State.Open)
        assertEquals("state 3", floor())
    }

    @Test
    fun `nothing is shown when the floor can't be raised`() {
        core.state = 3
        accounts.floorFile(session.storeId).beforeWrite = { error("full") }
        opener.open()
        assertEquals(State.Failed, state)
        assertEquals(0, core.openHandles)
        assertEquals("state 1", floor())
        accounts.floorFile(session.storeId).beforeWrite = {}
        opener.open()
        assertTrue(state is State.Open)
    }

    @Test
    fun `an ending during the opening shows nothing and writes no floor`() {
        core.state = 3
        core.during = { generation.raise() }
        opener.open()
        assertEquals(State.Closed, state)
        assertEquals(0, core.openHandles)
        assertEquals("state 1", floor())
    }

    @Test
    fun `a screen that goes away during the opening isn't waited for`() {
        core.during = { opener.close() }
        opener.open()
        assertEquals(State.Closed, state)
        assertEquals(0, core.openHandles)
        core.during = {}
        opener.open()
        assertEquals(1, core.openHandles)
    }

    @Test
    fun `calendars that can't open say why, and only what a sync can change waits`() {
        serve(listOf(calendar("cal"), calendar("team", kind = "group"), calendar("new"), calendar("behind")))
        core.refused["new"] = Refusal.NEW_KEY
        core.refused["behind"] = Refusal.OLDER
        opener.open()
        fun got() = open.calendars.associate { it.id to (it.refusal to it.waiting) }
        assertEquals(mapOf("cal" to (null to false), "team" to (Refusal.SHARED to false), "new" to (Refusal.NEW_KEY to false), "behind" to (Refusal.OLDER to true)), got())
        assertNull(open.read(row("a", "behind"), zone))
        assertNull(open.read(row("a", "elsewhere"), zone))
        sync()
        assertEquals(Refusal.OLDER to false, got()["behind"])
        // A shared calendar never reaches the core.
        assertTrue(core.served.none { it.toString().contains("team") })
    }

    @Test
    fun `the same keys stay open, changed ones open again`() {
        opener.open()
        val first = open
        sync()
        assertNotSame(first, open)
        assertEquals(1, core.keptOpened)
        assertNotNull(first.read(row("a"), zone))
        rows.appendChain(ChainKind.CALENDAR, "cal", records(1L..1L))
        sync()
        assertEquals(2, core.keptOpened)
        assertEquals(1, core.openHandles)
        assertNull(first.read(row("b"), zone))
        assertNotNull(open.read(row("b"), zone))
    }

    @Test
    fun `what was read stays in sight only while its keys were never closed`() {
        opener.open()
        val first = open
        opener.refresh()
        val second = open
        assertTrue(second.continues(first))
        opener.close()
        opener.open()
        assertFalse(open.continues(second))
    }

    @Test
    fun `an event that doesn't open is hidden until it changes`() {
        var asked = 0
        core.openObject = { asked++; if (it.getString("UID") == "u-bad") throw CoreRefused(Refusal.FAILED) else """{"title":"t","notes":"","location":"","alone":false}""" }
        opener.open()
        repeat(2) { assertNull(open.read(row("bad"), zone)) }
        repeat(2) { assertNotNull(open.read(row("good"), zone)) }
        assertEquals(2, asked)
        assertNull(open.read(row("bad").copy(sealed = byteArrayOf(2)), zone))
        open.read(row("good"), ZoneId.of("Asia/Tokyo"))
        assertEquals(4, asked)
    }

    @Test
    fun `an event served differently is checked again, whatever its version says`() {
        val first = row("a")
        val key = WorkerKey("w", 1, byteArrayOf(3))
        var asked = 0
        core.openObject = {
            asked++
            if (it.getString("Skeleton") != first.skeleton) throw CoreRefused(Refusal.FAILED)
            """{"title":"t","notes":"","location":"","alone":false}"""
        }
        opener.open()
        assertNotNull(open.read(first, zone))
        assertNull(open.read(first.copy(skeleton = """{"moved":true}"""), zone))
        val others = listOf(first.copy(sealed = byteArrayOf(2)), first.copy(uid = "u-b"), first.copy(component = "VTODO"), first.copy(workerKeys = listOf(key)))
        others.forEach { open.read(it, zone) }
        assertEquals(2 + others.size, asked)
        assertNotNull(open.read(first.copy(sealed = first.sealed.copyOf()), zone))
        assertEquals(2 + others.size, asked)
    }

    @Test
    fun `a calendar without a key waits for one`() {
        rows.putCalendars(listOf(calendar("cal"), calendar("late")))
        opener.open()
        assertEquals(Refusal.FAILED to true, open.calendars.last().let { it.refusal to it.waiting })
        serve(listOf(calendar("cal"), calendar("late")))
        sync()
        assertNull(open.calendars.last().refusal)
    }

    @Test
    fun `no store yet is no reason to complain`() {
        store = null
        opener.open()
        assertEquals(State.WaitingForSync, state)
        store = rows
        sync()
        assertTrue(state is State.Open)
    }

    private fun seal(edit: Edit, current: ServerObject? = null, name: String = "u1.ics", component: String = "VEVENT", calendar: String = "cal") =
        open.seal(edit, calendar, component, name, current, zone, 7)?.let { String(it.sealed) }

    @Test
    fun `an edit is sealed by the calendar it is for, and never over what wasn't checked`() {
        opener.open()
        assertEquals("""new VTODO u1 {"title":"t"}""", seal(Edit.Write("""{"title":"t"}"""), component = "VTODO"))
        val late = row("a").copy(late = listOf(2))
        assertEquals(
            """edit VEVENT [2] {"scope":"${EditScope.THIS.wire}","recurrence_id":"r","fields":{"title":"t"}}""",
            seal(Edit.Write("""{"title":"t"}""", EditScope.THIS, "r"), late),
        )
        assertEquals("""edit VTODO [] {"title":"t"}""", seal(Edit.Write("""{"title":"t"}"""), row("a").copy(component = "VTODO")))
        assertEquals("without r", seal(Edit.DropOccurrence("r"), late))
        assertEquals(null, seal(Edit.DropOccurrence("last"), late))
        core.sealed.clear()
        for (refused in listOf<() -> Any?>(
            { seal(Edit.Write("{}"), row("a").copy(late = null)) },
            { seal(Edit.Write("{}"), name = "a") },
            { seal(Edit.Delete) },
            { seal(Edit.Write("{}"), calendar = "other") },
        )) assertTrue(runCatching { refused() }.isFailure)
        assertEquals(null, open.entry(row("a").copy(late = null), zone))
        assertEquals(null, open.read(row("a").copy(late = null), zone))
        val before = open
        opener.close()
        assertTrue(runCatching { before.seal(Edit.Write("{}"), "cal", "VEVENT", "u1.ics", null, zone, 7) }.isFailure)
        assertTrue(core.sealed.isEmpty())
    }

    @Test
    fun `each calendar says why it can't be changed`() {
        serve(listOf(calendar("cal"), calendar("due"), calendar("odd"), calendar("ro"), calendar("sh"), calendar("feed").copy(subscribed = true), calendar("theirs", role = "reader")))
        core.writeRefusals += mapOf("due" to "due", "odd" to "a new word", "ro" to "read-only", "sh" to "shared")
        opener.open()
        assertEquals(
            listOf(null, EditLock.KEY_DUE, EditLock.UNREADABLE, EditLock.SUBSCRIBED, EditLock.SHARED, EditLock.SUBSCRIBED, EditLock.SHARED, EditLock.GONE),
            listOf("cal", "due", "odd", "ro", "sh", "feed", "theirs", "unknown").map(open::lock),
        )
    }
}
