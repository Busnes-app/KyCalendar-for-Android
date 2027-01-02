package org.kysecurity.calendar

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.edit.DraftKeeper
import org.kysecurity.calendar.core.edit.EntryServer
import org.kysecurity.calendar.core.edit.Problem
import org.kysecurity.calendar.core.edit.Step
import org.kysecurity.calendar.core.open.CalendarOpener
import org.kysecurity.calendar.core.open.FakeCore
import org.kysecurity.calendar.core.open.FakePhone
import org.kysecurity.calendar.core.open.MemoryAccounts
import org.kysecurity.calendar.core.open.MemoryKeys
import org.kysecurity.calendar.core.open.MemoryRecordFile
import org.kysecurity.calendar.core.open.SealedRecord
import org.kysecurity.calendar.core.session.Generation
import org.kysecurity.calendar.core.session.HostedSession
import org.kysecurity.calendar.core.session.MemoryFile
import org.kysecurity.calendar.core.session.MemoryMark
import org.kysecurity.calendar.core.session.PhoneTime
import org.kysecurity.calendar.core.session.SessionKeeper
import org.kysecurity.calendar.core.session.SessionState
import org.kysecurity.calendar.core.session.SignedIn
import org.kysecurity.calendar.core.session.localData
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.GenerationStore
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.LateParts
import org.kysecurity.calendar.core.sync.MemoryStore
import org.kysecurity.calendar.core.sync.ServerCalendar
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.TokenSource
import org.kysecurity.calendar.core.sync.calendar
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EditScope
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.StoredEvent
import org.kysecurity.calendar.core.view.StoredTask
import org.kysecurity.calendar.ui.EventWork
import org.kysecurity.calendar.ui.Place
import org.kysecurity.calendar.ui.TaskWork
import org.kysecurity.calendar.ui.newDraft
import org.kysecurity.calendar.ui.newTaskDraft
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64

class AccountEditingTest {
    private val core = FakeCore()
    private val accounts = MemoryAccounts()
    private val generation = Generation()
    private val rows = MemoryStore()
    private val session = HostedSession("https://c", "t1", "acc-1", "org", "user")
    private var shown: SignedIn? = SignedIn(session, "s1")
    private var signedIn: () -> SignedIn? = { shown }
    private var token: () -> String? = { "t1" }
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.of(2026, 12, 27)
    private val opener = CalendarOpener(core, FakePhone(), accounts::of, { signedIn() }, generation, Any()) { rows }
    private val server = EntryServer().apply {
        sealedIn = { String(Base64.getDecoder().decode(JSONObject(it).getString("sealed"))) }
    }
    private val draft = MemoryRecordFile()
    private val over = MemoryMark()
    private val otherDraft = MemoryRecordFile()
    private val otherOver = MemoryMark()
    private val keys = MemoryKeys()
    private var signs = true
    private var onSigns: () -> Unit = {}

    /** The token each request went with. */
    private val bearers = mutableListOf<String>()

    /** Runs once an entry was read, before the answer arrives. */
    private var read: () -> Unit = {}

    /** [server] behind a token, as `HttpSyncApi` is: without one nothing is sent. */
    private inner class Asked(private val token: TokenSource) : SyncApi by server {
        private fun <T> with(ask: () -> ApiResult<T>): ApiResult<T> {
            bearers += token.token() ?: return ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT)
            return ask()
        }
        override fun getObject(calendar: String, name: String) = with { server.getObject(calendar, name).also { read() } }
        override fun changes(calendar: String, syncToken: String?) = with { server.changes(calendar, syncToken) }
        override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray) = with { server.putObject(calendar, name, ifMatch, body) }
        override fun deleteObject(calendar: String, name: String, ifMatch: String?, partsVersion: Long?) = with { server.deleteObject(calendar, name, ifMatch, partsVersion) }
    }
    private var late: List<Int>? = emptyList()
    private var syncs = 0
    /** The stored titles each time the reminders were planned. */
    private val planned = mutableListOf<Map<String, String>>()
    private var names = 0
    private val later = mutableListOf<() -> Unit>()

    /** Another one is the app started again. */
    private fun app() = AccountEditing(
        { opener.state.value as? CalendarOpener.State.Open }, { signedIn() }, { GenerationStore(rows, generation, generation.now) }, ::Asked, { token() }, LateParts { _, _, _, _ -> late },
        { "new${++names}.ics" }, { onSigns(); signs },
        DraftKeeper({ SealedRecord("draft.$it.", if (it == session.storeId) draft else otherDraft, keys) }, { if (it == session.storeId) over else otherOver }, generation), { syncs++ }, { planned += titles() }, { later += it }, { 7 },
    )
    private val editing = app()
    private fun AccountEditing.show() = show(opener.state.value as? CalendarOpener.State.Open, "Unnamed", zone)

    private fun event(title: String) =
        """{"title":"$title","notes":"","location":"","date":"$day","editable":true,"repeat":{"freq":"","weekdays":null},
            "series_start":"$day","series_end":"${day.plusDays(1)}","all_day":true,"alone":false}"""
    private fun task(title: String) = """{"title":"$title","notes":"","date":"","editable":true,"task":{"status":"NEEDS-ACTION","tags":[]}}"""

    @BeforeEach
    fun open() {
        core.openObject = { String(Base64.getDecoder().decode(it.getString("Sealed"))) }
        accounts.of(session.storeId).apply {
            raise("state 1".toByteArray(), ByteArray(0))
            store("s1", "12345 67890", "keys of [cal]".toByteArray())
        }
        serve(listOf(calendar("cal"), calendar("due")))
        core.names["cal"] = "Home"
        core.names["due"] = " "
        core.writeRefusals["due"] = "due"
        opener.want()
        opener.refresh()
    }

    private fun serve(calendars: List<ServerCalendar>) {
        rows.putCalendars(calendars)
        rows.putWraps(calendars.map { CalendarWrap(it.id, 1, byteArrayOf(4), byteArrayOf(5), false) })
        calendars.forEach { rows.setSyncToken(it.id, "0") }
    }
    private fun store(name: String, json: String, component: String = "VEVENT") =
        server.put(name, json).copy(component = component, late = emptyList()).also(rows::putServed)

    private fun titles() = rows.rows.values.associate { it.obj.name to String(it.obj.sealed).let { json -> if (json.startsWith("{")) JSONObject(json).getString("title") else json } }

    private fun newEvent(on: AccountEditing = editing, title: String = "Dentist") =
        EventWork("12345 67890", on.session("cal", null, "VEVENT"), "cal", null, "", null, zone, newDraft(day, zone)).also { it.draft = it.draft.copy(title = title) }

    @Test
    fun `it says what can be changed, and what a new sign-in would bring`() {
        assertFalse(editing.ready)
        assertEquals(EditLock.GONE, editing.lock("cal"))
        editing.show()
        assertTrue(editing.ready && !editing.signInAgain)
        assertEquals(listOf(Place("cal", "Home")), editing.places)
        assertEquals(listOf(null, EditLock.KEY_DUE, EditLock.GONE), listOf("cal", "due", "other").map(editing::lock))
        signs = false
        editing.show()
        assertTrue(editing.places.isEmpty() && editing.signInAgain)
        assertEquals(listOf(EditLock.SIGN_IN, EditLock.KEY_DUE), listOf("cal", "due").map(editing::lock))
        opener.close()
        editing.show()
        assertFalse(editing.ready)
    }

    @Test
    fun `tasks come from every calendar that opens`() {
        store("t", task("Pay"), "VTODO")
        store("e", event("Dentist"))
        store("q", task("Bad"), "VTODO").let(rows::quarantine)
        rows.putServed(store("u", task("Unchecked"), "VTODO").copy(late = null))
        editing.show()
        assertEquals(listOf(EventId("cal", "t")), editing.tasks!!.map { it.id })
        assertEquals("Home", editing.tasks!!.single().calendar)
    }

    @Test
    fun `a new event is kept, sealed, sent once and then forgotten`() {
        editing.show()
        val work = newEvent()
        assertTrue(editing.begin(work))
        assertFalse(editing.begin(newEvent()), "a second editor took the first one's place")
        assertTrue(editing.keep(work))
        assertFalse("Dentist" in String(draft.bytes!!, Charsets.ISO_8859_1))
        work.session.save(work.edit())
        assertEquals(Step.Saved, work.session.step.value)
        assertTrue(core.sealed.single().startsWith("new VEVENT new1 {"), core.sealed.single())
        assertEquals(listOf("new1.ics"), server.entries.keys.toList())
        editing.end(work)
        // A late write comes before the file is gone: nothing of it is offered again.
        editing.keep(work)
        later.removeFirst()()
        assertNull(editing.work)
        assertNull(draft.bytes)
        editing.refresh()
        later.removeFirst()()
        assertEquals(1, syncs)
    }

    @Test
    fun `an entry changed on the web in a way that can't be checked isn't sealed over`() {
        val base = store("a", event("Dentist"))
        editing.show()
        late = null
        val s = editing.session("cal", base)
        val opened = runBlocking { editing.open(base) }
        assertNull(opened.entry)
        s.save(org.kysecurity.calendar.core.edit.Edit.Write("""{"title":"x"}""", EditScope.ALL))
        assertEquals(Step.Editing(Problem.NOT_SEALED), s.step.value)
        assertTrue(server.sent.isEmpty())
        late = listOf(1)
        s.save(org.kysecurity.calendar.core.edit.Edit.Write("""{"title":"x"}""", EditScope.ALL))
        assertEquals(Step.Saved, s.step.value)
        assertTrue(core.sealed.single().startsWith("edit VEVENT [1] "), core.sealed.single())
    }

    @Test
    fun `text typed before the app ended comes back, and saves as a change of the same version`() {
        val base = store("a", event("Dentist"))
        editing.show()
        val entry = runBlocking { editing.entry(EventId("cal", "a")) }!!
        val time = Occurrence.AllDay(day, day.plusDays(1))
        val work = EventWork("12345 67890", editing.session("cal", entry.served), "cal", entry.entry as StoredEvent, "", time, zone, null)
        editing.begin(work)
        work.draft = work.draft.copy(title = "Doctor", notes = "Card")
        editing.keep(work)

        val next = app().apply { show() }
        val back = next.work as EventWork
        assertEquals(work.draft, back.draft)
        assertEquals(work.stored, back.stored)
        assertTrue(back.changed && !back.lost)
        assertEquals(work.edit(), back.edit())
        assertEquals(Step.Editing(), back.session.step.value)
        // Changed on the web meanwhile: it isn't overwritten.
        val theirs = server.put("a", event("Theirs"))
        back.session.save(back.edit())
        assertEquals(Step.Conflict(theirs), back.session.step.value)
        assertTrue(server.sent.isEmpty())
        assertEquals(base.etag, entry.served.etag)
    }

    @Test
    fun `a save cut short is looked up when the app comes back, and makes no second entry`() {
        for (arrived in listOf(true, false)) {
            server.sent.clear()
            val app = app().apply { show() }
            val work = newEvent(app)
            app.begin(work)
            work.session.keep = { app.keep(work) }
            server.losesAnswer = arrived
            server.losesRequest = !arrived
            work.session.save(work.edit())
            server.losesAnswer = false
            server.losesRequest = false

            val next = app().apply { show() }
            val back = next.work!!
            assertEquals(1, server.sent.size, "it sent something by itself")
            if (arrived) {
                assertEquals(Step.Saved, back.session.step.value)
            } else {
                assertEquals(Step.Editing(Problem.NOT_SAVED), back.session.step.value)
                back.session.save(back.edit()!!)
                assertEquals(Step.Saved, back.session.step.value)
                assertEquals(server.sent[0], server.sent[1])
            }
            next.end(back)
            later.removeFirst()()
        }
        assertEquals(2, server.entries.size)
    }

    @Test
    fun `a task comes back, also when its version can't be opened any more`() {
        store("t", task("Pay"), "VTODO")
        editing.show()
        val entry = runBlocking { editing.entry(EventId("cal", "t")) }!!
        val stored = entry.entry as StoredTask
        val work = TaskWork("12345 67890", editing.session("cal", entry.served), "cal", stored, stored.draft(zone))
        editing.begin(work)
        work.draft = work.draft.copy(title = "Pay rent", dueDate = day)
        editing.keep(work)
        (app().apply { show() }.work as TaskWork).let {
            assertEquals(work.draft, it.draft)
            assertEquals(work.edit(), it.edit())
        }
        core.openObject = { error("damaged") }
        (app().apply { show() }.work as TaskWork).let {
            assertTrue(it.lost)
            assertEquals("Pay rent", it.draft.title)
        }
    }

    @Test
    fun `what can't be kept is said, and an account that goes takes its text with it`() {
        editing.show()
        val work = newEvent()
        editing.begin(work)
        draft.beforeWrite = { error("disk full") }
        assertFalse(editing.keep(work))
        assertFalse(editing.keeping)
        draft.beforeWrite = {}
        assertTrue(editing.keep(work) && editing.keeping)
        generation.raise()
        editing.forget()
        assertNull(editing.work)
        draft.bytes = null
        editing.keep(work)
        assertNull(draft.bytes)
    }

    @Test
    fun `a text given up is on screen until it is off the phone, and stays when it can't go`() {
        editing.show()
        val work = newEvent()
        editing.begin(work)
        editing.keep(work)
        editing.end(work)
        assertEquals(work, editing.work, "it looked gone while the app could still bring it back")
        assertFalse(work.open || work.send())
        editing.end(work)
        keys.deleteFails = { true }
        later.single()()
        later.clear()
        assertEquals(work, editing.work)
        assertTrue(work.stuck && work.open)
        keys.deleteFails = { false }
        // It is there like before, also for the next start.
        work.draft = work.draft.copy(title = "Doctor")
        assertTrue(editing.keep(work))
        assertEquals("Doctor", (app().apply { show() }.work as EventWork).draft.title)
        editing.end(work)
        assertFalse(work.stuck)
        later.removeFirst()()
        assertNull(editing.work)
        assertNull(app().apply { show() }.work)
    }

    @Test
    fun `what was saved leaves the screen also when its text can't go, and isn't offered again`() {
        editing.show()
        val work = newEvent()
        editing.begin(work)
        work.session.keep = { editing.keep(work) }
        work.session.save(work.edit())
        assertEquals(Step.Saved, work.session.step.value)
        keys.deleteFails = { true }
        editing.end(work)
        later.removeFirst()()
        assertNull(editing.work)
        assertNull(app().apply { show() }.work)
        keys.deleteFails = { false }
        assertNull(app().apply { show() }.work)
        assertNull(draft.bytes)
    }

    @Test
    fun `a text given up doesn't come back when the app ends right after the tap`() {
        editing.show()
        val work = newEvent()
        editing.begin(work)
        editing.keep(work)
        editing.end(work)
        // Its deletion never ran.
        assertNull(app().apply { show() }.work)
        assertTrue(draft.bytes == null && over.text == null)
    }

    @Test
    fun `a text given up goes also when access pauses right after the tap`() {
        editing.show()
        val work = newEvent()
        editing.begin(work)
        editing.keep(work)
        editing.end(work)
        val was = shown
        shown = null
        editing.show()
        later.removeFirst()()
        assertNull(editing.work)
        assertNull(draft.bytes)
        // One that is still being typed stays with its account.
        shown = was
        editing.show()
        val next = newEvent(title = "Doctor")
        editing.begin(next)
        shown = null
        assertTrue(editing.keep(next))
        shown = was
        assertEquals("Doctor", (app().apply { show() }.work as EventWork).draft.title)
    }

    private var hours = 1L

    /** The real one. Its endings tell [editing] nothing: that alone must not leave the text to the next account. */
    private val keeper by lazy {
        SessionKeeper(
            "https://c", MemoryFile(), MemoryMark(), MemoryMark(), MemoryMark(), MemoryMark(),
            data = localData { if (it == session.storeId) draft.bytes = null },
            logout = { true }, generation = generation,
        ) { PhoneTime(hours * 3_600_000, hours * 3_600_000, 1) }
    }
    private val other = HostedSession("https://c", "t2", "acc-2", "org", "other")

    private fun signIn(who: HostedSession) {
        signedIn = keeper::shown
        token = { keeper.current()?.token }
        keeper.signedIn(who, keep = {
            accounts.of(who.storeId).apply {
                raise("state 1".toByteArray(), ByteArray(0))
                store(it, "12345 67890", "keys of [cal]".toByteArray())
            }
        })
        opener.close()
        opener.want()
        opener.refresh()
        editing.show()
        assertTrue(editing.ready)
    }

    private fun begun(): EventWork {
        signIn(session)
        return newEvent().also {
            assertTrue(editing.begin(it) && editing.keep(it))
            it.session.keep = { editing.keep(it) }
        }
    }

    private fun nothingLeft(work: EventWork) {
        assertNull(editing.work, "the next account got the text")
        editing.keep(work)
        assertNull(otherDraft.bytes)
        assertTrue(editing.begin(newEvent(title = "Mine")), "the next account can't write")
    }

    @Test
    fun `what is open at a sign-out isn't open for the next account`() {
        val work = begun()
        keeper.signOut()
        signIn(other)
        nothingLeft(work)
        assertNull(draft.bytes)
    }

    @Test
    fun `what is open when a sign-in is undone isn't open for the next account, and comes back to its own`() {
        val work = begun()
        keeper.undo(session)
        signIn(other)
        nothingLeft(work)
        keeper.signOut()
        signIn(session)
        assertEquals("Dentist", (editing.work as EventWork).draft.title)
    }

    /** [ends] while the save of a text is [under way][at]: at the read before it, or once the server has it. */
    private fun endsWhileSending(atRead: Boolean, ends: () -> Unit) {
        val work = begun()
        val next = {
            read = {}
            server.answered = {}
            ends()
            signIn(other)
        }
        if (atRead) read = next else server.answered = next
        assertTrue(work.send())
        work.session.save(work.edit())
        assertEquals(if (atRead) 0 else 1, server.sent.size)
        assertEquals(setOf("t1"), bearers.toSet(), "it was sent as another account")
        assertTrue(rows.rows.isEmpty() && planned.none { it.isNotEmpty() }, "it was stored for another account")
        nothingLeft(work)
        work.sent()
        assertTrue(editing.work !== work)
    }

    @Test
    fun `a save under way at a sign-out sends nothing more and leaves nothing to the next account`() = endsWhileSending(atRead = true) { keeper.signOut() }

    @Test
    fun `a save under way when a sign-in is undone sends nothing more and leaves nothing to the next account`() = endsWhileSending(atRead = true) { keeper.undo(session) }

    @Test
    fun `an answer that comes after a sign-out leaves nothing to the next account`() = endsWhileSending(atRead = false) { keeper.signOut() }

    @Test
    fun `an answer that comes after a sign-in was undone leaves nothing to the next account`() = endsWhileSending(atRead = false) { keeper.undo(session) }

    @Test
    fun `nothing is begun or brought back for a sign-in that has ended`() {
        begun()
        val next = app()
        onSigns = { onSigns = {}; keeper.undo(session) }
        next.show()
        assertNull(next.work)
        assertFalse(next.ready)
        assertNotNull(draft.bytes)
        keeper.signOut()
        signIn(other)
        keeper.undo(other)
        assertFalse(editing.begin(newEvent()))
    }

    @Test
    fun `the same account signing in again after a pause goes on with its text`() {
        val work = begun()
        hours += 25
        keeper.load()
        assertTrue(keeper.state.value is SessionState.Paused)
        signIn(HostedSession("https://c", "t3", "acc-1", "org", "user"))
        assertTrue(editing.work === work)
        work.session.save(work.edit())
        assertEquals(Step.Saved, work.session.step.value)
        assertEquals(setOf("t3"), bearers.toSet())
    }

    @Test
    fun `text kept late, after its save worked, is still known as saved`() {
        editing.show()
        val work = newEvent()
        editing.begin(work)
        work.session.keep = { editing.keep(work) }
        work.session.save(work.edit())
        editing.keep(work)
        assertEquals(Step.Saved, app().apply { show() }.work!!.session.step.value)
        assertEquals(1, server.sent.size)
    }

    @Test
    fun `a calendar that became shared locks the editor that is open`() {
        editing.show()
        val work = newEvent()
        editing.begin(work)
        serve(listOf(calendar("cal", role = "reader")))
        opener.refresh()
        editing.show()
        assertEquals(EditLock.SHARED, editing.lock("cal"))
        assertNotNull(editing.work)
        work.session.save(work.edit())
        assertEquals(Step.Editing(Problem.NOT_SEALED), work.session.step.value)
        assertTrue(server.sent.isEmpty())
    }

    private val write = org.kysecurity.calendar.core.edit.Edit.Write("""{"title":"x"}""", EditScope.ALL)

    @Test
    fun `what was saved or deleted is stored here at once, also when the connection goes right after`() {
        core.sealedAs = event("Doctor").toByteArray()
        for (lost in listOf(false, true)) {
            planned.clear()
            val base = store("a", event("Dentist"))
            editing.show()
            server.losesAnswer = lost
            editing.session("cal", base).save(write)
            assertEquals(listOf(mapOf("a" to "Doctor")), planned)
            val row = rows.get("cal", "a")!!
            assertEquals(server.entries["a"]!!.etag to server.entries["a"]!!.partsVersion, row.obj.etag to row.obj.partsVersion)
            assertEquals(listOf(base.uid, "VEVENT", emptyList<Int>()), listOf(row.obj.uid, row.obj.component, row.obj.late))
            assertFalse(row.verified)

            editing.session("cal", row.obj).save(org.kysecurity.calendar.core.edit.Edit.Delete)
            assertEquals(emptyMap<String, String>(), planned.last())
            server.losesAnswer = false
        }
        val new = editing.session("cal", null, "VEVENT")
        new.save(write.copy(scope = null))
        assertEquals("new1", rows.get("cal", "new1.ics")!!.obj.uid)
        assertEquals(mapOf("new1.ics" to "Doctor"), planned.last())
    }

    @Test
    fun `a save that didn't work changes nothing here, and one that can't be checked isn't opened`() {
        val base = store("a", event("Dentist"))
        editing.show()
        server.losesRequest = true
        val s = editing.session("cal", base)
        s.save(write)
        assertEquals(Step.Editing(Problem.NOT_SAVED), s.step.value)
        assertTrue(planned.isEmpty())
        assertEquals(base.etag, rows.get("cal", "a")!!.obj.etag)
        server.losesRequest = false
        server.answered = { late = null }
        s.save(write)
        assertEquals(Step.Saved, s.step.value)
        // Not known whether something came late: stored, and not opened before the next pass checked it.
        assertNull(rows.get("cal", "a")!!.obj.late)
    }

    @Test
    fun `a newer version that came with a pass meanwhile stays`() {
        val base = store("a", event("Dentist"))
        editing.show()
        server.answered = { store("a", event("From the web")) }
        editing.session("cal", base).save(write)
        assertEquals(mapOf("a" to "From the web"), planned.last())
        val now = rows.get("cal", "a")!!.obj
        server.answered = { store("a", event("Again")) }
        editing.session("cal", now).save(org.kysecurity.calendar.core.edit.Edit.Delete)
        assertEquals(mapOf("a" to "Again"), planned.last())
    }

    @Test
    fun `a delete that worked is not brought back as unsaved text if the process ends before the editor closes`() {
        val base = store("a", event("Dentist"))
        editing.show()
        val entry = runBlocking { editing.entry(EventId("cal", "a")) }!!
        val time = Occurrence.AllDay(day, day.plusDays(1))
        val work = EventWork("12345 67890", editing.session("cal", entry.served), "cal", entry.entry as StoredEvent, "", time, zone, null)
        editing.begin(work)
        work.session.keep = { editing.keep(work) }
        work.draft = work.draft.copy(title = "Edited before delete")
        editing.keep(work)

        work.session.save(org.kysecurity.calendar.core.edit.Edit.Delete)
        assertEquals(Step.Saved, work.session.step.value)
        assertNull(rows.get("cal", "a"))
        // Process ends before editing.end(work) closes the editor: restart sees Step.Saved, not an unsaved draft.
        val restarted = app().apply { show() }
        assertEquals(Step.Saved, restarted.work!!.session.step.value)
        assertEquals(1, server.sent.size)
        assertEquals(base.etag, entry.served.etag)
    }

    @Test
    fun `an entry found deleted elsewhere is removed from the local store at once`() {
        val base = store("a", event("Dentist"))
        editing.show()
        planned.clear()
        server.entries.remove("a")
        server.feed += org.kysecurity.calendar.core.sync.Change(server.feed.size.toLong() + 1, "a", deleted = true)
        val s = editing.session("cal", base)
        s.save(write)
        assertEquals(Step.Deleted, s.step.value)
        assertNull(rows.get("cal", "a"))
        assertEquals(listOf(emptyMap<String, String>()), planned)
    }

    @Test
    fun `hostedLocalData dropKeys forgets open editing and drops calendar keys`() {
        editing.show()
        val work = newEvent()
        assertTrue(editing.begin(work))
        assertTrue(editing.ready && editing.work === work)
        val dropped = mutableListOf<String?>()
        val data = hostedLocalData(
            currentStoreId = { session.storeId },
            closeOpener = {},
            clearReminders = {},
            forgetEditing = editing::forget,
            whileClosed = { it() },
            deleteStore = { _, _ -> },
            dropCalendarKeys = { dropped += it },
            anyStore = { false },
            deleteAllStores = {},
        )
        data.dropKeys(session.storeId)
        assertFalse(editing.ready)
        assertNull(editing.work)
        assertEquals(listOf<String?>(session.storeId), dropped)
    }
}
