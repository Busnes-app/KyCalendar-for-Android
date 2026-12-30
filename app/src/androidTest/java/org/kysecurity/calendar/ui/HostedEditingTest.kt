package org.kysecurity.calendar.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.BuildConfig
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.edit.Edit
import org.kysecurity.calendar.core.edit.EditSession
import org.kysecurity.calendar.core.edit.SealedWrite
import org.kysecurity.calendar.core.edit.Problem
import org.kysecurity.calendar.core.edit.Sealer
import org.kysecurity.calendar.core.edit.Step
import org.kysecurity.calendar.core.open.CalendarOpener
import org.kysecurity.calendar.core.open.CalendarOpener.State
import org.kysecurity.calendar.core.open.KeptAccount
import org.kysecurity.calendar.core.open.OpenCalendar
import org.kysecurity.calendar.core.remind.ReminderChoices
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.Change
import org.kysecurity.calendar.core.sync.ChangesPage
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.Written
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EventId
import org.kysecurity.calendar.core.view.Occurrence
import org.kysecurity.calendar.core.view.StoredEntry
import org.kysecurity.calendar.core.view.StoredTask
import org.kysecurity.calendar.core.view.TaskItem
import java.time.LocalDate
import java.time.ZoneOffset

/** Changing entries from the signed-in calendar, against a server in memory whose entries are their own plain JSON. */
@RunWith(AndroidJUnit4::class)
class HostedEditingTest {
    @get:Rule
    val compose = createComposeRule()

    private val today = LocalDate.of(2026, 12, 27)
    private val rid = "20261227"

    private class Server : SyncApi {
        val entries = java.util.concurrent.ConcurrentHashMap<String, ServerObject>()
        private val feed = java.util.concurrent.CopyOnWriteArrayList<Change>()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var offline = false
        @Volatile var losesAnswer = false
        private var version = 1

        fun put(name: String, json: String): ServerObject {
            val o = ServerObject("cal", name, "${version++}".padStart(64, '0'), 1, "", json.toByteArray(), "u", if ("\"task\"" in json) "VTODO" else "VEVENT")
            entries[name] = o
            feed += Change(feed.size + 1L, name, false)
            return o
        }

        fun remove(name: String) {
            entries.remove(name)
            feed += Change(feed.size + 1L, name, true)
        }

        fun title(name: String): String? = entries[name]?.let { JSONObject(String(it.sealed)).getString("title") }
        val token get() = "${feed.size}"

        private fun <T : Any> write(name: String, ifMatch: String?, what: String, act: () -> T): ApiResult<T> {
            sent += what
            if (entries[name]?.etag != ifMatch) return ApiResult.Failed(412, "conflict")
            val done = act()
            if (losesAnswer) offline = true
            return if (losesAnswer) ApiResult.Unreachable else ApiResult.Ok(done)
        }

        override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<Written> =
            write(name, ifMatch, "PUT $calendar $name") { put(name, String(body)).let { Written(it.etag, 1) } }
        override fun deleteObject(calendar: String, name: String, ifMatch: String?, partsVersion: Long?): ApiResult<Unit> = write(name, ifMatch, "DELETE $name") { remove(name) }
        override fun getObject(calendar: String, name: String): ApiResult<ServerObject> =
            if (offline) ApiResult.Unreachable else entries[name]?.let { ApiResult.Ok(it) } ?: ApiResult.Failed(404, "not_found")
        override fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage> =
            if (offline) ApiResult.Unreachable else ApiResult.Ok(ChangesPage(feed.drop(syncToken!!.toInt()), token, false))
        override fun calendars() = error("not asked for")
        override fun chain(kind: ChainKind, calendar: String?, after: Long) = error("not asked for")
        override fun wraps() = error("not asked for")
        override fun slot() = error("not asked for")
        override fun names(calendar: String, after: String?) = error("not asked for")
    }

    private val server = Server()
    private val edits = java.util.concurrent.CopyOnWriteArrayList<Edit>()

    /** Puts the fields' title, and a task's status, into the entry's JSON. */
    private val sealer = Sealer { edit, _, _, current ->
        edits += edit
        val o = JSONObject(current?.let { String(it.sealed) } ?: event("new"))
        if (edit is Edit.Write) {
            val fields = JSONObject(edit.fields)
            if (fields.has("title")) o.put("title", fields.getString("title"))
            if (fields.has("status")) o.optJSONObject("task")?.put("status", fields.getString("status"))
        }
        o.toString().toByteArray().let { SealedWrite(it, it) }
    }

    /** What the lists here say; the server may be ahead, as before a sync. */
    private val local = mutableMapOf<String, ServerObject>()
    private var locked by mutableStateOf<EditLock?>(null)
    private var taskList by mutableStateOf<List<TaskItem>>(emptyList())
    private var refreshes = 0
    private var names = 0
    private var covered by mutableStateOf(false)

    private var signsIn by mutableStateOf(false)
    private var signIns = 0
    private var keeps by mutableStateOf(true)
    private var ends = true
    private val kept = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Volatile private var hold: java.util.concurrent.CountDownLatch? = null

    private val editing = object : Editing {
        override val signInAgain get() = signsIn
        override var work by mutableStateOf<Work?>(null)
        override var keeping by mutableStateOf(true)
        override fun begin(work: Work) = (this.work == null).also { if (it) this.work = work }
        override fun keep(work: Work): Boolean {
            hold?.await()
            val text = (work as? EventWork)?.draft?.title ?: (work as? TaskWork)?.draft?.title
            if (keeps && text != null) kept += text
            keeping = keeps
            return keeps
        }
        override fun keepSoon(work: Work) { keep(work) }
        override fun end(work: Work) {
            if (!ends) return work.run { leave(); stay() }
            this.work = null
            kept.clear()
        }
        override val places = listOf(Place("cal", "Home"), Place("work", "Work"))
        override val tasks get() = taskList
        override fun lock(calendar: String) = locked
        override suspend fun entry(id: EventId) = local[id.name]?.let { open(it) }
        override suspend fun open(served: ServerObject) = OpenedEntry(served, StoredEntry.parse(served.component, String(served.sealed)))
        override fun session(calendar: String, base: ServerObject?, component: String) = EditSession(server, sealer, calendar, base, { server.token }, { "new${++names}" })
        override fun refresh() {
            refreshes++
            sync()
        }
    }

    private fun event(title: String, repeats: Boolean = false, rest: String = "") =
        """{"title":"$title","notes":"","location":"","date":"2026-12-27","editable":true,"repeat":{"freq":"${if (repeats) "daily" else ""}","weekdays":null},
            "series_start":"2026-12-27","series_end":"2026-12-28","all_day":true,"alone":false$rest}"""

    private fun sync() {
        local.clear()
        local += server.entries
        taskList = local.values.filter { it.component == "VTODO" }
            .map { TaskItem(EventId("cal", it.name), "Home", StoredEntry.parse("VTODO", String(it.sealed)) as StoredTask) }
    }

    private object NoAccount : KeptAccount {
        override fun openCalendar(served: ByteArray): OpenCalendar = error("not asked for")
        override fun floor() = ByteArray(0)
        override fun close() = Unit
    }

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(id)
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun wait(tag: String) = compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun waitGone(tag: String) = compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }
    private fun tap(tag: String) {
        wait(tag)
        node(tag).performClick()
    }

    private val row = "agenda-$today/cal/a"

    private fun show(repeats: Boolean = false, with: Editing? = editing, startsInEditor: Boolean = false) {
        sync()
        val shown = Occurrence(
            "cal/a", "Dentist", "Home", Occurrence.AllDay(today, today.plusDays(1)),
            event = EventId("cal", "a"), recurrenceId = if (repeats) rid else "",
        )
        val open = State.Open("12345", emptyList(), CalendarOpener.Handles("s1", ByteArray(0), "12345", NoAccount, emptyList()))
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                HostedCalendar(
                    open, covered, unopenable = false, behind = false, today, ZoneOffset.UTC,
                    reminders = ReminderControls(ReminderChoices("me@example.com", answered = true), null, true, true, {}, {}, { _, _ -> }, {}, {}, {}),
                    load = { _, _, _ -> listOf(shown) }, onSignIn = { signIns++ }, onSignOut = {}, onDeleteAccount = null, editing = with,
                )
            }
        }
        if (startsInEditor) return wait("editor-title")
        node("view-AGENDA").scrollIntoView().performClick()
        wait(row)
    }

    /** Opens the editor on the stored event and types [title]. */
    private fun type(title: String) {
        tap(row)
        wait("entry-edit")
        node("entry-edit").performScrollTo().performClick()
        wait("editor-title")
        node("editor-title").performTextReplacement(title)
    }

    @Test
    fun withoutAWayToSaveNothingOffersToChangeAnything() {
        server.put("a", event("Dentist"))
        show(with = null)
        for (tag in listOf("new-item", "new-event", "open-tasks")) node(tag).assertDoesNotExist()
        tap(row)
        node("event-details").assertExists()
        for (tag in listOf("entry-edit", "entry-delete", "entry-lock")) node(tag).assertDoesNotExist()
    }

    @Test
    fun aChangedEventIsSavedAndTheEditorCloses() {
        server.put("a", event("Dentist"))
        show()
        type("Doctor")
        node("editor-save").performClick()
        waitGone("editor-title")
        assertEquals("Doctor", server.title("a"))
        assertEquals(1, refreshes)
        // Unchanged: nothing is sent.
        tap(row)
        tap("entry-edit")
        tap("editor-save")
        waitGone("editor-title")
        assertEquals(listOf("PUT cal a"), server.sent.toList())
    }

    @Test
    fun theTextCantChangeFromTheTapOnSave() {
        server.put("a", event("Dentist"))
        show()
        type("Doctor")
        hold = java.util.concurrent.CountDownLatch(1)
        node("editor-save").performClick()
        // Nothing was sent yet: the session is still at its start.
        node("editor-title").assertIsNotEnabled()
        node("editor-save").assertIsNotEnabled()
        assertEquals(emptyList<String>(), server.sent.toList())
        hold!!.countDown()
        waitGone("editor-title")
        assertEquals("Doctor", server.title("a"))
        assertEquals(1, server.sent.size)
    }

    @Test
    fun aNewEventGoesIntoTheChosenCalendar() {
        server.put("a", event("Dentist"))
        show()
        tap("new-item")
        tap("new-event")
        tap("place-work")
        node("editor-title").performTextReplacement("Lunch")
        node("editor-save").performClick()
        waitGone("editor-title")
        assertEquals(1, server.sent.size)
        assertEquals("PUT work", server.sent.single().substringBeforeLast(' '))
    }

    @Test
    fun aVersionFromElsewhereIsShownAndOverwrittenOnlyWhenChosen() {
        server.put("a", event("Dentist"))
        show()
        server.put("a", event("Changed on the web"))
        type("Doctor")
        node("editor-save").performClick()
        wait("theirs")
        compose.onNodeWithText("Changed on the web").assertExists()
        assertEquals(emptyList<String>(), server.sent.toList())
        node("conflict-mine").assertIsEnabled().performClick()
        waitGone("editor-title")
        assertEquals("Doctor", server.title("a"))
    }

    @Test
    fun theOtherVersionCanBeKept() {
        server.put("a", event("Dentist"))
        show()
        server.put("a", event("Changed on the web"))
        type("Doctor")
        node("editor-save").performClick()
        tap("conflict-theirs")
        waitGone("editor-title")
        assertEquals("Changed on the web", server.title("a"))
        assertEquals(emptyList<String>(), server.sent.toList())
    }

    @Test
    fun aVersionWithGuestsCannotBeOverwritten() {
        server.put("a", event("Dentist"))
        show()
        server.put("a", event("With guests", rest = ""","meeting":{"ended":false}"""))
        type("Doctor")
        node("editor-save").performClick()
        wait("theirs")
        node("conflict-mine").assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.lock_guests)).assertExists()
    }

    @Test
    fun withoutAConnectionTheTextStaysAlsoBehindTheCover() {
        server.put("a", event("Dentist"))
        show()
        type("Doctor")
        server.offline = true
        node("editor-save").performClick()
        wait("editor-copy")
        node("editor-step").assertTextContains(text(R.string.problem_offline))
        covered = true
        node("editor-title").assertDoesNotExist()
        covered = false
        node("editor-title").assertTextContains("Doctor")
        server.offline = false
        node("editor-save").performClick()
        waitGone("editor-title")
        assertEquals("Doctor", server.title("a"))
    }

    @Test
    fun aLostAnswerIsLookedUpAndNothingIsSentTwice() {
        server.put("a", event("Dentist"))
        show()
        type("Doctor")
        server.losesAnswer = true
        node("editor-save").performClick()
        wait("unknown-check")
        node("editor-title").assertIsNotEnabled()
        server.offline = false
        node("unknown-check").performClick()
        waitGone("editor-title")
        assertEquals(listOf("PUT cal a"), server.sent.toList())
    }

    @Test
    fun anEntryDeletedElsewhereIsSavedAgainOnlyAsANewOne() {
        server.put("a", event("Dentist"))
        show()
        server.remove("a")
        type("Doctor")
        node("editor-save").performClick()
        wait("deleted-new")
        assertEquals(emptyList<String>(), server.sent.toList())
        node("deleted-new").performClick()
        waitGone("editor-title")
        assertEquals(null, server.title("a"))
        assertEquals("Doctor", server.title(server.entries.keys.single()))
    }

    @Test
    fun leavingAskedOnceWhenSomethingWasTyped() {
        server.put("a", event("Dentist"))
        show()
        type("Doctor")
        compose.onNodeWithText(text(R.string.editor_cancel)).performClick()
        tap("stay")
        node("editor-title").assertTextContains("Doctor")
        ends = false
        compose.onNodeWithText(text(R.string.editor_cancel)).performClick()
        tap("discard")
        node("editor-not-discarded").assertTextContains(text(R.string.problem_not_discarded))
        node("editor-title").assertTextContains("Doctor")
        ends = true
        compose.onNodeWithText(text(R.string.editor_cancel)).performClick()
        tap("discard")
        waitGone("editor-title")
        assertEquals("Dentist", server.title("a"))
    }

    @Test
    fun aCalendarThatBecameSharedTurnsSaveOffAndKeepsTheText() {
        server.put("a", event("Dentist"))
        show()
        type("Doctor")
        locked = EditLock.SHARED
        node("editor-save").assertIsNotEnabled()
        node("editor-save-reason").assertTextContains(text(R.string.lock_shared))
        node("editor-copy").assertExists()
        node("editor-title").assertTextContains("Doctor")
    }

    @Test
    fun whatIsTypedIsKeptBeforeAnythingIsSent() {
        server.put("a", event("Dentist"))
        show()
        type("Doctor")
        compose.waitUntil(5_000) { "Doctor" in kept }
        keeps = false
        node("editor-title").performTextReplacement("Doctor at nine")
        wait("editor-not-kept")
        node("editor-save").performClick()
        compose.waitUntil(5_000) { editing.work?.session?.step?.value == Step.Editing(Problem.NOT_KEPT) }
        assertEquals(emptyList<String>(), server.sent.toList())
        keeps = true
        node("editor-save").performClick()
        waitGone("editor-title")
        assertEquals("Doctor at nine", server.title("a"))
        assertEquals(emptyList<String>(), kept.toList())
    }

    @Test
    fun aTextLeftUnfinishedIsInTheEditorAgain() {
        server.put("a", event("Dentist"))
        val zone = java.time.ZoneId.of("UTC")
        val left = EventWork("12345", editing.session("cal", null, "VEVENT"), "cal", null, "", null, zone, newDraft(today, zone), restored = true)
        left.draft = left.draft.copy(title = "Half a ti")
        editing.begin(left)
        sync()
        show(startsInEditor = true)
        node("editor-title").assertTextContains("Half a ti")
        node("editor-save").performClick()
        waitGone("editor-title")
        assertEquals("Half a ti", server.title("new1"))
    }

    @Test
    fun aSignInWithoutAKeyOffersANewOne() {
        server.put("a", event("Dentist"))
        signsIn = true
        locked = EditLock.SIGN_IN
        show()
        node("notice").assertTextContains(text(R.string.lock_sign_in))
        tap(row)
        wait("entry-lock")
        node("entry-lock").assertTextContains(text(R.string.lock_sign_in))
        node("entry-edit").assertDoesNotExist()
    }

    @Test
    fun aLockedEventSaysWhy() {
        server.put("a", event("Dentist", rest = ""","meeting":{"ended":false}"""))
        show()
        tap(row)
        wait("entry-lock")
        node("entry-lock").assertTextContains(text(R.string.lock_guests))
        node("entry-edit").assertDoesNotExist()
        node("entry-delete").assertDoesNotExist()
    }

    @Test
    fun oneDateOfARepeatingEventCanBeDeleted() {
        server.put("a", event("Dentist", repeats = true))
        show(repeats = true)
        tap(row)
        wait("entry-delete")
        node("entry-delete").performScrollTo().performClick()
        wait("delete-all")
        assertEquals(emptyList<String>(), server.sent.toList())
        node("delete-this").performClick()
        compose.waitUntil(5_000) { refreshes == 1 }
        assertEquals(listOf<Edit>(Edit.DropOccurrence(rid)), edits.toList())
        assertEquals(listOf("PUT cal a"), server.sent.toList())
    }

    @Test
    fun anEventIsDeletedAfterOneQuestion() {
        server.put("a", event("Dentist"))
        show()
        tap(row)
        wait("entry-delete")
        node("entry-delete").performScrollTo().performClick()
        tap("delete-keep")
        assertEquals("Dentist", server.title("a"))
        node("entry-delete").performClick()
        tap("delete-yes")
        compose.waitUntil(5_000) { refreshes == 1 }
        assertEquals(null, server.title("a"))
    }

    @Test
    fun aTaskIsTickedInTheListAndEdited() {
        server.put("a", event("Dentist"))
        server.put("t", """{"title":"Pay rent","notes":"","date":"","editable":true,"task":{"status":"NEEDS-ACTION","tags":["home"]}}""")
        show()
        tap("open-tasks")
        tap("task-t")
        tap("entry-edit")
        wait("task-kept")
        node("task-title").performTextReplacement("Pay the rent")
        node("task-save").performClick()
        waitGone("task-title")
        assertEquals("Pay the rent", server.title("t"))

        tap("tick-t")
        wait("tasks-show-done")
        node("task-t").assertDoesNotExist()
        assertEquals("""{"status":"COMPLETED"}""", (edits.last() as Edit.Write).fields)
        tap("tasks-show-done")
        node("tick-t").assertExists()
        node("tasks-back").performClick()
        wait("view-title")
        compose.onNode(hasTestTag("tasks")).assertDoesNotExist()
    }
}
