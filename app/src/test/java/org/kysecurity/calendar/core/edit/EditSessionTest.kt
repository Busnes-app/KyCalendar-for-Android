package org.kysecurity.calendar.core.edit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.Change
import org.kysecurity.calendar.core.sync.ChangesPage
import org.kysecurity.calendar.core.sync.FakeApi
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.Written
import org.kysecurity.calendar.core.sync.calendar
import org.kysecurity.calendar.core.view.EditLock
import org.kysecurity.calendar.core.view.EditScope

/** A server with one calendar that keeps entries by their versions, and can lose what is on its way. */
internal class EntryServer : SyncApi by FakeApi() {
    val entries = mutableMapOf<String, ServerObject>()
    val feed = mutableListOf<Change>()
    val sent = mutableListOf<String>()
    var refuse: ApiResult.Failed? = null
    var losesRequest = false
    var losesAnswer = false
    var offline = false
    var dropsAtWrite = false
    var calendarGone = false

    /** Runs once a write worked, before its answer arrives. */
    var answered: () -> Unit = {}
    private var version = 1

    /** What a request's body holds as the entry. */
    var sealedIn: (String) -> String = { it }

    fun put(name: String, sealed: String): ServerObject {
        val o = ServerObject("cal", name, "${version++}".padStart(64, '0'), 1, "", sealed.toByteArray(), "u", "VEVENT")
        entries[name] = o
        feed += Change(feed.size + 1L, name, false)
        return o
    }

    fun remove(name: String) {
        entries.remove(name)
        feed += Change(feed.size + 1L, name, true)
    }

    private fun <T : Any> write(name: String, ifMatch: String?, what: String, act: () -> T): ApiResult<T> {
        sent += what
        if (dropsAtWrite) offline = true
        if (losesRequest) return ApiResult.Unreachable
        refuse?.let { return it }
        if (calendarGone) return ApiResult.Failed(404, "not_found")
        if (entries[name]?.etag != ifMatch) return ApiResult.Failed(412, "conflict")
        val done = act()
        answered()
        return if (losesAnswer) ApiResult.Unreachable else ApiResult.Ok(done)
    }

    override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<Written> =
        write(name, ifMatch, "PUT $name ${String(body)}") { put(name, sealedIn(String(body))).let { Written(it.etag, 1) } }

    override fun deleteObject(calendar: String, name: String, ifMatch: String?, partsVersion: Long?): ApiResult<Unit> = write(name, ifMatch, "DELETE $name") { remove(name) }

    override fun getObject(calendar: String, name: String): ApiResult<ServerObject> = when {
        offline -> ApiResult.Unreachable
        else -> entries[name]?.takeUnless { calendarGone }?.let { ApiResult.Ok(it) } ?: ApiResult.Failed(404, "not_found")
    }

    override fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage> = when {
        offline -> ApiResult.Unreachable
        calendarGone -> ApiResult.Failed(404, "not_found")
        else -> ApiResult.Ok(ChangesPage(feed.drop(syncToken!!.toInt()), "${feed.size}", false))
    }
}

class EditSessionTest {
    private val server = EntryServer()
    private var sealed = 0
    private val sealedOver = mutableListOf<String?>()
    private var names = 0
    private var broken = false

    /** Never the same bytes twice, as real sealing. */
    private val sealer = Sealer { edit, _, _, current ->
        check(!broken)
        sealedOver += current?.etag
        if (edit == Edit.DropOccurrence("last")) null else "${(edit as? Edit.Write)?.fields ?: "drop"}#${++sealed}".toByteArray().let { SealedWrite(it, it) }
    }

    private fun session(base: ServerObject? = null) = EditSession(server, sealer, "cal", base, { "${server.feed.size}" }, { "new${++names}.ics" })

    private val text = Edit.Write("text")

    @Test fun `a new entry and a changed one are saved once`() {
        val s = session()
        s.save(text)
        assertEquals(Step.Saved, s.step.value)
        s.save(text)
        assertEquals(listOf("PUT new1.ics text#1"), server.sent)

        val change = session(server.entries.getValue("new1.ics"))
        change.save(Edit.Write("more", EditScope.THIS, "r"))
        assertEquals(Step.Saved, change.step.value)
        assertArrayEquals("more#2".toByteArray(), server.entries.getValue("new1.ics").sealed)
    }

    @Test fun `what was changed elsewhere is never sealed over unseen`() {
        val old = server.put("e.ics", "old")
        val theirs = server.put("e.ics", "theirs")
        val s = session(old)
        s.save(text)
        assertEquals(Step.Conflict(theirs), s.step.value)
        assertEquals(emptyList<String>(), server.sent)
        // It changed once more while the person looked: they are asked again.
        val newer = server.put("e.ics", "newer")
        s.saveOver(text)
        assertEquals(Step.Conflict(newer), s.step.value)
        assertEquals(emptyList<String>(), server.sent)
        s.saveOver(text)
        assertEquals(Step.Saved, s.step.value)
        assertEquals(listOf<String?>(newer.etag), sealedOver)
    }

    @Test fun `a lost answer never makes a second entry`() {
        server.losesAnswer = true
        val s = session()
        s.save(text)
        assertEquals(Step.Saved, s.step.value)
        assertEquals(1, server.entries.size)
    }

    @Test fun `a try that never arrived is sent again as it was`() {
        server.losesRequest = true
        val s = session()
        s.save(text)
        assertEquals(Step.Editing(Problem.NOT_SAVED), s.step.value)
        server.losesRequest = false
        s.save(text)
        assertEquals(Step.Saved, s.step.value)
        assertEquals(listOf("PUT new1.ics text#1", "PUT new1.ics text#1"), server.sent)
    }

    @Test fun `other text after a failed try keeps the entry's name`() {
        server.losesRequest = true
        val s = session()
        s.save(text)
        server.losesRequest = false
        s.save(Edit.Write("other"))
        assertEquals("PUT new1.ics other#2", server.sent.last())
        assertEquals(setOf("new1.ics"), server.entries.keys)
    }

    @Test fun `while nothing is known nothing is sent`() {
        val s = session()
        server.losesAnswer = true
        server.dropsAtWrite = true
        s.save(text)
        assertEquals(Step.Unknown, s.step.value)
        s.save(Edit.Write("other"))
        s.check()
        assertEquals(Step.Unknown, s.step.value)
        assertEquals(1, server.sent.size)
        server.offline = false
        server.dropsAtWrite = false
        s.check()
        assertEquals(Step.Saved, s.step.value)
        assertEquals(1, server.sent.size)
    }

    @Test fun `an entry deleted elsewhere comes back only as a new one`() {
        val old = server.put("e.ics", "old")
        server.remove("e.ics")
        val s = session(old)
        s.save(text)
        assertEquals(Step.Deleted, s.step.value)
        s.save(text)
        assertEquals(emptyList<String>(), server.sent)
        s.saveAsNew(text)
        assertEquals(Step.Saved, s.step.value)
        assertEquals(setOf("new1.ics"), server.entries.keys)
    }

    @Test fun `deleting takes the version that was seen, or what was wanted has happened`() {
        val old = server.put("e.ics", "old")
        session(old).run { save(Edit.Delete); assertEquals(Step.Saved, step.value) }
        session(old).run { save(Edit.Delete); assertEquals(Step.Saved, step.value) }
        assertNull(server.entries["e.ics"])
        val theirs = server.put("e.ics", "theirs")
        val s = session(old)
        s.save(Edit.Delete)
        assertEquals(Step.Conflict(theirs), s.step.value)
        s.saveOver(Edit.Delete)
        assertEquals(Step.Saved, s.step.value)
        assertNull(server.entries["e.ics"])
    }

    @Test fun `the last date of a series takes the entry with it`() {
        val e = server.put("e.ics", "old")
        val s = session(e)
        s.save(Edit.DropOccurrence("last"))
        assertEquals(Step.Saved, s.step.value)
        assertEquals(listOf("DELETE e.ics"), server.sent)
        session(server.put("e.ics", "old")).save(Edit.DropOccurrence("one"))
        assertEquals("PUT e.ics drop#1", server.sent.last())
    }

    @Test fun `offline and what can't be sealed send nothing`() {
        val e = server.put("e.ics", "old")
        server.offline = true
        for (s in listOf(session(e), session())) {
            s.save(text)
            assertEquals(Step.Editing(Problem.OFFLINE), s.step.value)
        }
        server.offline = false
        broken = true
        session(e).run { save(text); assertEquals(Step.Editing(Problem.NOT_SEALED), step.value) }
        session().run { save(text); assertEquals(Step.Editing(Problem.NOT_SEALED), step.value) }
        assertEquals(emptyList<String>(), server.sent)
    }

    @Test fun `a gone calendar is said, not a deleted entry`() {
        val e = server.put("e.ics", "old")
        server.calendarGone = true
        for (s in listOf(session(e), session())) {
            s.save(text)
            assertEquals(Step.Editing(Problem.CALENDAR_GONE), s.step.value)
        }
    }

    @Test fun `each refusal has its reason, and the next try is sealed anew`() {
        val reasons = mapOf(
            ApiResult.Failed(409, "rotate_required") to Problem.KEYS_CHANGED,
            ApiResult.Failed(403, "read_only") to Problem.READ_ONLY,
            ApiResult.Failed(403, "device_revoked") to Problem.SESSION,
            ApiResult.Failed(401, "refused") to Problem.SESSION,
            ApiResult.Failed(422, "event_has_guests") to Problem.GUESTS,
            ApiResult.Failed(422, "invalid_skeleton") to Problem.REFUSED,
            ApiResult.Failed(413, "too_large") to Problem.TOO_BIG,
            ApiResult.Failed(429, "rate_limited") to Problem.TOO_MANY,
            ApiResult.Failed(403, "phone_writer_scope") to Problem.READ_ONLY,
            ApiResult.Failed(403, "phone_writer_inactive") to Problem.SESSION,
            ApiResult.Failed(403, "phone_writer_late") to Problem.SESSION,
            ApiResult.Failed(409, "phone_writer_taken") to Problem.SESSION,
            ApiResult.Failed(401, "bad_writer_proof") to Problem.SESSION,
            ApiResult.Failed(0, "no_writer_proof") to Problem.NOT_SEALED,
        )
        for ((no, problem) in reasons) {
            val s = session()
            server.refuse = no
            s.save(text)
            assertEquals(Step.Editing(problem), s.step.value)
            val before = server.sent.last()
            s.save(text)
            assertEquals(before.substringBefore('#'), server.sent.last().substringBefore('#'))
            assert(before != server.sent.last())
        }
    }

    @Test fun `a taken name is not used again`() {
        server.refuse = ApiResult.Failed(409, "uid_conflict")
        val s = session()
        s.save(text)
        assertEquals(Step.Editing(Problem.NOT_SAVED), s.step.value)
        server.refuse = null
        s.save(text)
        assertEquals("PUT new2.ics text#2", server.sent.last())
    }

    @Test fun `only the person's own live calendars can be changed`() {
        assertNull(calendar("c").editLock())
        assertEquals(EditLock.GONE, null.editLock())
        assertEquals(EditLock.GONE, calendar("c", archived = true).editLock())
        assertEquals(EditLock.SHARED, calendar("c", role = "editor").editLock())
        assertEquals(EditLock.SHARED, calendar("c", kind = "group").editLock())
        assertEquals(EditLock.SUBSCRIBED, calendar("c").copy(subscribed = true).editLock())
    }

    @Test fun `what can't be kept isn't sent`() {
        val s = session()
        var kept: EditSession.Kept? = null
        s.keep = { kept = s.kept(); false }
        s.save(text)
        assertEquals(Step.Editing(Problem.NOT_KEPT), s.step.value)
        assertEquals(emptyList<String>(), server.sent)
        // It was asked with what was about to be sent.
        assertEquals("new1.ics" to "text#1", kept!!.name to String(kept.sent!!.attempt.sealed!!))
        assertNull(s.kept().sent)
        s.keep = { true }
        s.save(text)
        assertEquals(Step.Saved, s.step.value)
        assertEquals(listOf("PUT new1.ics text#2"), server.sent)
    }

    /** As after the app was ended during a save. */
    private fun goneOn(from: EditSession.Kept) = EditSession(server, sealer, "cal", from.base, { "${server.feed.size}" }, { "new${++names}.ics" }, from.name)
        .also { from.sent!!.let { s -> it.resume(s.edit, s.attempt) } }

    @Test fun `a try from before the app ended is looked up, not sent again`() {
        for (arrived in listOf(true, false)) {
            server.sent.clear()
            val s = session()
            var kept: EditSession.Kept? = null
            s.keep = { kept = s.kept(); true }
            server.losesAnswer = arrived
            server.losesRequest = !arrived
            s.save(text)
            server.losesAnswer = false
            server.losesRequest = false
            val next = goneOn(kept!!)
            assertEquals(Step.Unknown, next.step.value)
            assertEquals(1, server.sent.size)
            next.check()
            assertEquals(1, server.sent.size)
            if (arrived) {
                assertEquals(Step.Saved, next.step.value)
            } else {
                assertEquals(Step.Editing(Problem.NOT_SAVED), next.step.value)
                next.save(text)
                assertEquals(Step.Saved, next.step.value)
                assertEquals("the same bytes under the same name", server.sent[0], server.sent[1])
            }
        }
        assertEquals(2, server.entries.size)
    }
}
