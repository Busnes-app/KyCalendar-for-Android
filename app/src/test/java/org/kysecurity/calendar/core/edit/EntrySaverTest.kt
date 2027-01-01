package org.kysecurity.calendar.core.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.Change
import org.kysecurity.calendar.core.sync.ChangesPage
import org.kysecurity.calendar.core.sync.FakeApi
import org.kysecurity.calendar.core.sync.ServerObject
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.core.sync.Written

/** Version tags as the server makes them. */
internal val V1 = "1".repeat(64)
internal val V2 = "2".repeat(64)
internal val V3 = "3".repeat(64)

class EntrySaverTest {
    private val mine = "mine".toByteArray()
    private val missing = ApiResult.Failed(404, "not_found")
    private val new = Attempt("cal", "e.ics", null, null, "{}".toByteArray(), mine, "t0")
    private val change = Attempt("cal", "e.ics", V1, 1, "{}".toByteArray(), mine, "t0")
    private val deletion = Attempt("cal", "e.ics", V1, 1, null, null, "t0")

    private fun there(etag: String, sealed: String) =
        ApiResult.Ok(ServerObject("cal", "e.ics", etag, 1, "", sealed.toByteArray(), uid = "e", component = "VEVENT", workerKeys = emptyList()))

    private fun page(vararg changes: Change, token: String = "t1", more: Boolean = false) =
        ApiResult.Ok(ChangesPage(changes.toList(), token, more))

    /** A server with fixed answers that counts what is sent to it. */
    private class Server(
        val write: ApiResult<Unit> = ApiResult.Unreachable,
        val entry: ApiResult<ServerObject> = ApiResult.Unreachable,
        val feed: (String?) -> ApiResult<ChangesPage> = { ApiResult.Unreachable },
    ) : SyncApi by FakeApi() {
        var sent = 0
        override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<Written> {
            sent++
            return when (write) {
                is ApiResult.Ok -> ApiResult.Ok(Written(V2, 2))
                is ApiResult.Failed -> write
                is ApiResult.Unreachable -> write
            }
        }
        override fun deleteObject(calendar: String, name: String, ifMatch: String?, partsVersion: Long?): ApiResult<Unit> = write.also { sent++ }
        override fun getObject(calendar: String, name: String) = entry
        override fun changes(calendar: String, syncToken: String?) = feed(syncToken)
    }

    private fun send(attempt: Attempt, server: Server): Outcome = EntrySaver(server).send(attempt).also { assertEquals(1, server.sent) }

    @Test fun `an accepted write is done`() {
        for (a in listOf(new, change)) assertEquals(Outcome.Done(Written(V2, 2)), send(a, Server(ApiResult.Ok(Unit))))
        assertEquals(Outcome.Done(null), send(deletion, Server(ApiResult.Ok(Unit))))
    }

    @Test fun `a lost answer is looked up and never sent again by itself`() {
        for (lost in listOf(ApiResult.Unreachable, ApiResult.Failed(503, null), ApiResult.Failed(200, "bad_response"), ApiResult.Failed(412, "conflict"))) {
            assertEquals(Outcome.Done(Written(V2, 1)), send(new, Server(lost, there(V2, "mine"))))
            assertEquals(Outcome.Done(Written(V2, 1)), send(change, Server(lost, there(V2, "mine"))))
            assertEquals(Outcome.NotSaved, send(change, Server(lost, there(V1, "old"))))
            assertEquals(Outcome.NotSaved, send(deletion, Server(lost, there(V1, "old"))))
            assertEquals(Outcome.Unknown, send(change, Server(lost)))
        }
    }

    @Test fun `another version is a conflict for a save and for a deletion`() {
        val theirs = there(V3, "theirs")
        for (a in listOf(new, change, deletion)) assertEquals(Outcome.Conflict(theirs.value), send(a, Server(ApiResult.Failed(412, "conflict"), theirs)))
    }

    @Test fun `a missing entry was deleted elsewhere, and that is what a deletion wanted`() {
        assertEquals(Outcome.DeletedElsewhere, send(change, Server(ApiResult.Failed(412, "conflict"), missing) { page() }))
        assertEquals(Outcome.DeletedElsewhere, send(change, Server(ApiResult.Unreachable, missing) { ApiResult.Failed(410, "sync_token_expired") }))
        assertEquals(Outcome.Done(null), send(deletion, Server(missing, missing) { page() }))
    }

    @Test fun `a new entry that never arrived differs from one saved and then deleted`() {
        val other = Change(1, "other.ics", true)
        assertEquals(Outcome.NotSaved, send(new, Server(entry = missing) { page(other) }))
        assertEquals(Outcome.DeletedElsewhere, send(new, Server(entry = missing) { page(Change(1, "e.ics", false), Change(2, "e.ics", true), other) }))
        // It arrived between the two questions.
        assertEquals(Outcome.Unknown, send(new, Server(entry = missing) { page(Change(1, "e.ics", false)) }))
    }

    @Test fun `the feed is read from the token before the first try to its end`() {
        val asked = mutableListOf<String?>()
        val server = Server(entry = missing) {
            asked += it
            if (it == "t0") page(Change(1, "other.ics", false), token = "t1", more = true) else page(Change(2, "e.ics", true), token = "t2")
        }
        assertEquals(Outcome.DeletedElsewhere, send(new, server))
        assertEquals(listOf<String?>("t0", "t1"), asked)
        // One that never ends proves nothing.
        assertEquals(Outcome.Unknown, send(new, Server(entry = missing) { page(Change(1, "other.ics", false), token = "t1", more = true) }))
        assertEquals(Outcome.Unknown, send(new, Server(entry = missing) { page(token = "t1", more = true) }))
    }

    @Test fun `without a feed that goes back far enough only the person decides`() {
        assertEquals(Outcome.CannotTell, send(new, Server(entry = missing) { ApiResult.Failed(410, "sync_token_expired") }))
        val noToken = Attempt("cal", "e.ics", null, null, "{}".toByteArray(), mine, null)
        assertEquals(Outcome.CannotTell, send(noToken, Server(entry = missing) { page() }))
        assertEquals(Outcome.Unknown, send(new, Server(entry = missing)))
    }

    @Test fun `a calendar that is gone is not a deleted entry, and a proxy's 404 is neither`() {
        for (a in listOf(new, change, deletion)) {
            assertEquals(Outcome.CalendarGone, send(a, Server(missing, missing) { missing }))
            assertEquals(Outcome.Unknown, send(a, Server(ApiResult.Failed(404, null), ApiResult.Failed(404, null)) { page() }))
            assertEquals(Outcome.Unknown, send(a, Server(missing, missing) { ApiResult.Failed(404, null) }))
        }
    }

    @Test fun `a refusal is told with its reason`() {
        assertEquals(Outcome.KeysChanged, send(change, Server(ApiResult.Failed(409, "rotate_required"))))
        for (no in listOf(ApiResult.Failed(409, "uid_conflict"), ApiResult.Failed(403, "read_only"), ApiResult.Failed(413, "too_large"), ApiResult.Failed(401, "refused"), ApiResult.Failed(0, "no_writer_proof"))) {
            assertEquals(Outcome.Refused(no.status, no.code), send(change, Server(no)))
        }
    }

    @Test fun `a refusal says nothing about an earlier try without an answer`() {
        val again = change.unanswered()
        for (no in listOf(ApiResult.Failed(409, "rotate_required"), ApiResult.Failed(429, null))) {
            assertEquals(Outcome.Done(Written(V2, 1)), send(again, Server(no, there(V2, "mine"))))
            assertEquals(Outcome.Unknown, send(again, Server(no)))
        }
        assertEquals(Outcome.KeysChanged, send(again, Server(ApiResult.Failed(409, "rotate_required"), there(V1, "old"))))
    }

    @Test fun `an attempt is a whole save or a deletion of a named version`() {
        assertThrows(IllegalArgumentException::class.java) { Attempt("cal", "e.ics", null, null, null, null, "t0") }
        assertThrows(IllegalArgumentException::class.java) { Attempt("cal", "e.ics", V1, 1, mine, null, "t0") }
        assertThrows(IllegalArgumentException::class.java) { Attempt("cal", "e.ics", V1, null, mine, mine, "t0") }
        assertTrue(deletion.deletion && !new.deletion)
    }
}
