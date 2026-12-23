package org.kysecurity.calendar.core.session

import androidx.work.ListenableWorker
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.SyncApi
import org.kysecurity.calendar.sync.SyncScheduling
import java.net.InetAddress
import java.net.InetSocketAddress

/** What keeps a session, what pauses it, and the only two things that delete data. */
class SessionKeeperTest {
    private val hour = 60L * 60 * 1000
    private var now = 100 * hour
    private val sessionFile = MemoryFile()
    private val logoutFile = MemoryFile()
    private val endingMark = MemoryMark()
    private var data: String? = "synced"
    private var wipeFails = false
    private var logoutWorks = true
    private val loggedOut = mutableListOf<String>()

    private val answers = mutableMapOf<String, Pair<Int, String>>()
    private val asked = mutableListOf<String>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { ex ->
            val route = ex.requestURI.path.substringAfterLast('/')
            synchronized(asked) { asked += route }
            val (status, body) = answers.getValue(route)
            ex.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.length.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        start()
    }
    private val http = HttpSyncApi.clientBuilder().build()

    private fun keeper() = SessionKeeper(
        ORIGIN, sessionFile, logoutFile, endingMark,
        data = { if (wipeFails) error("busy") else data = null },
        logout = { logoutWorks.also { ok -> if (ok) loggedOut += it } },
    ) { now }

    private var keeper = keeper()

    private fun api(k: SessionKeeper = keeper): SyncApi =
        k.checked(HttpSyncApi("http://127.0.0.1:${server.address.port}", http, { k.current()?.token }, { _, _ -> null }))

    private fun session(token: String = "t1", user: String = "u1") = HostedSession(ORIGIN, token, user, "o1", "s-$user")

    @AfterEach
    fun stop() = server.stop(0)

    private fun both(answer: Pair<Int, String>) {
        answers["calendars"] = answer
        answers["wraps"] = answer
    }

    private val ok = 200 to """{"calendars":[],"calendar_wraps":[]}"""
    private val revoked = 401 to """{"error":"Session revoked","code":"session_revoked"}"""

    private val refused = 401 to """{"error":"Authentication required"}"""
    private val paused = SessionState.Paused(expired = false, refused = true)

    private fun assertKept(what: Any) {
        assertEquals("synced", data, "data was deleted on $what")
        assertNotNull(sessionFile.bytes, "the session was deleted on $what")
    }

    @Test
    fun `nothing but a confirmed revocation deletes data`() {
        keeper.signedIn(session())
        for (answer in listOf(
            401 to "", 401 to "<html>session_revoked</html>", 401 to "{}", 401 to """{"error":{"code":"session_revoked"}}""",
            403 to """{"code":"session_revoked"}""", 403 to """{"code":"device_revoked"}""", 403 to "",
            404 to "", 410 to """{"code":"session_revoked"}""", 429 to "", 500 to """{"code":"session_revoked"}""", 502 to "<html>", 503 to "",
            200 to "<html>", 200 to "{}", 200 to """{"code":"session_revoked"}""", 302 to "",
        )) {
            both(answer)
            repeat(3) { api().calendars() }
            assertKept(answer)
            assertEquals(SessionState.Active, keeper.state.value, "$answer")
            assertNotNull(keeper.current())
        }
    }

    @Test
    fun `one route saying revoked is not enough`() {
        keeper.signedIn(session())
        answers["calendars"] = revoked
        for (second in listOf(503 to "", 401 to "", 403 to """{"code":"session_revoked"}""", refused)) {
            answers["wraps"] = second
            api().calendars()
            assertKept(second)
            assertEquals(paused, keeper.state.value, "$second")
        }
        answers["wraps"] = ok
        api().calendars()
        assertEquals(SessionState.Active, keeper.state.value, "the second route accepted the session")
    }

    @Test
    fun `the server's own plain 401 pauses at once and the next accepted answer ends it`() {
        keeper.signedIn(session())
        both(refused)
        api().calendars()
        assertKept("a refusal")
        assertEquals(paused, keeper.state.value)
        assertEquals("t1", keeper.current()?.token, "a refused session stopped asking")
        both(503 to "")
        api().calendars()
        assertEquals(paused, keeper.state.value, "an outage lifted the refusal")
        keeper = keeper()
        assertEquals(paused, keeper.load(), "forgotten at restart")
        both(ok)
        api().calendars()
        assertEquals(SessionState.Active, keeper.state.value)
        assertEquals(SessionState.Active, keeper().load(), "the answer that ended it wasn't kept")
    }

    @Test
    fun `a revocation both routes confirm removes the data and the session`() {
        keeper.signedIn(session())
        both(revoked)
        assertEquals(ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT), api().calendars())
        assertEquals(listOf("calendars", "wraps"), asked)
        assertNull(data)
        assertNull(sessionFile.bytes)
        assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
        assertNull(keeper.current())
    }

    @Test
    fun `an answer to an earlier session never ends the current one`() {
        keeper.signedIn(session("old"))
        both(revoked)
        val inner = HttpSyncApi("http://127.0.0.1:${server.address.port}", http, { "old" }, { _, _ -> null })
        val racing = keeper.checked(object : SyncApi by inner {
            override fun wraps() = inner.wraps().also { keeper.signedIn(session("new")) }
        })
        racing.calendars()
        assertKept("a stale answer")
        assertEquals("new", keeper.current()!!.token)
    }

    @Test
    fun `an expired session keeps the data and waits for a new sign-in`() {
        keeper.signedIn(session())
        both(401 to """{"code":"session_expired"}""")
        api().calendars()
        assertKept("expiry")
        assertEquals(SessionState.Paused(expired = true), keeper.state.value)
        assertNull(keeper.current(), "an expired token is still used")
        keeper = keeper()
        assertEquals(SessionState.Paused(expired = true), keeper.load(), "forgotten at restart")
        keeper.signedIn(session("t2"))
        assertEquals(SessionState.Active, keeper.state.value)
        assertEquals("synced", data)
    }

    @Test
    fun `an outage pauses access after 24 hours and ends when the server answers`() {
        keeper.signedIn(session())
        both(503 to "")
        now += 24 * hour
        api().calendars()
        assertEquals(SessionState.Active, keeper.state.value, "paused within 24 hours")
        now += 1
        api().calendars()
        assertEquals(SessionState.Paused(expired = false), keeper.state.value)
        assertKept("an outage")
        assertNotNull(keeper.current(), "a paused session stopped trying")
        assertEquals(SessionState.Paused(expired = false), keeper().load(), "a restart lifted the pause")
        both(ok)
        api().calendars()
        assertEquals(SessionState.Active, keeper.state.value)
        assertEquals(SessionState.Active, keeper().load(), "the confirmation wasn't kept")
    }

    @Test
    fun `no network at all is an outage, not an end`() {
        keeper.signedIn(session())
        val offline = api()
        server.stop(0)
        now += 25 * hour
        assertEquals(ApiResult.Unreachable, offline.calendars())
        assertEquals(SessionState.Paused(expired = false), keeper.state.value)
        assertKept("no network")
    }

    @Test
    fun `a clock set back pauses access`() {
        keeper.signedIn(session())
        now -= hour
        assertEquals(SessionState.Paused(expired = false), keeper.load())
        assertKept("a clock change")
    }

    @Test
    fun `signing out offline removes the data now and tells the server later`() {
        logoutWorks = false
        keeper.signedIn(session())
        assertEquals(SignOut.UNFINISHED, keeper.signOut())
        assertNull(data)
        assertNull(sessionFile.bytes)
        assertEquals(SessionState.SignedOut(), keeper.state.value)
        assertTrue(loggedOut.isEmpty())
        logoutWorks = true
        assertTrue(keeper().flushLogouts())
        assertEquals(listOf("t1"), loggedOut)
        assertNull(logoutFile.bytes)
    }

    @Test
    fun `a sign-out the server never hears of is dropped after the token's own life`() {
        logoutWorks = false
        keeper.signedIn(session())
        keeper.signOut()
        now += 30 * 24 * hour
        assertFalse(keeper.flushLogouts())
        now += 1
        assertTrue(keeper.flushLogouts())
        assertNull(logoutFile.bytes)
    }

    @Test
    fun `a sign-out cut short is finished at the next start`() {
        keeper.signedIn(session())
        wipeFails = true
        keeper.signOut()
        assertEquals(SessionState.Ending, keeper.state.value)
        assertNull(keeper.current(), "a session being ended is still used")
        assertNotNull(sessionFile.bytes)
        keeper = keeper()
        assertEquals(SessionState.Ending, keeper.load(), "a restart brought the session back")
        wipeFails = false
        assertEquals(SessionState.SignedOut(), keeper.load())
        assertNull(data)
        assertNull(sessionFile.bytes)
    }

    @Test
    fun `a sign-out that can't be recorded doesn't start`() {
        keeper.signedIn(session())
        endingMark.setFails = true
        wipeFails = true
        assertEquals(SignOut.NOT_STARTED, keeper.signOut())
        assertEquals(SessionState.Active, keeper.state.value)
        assertEquals("t1", keeper.current()?.token)
        assertKept("a sign-out that didn't start")
        assertTrue(loggedOut.isEmpty())
        assertEquals(SessionState.Active, keeper().load())
    }

    @Test
    fun `a recorded sign-out never comes back, whatever fails after it`() {
        keeper.signedIn(session())
        wipeFails = true
        logoutWorks = false
        sessionFile.writeFails = true
        logoutFile.writeFails = true
        assertEquals(SignOut.UNFINISHED, keeper.signOut())
        for (unreadable in listOf(false, true)) {
            sessionFile.readFails = unreadable
            keeper = keeper()
            assertEquals(SessionState.Ending, keeper.load(), "unreadable: $unreadable")
            assertNull(keeper.current())
        }
        wipeFails = false
        sessionFile.readFails = false
        keeper = keeper()
        assertEquals(SessionState.Ending, keeper.load(), "the only record of the token was deleted")
        assertNull(data)
        logoutWorks = true
        assertTrue(keeper.flushLogouts())
        assertEquals(listOf("t1"), loggedOut)
        assertEquals(SessionState.SignedOut(), keeper.state.value)
        assertNull(sessionFile.bytes)
        assertFalse(endingMark.set)
    }

    @Test
    fun `a revocation that can't be recorded still deletes`() {
        keeper.signedIn(session())
        endingMark.setFails = true
        both(revoked)
        api().calendars()
        assertNull(data)
        assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
        assertNull(logoutFile.bytes, "a token the server ended was queued")
    }

    @Test
    fun `a new sign-in keeps the earlier token until the server has ended it`() {
        keeper.signedIn(session("old"))
        logoutFile.writeFails = true
        logoutWorks = false
        keeper.signedIn(session("new"))
        assertFalse(keeper.flushLogouts())
        both(ok)
        now += hour
        api().calendars() // an accepted answer rewrites the session
        keeper = keeper()
        assertFalse(keeper.flushLogouts(), "a worker that starts the app doesn't see the waiting token")
        assertEquals("new", keeper.current()?.token)
        logoutWorks = true
        assertTrue(keeper.flushLogouts())
        assertEquals(listOf("old"), loggedOut)
        assertEquals(SessionState.Active, keeper.state.value)
        assertTrue(keeper().flushLogouts())
        assertEquals(listOf("old"), loggedOut, "asked again after a restart")
    }

    @Test
    fun `signing out also ends an earlier token still waiting`() {
        logoutWorks = false
        keeper.signedIn(session("old"))
        keeper.signedIn(session("new"))
        assertEquals(SignOut.UNFINISHED, keeper.signOut())
        assertNull(sessionFile.bytes)
        logoutWorks = true
        assertTrue(keeper().flushLogouts())
        assertEquals(listOf("old", "new"), loggedOut)
    }

    @Test
    fun `an earlier token is dropped after its own life`() {
        logoutWorks = false
        keeper.signedIn(session("old"))
        keeper.signedIn(session("new"))
        now += 30 * 24 * hour
        assertFalse(keeper.flushLogouts())
        now += 1
        assertTrue(keeper.flushLogouts())
        assertFalse("old" in sessionFile.bytes!!.decodeToString())
        assertTrue(loggedOut.isEmpty())
    }

    @Test
    fun `the worker keeps trying for as long as a token waits`() {
        logoutWorks = false
        keeper.signedIn(session())
        keeper.signOut()
        keeper = keeper() // the worker may start the app
        repeat(20) { assertEquals(ListenableWorker.Result.retry(), SyncScheduling.logoutResult(keeper), "run $it") }
        logoutWorks = true
        assertEquals(ListenableWorker.Result.success(), SyncScheduling.logoutResult(keeper))
        assertEquals(listOf("t1"), loggedOut)
    }

    @Test
    fun `an unreadable session deletes nothing until the person signs out`() {
        keeper.signedIn(session())
        sessionFile.readFails = true
        keeper = keeper()
        assertEquals(SessionState.Unreadable, keeper.load())
        assertKept("an unreadable session")
        assertEquals(SignInFailure.OTHER_ACCOUNT, runCatching { keeper.signedIn(session("t2", "u2")) }.exceptionOrNull().let { (it as SignInException).failure })
        assertKept("a sign-in over an unreadable session")
        sessionFile.readFails = false
        assertEquals(SessionState.Active, keeper.load(), "it isn't read again")
        sessionFile.readFails = true
        keeper = keeper()
        keeper.load()
        keeper.signOut()
        assertNull(data)
        assertNull(sessionFile.bytes)
    }

    @Test
    fun `a session for another server is never used`() {
        sessionFile.bytes = SavedSession(HostedSession("https://calendar.krotri.app", "prod", "u", "o", "s"), now).encode()
        assertEquals(SessionState.Unreadable, keeper.load())
        assertNull(keeper.current())
        assertKept("another build's session")
    }

    @Test
    fun `a store name says nothing about the account and differs per account`() {
        val names = listOf(session(), session("t2"), session(user = "u2")).map { it.storeId }
        assertEquals(names[0], names[1])
        assertTrue(names[0] != names[2] && names.all { Regex("[0-9a-f]{32}").matches(it) }, "$names")
    }
}
