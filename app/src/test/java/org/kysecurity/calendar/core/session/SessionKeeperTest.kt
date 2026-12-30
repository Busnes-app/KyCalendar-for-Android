package org.kysecurity.calendar.core.session

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.HttpSyncApi
import org.kysecurity.calendar.core.sync.ProofSource
import org.kysecurity.calendar.core.sync.SyncApi
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What keeps a session, what pauses it, and the only two things that delete data. */
class SessionKeeperTest {
    private val hour = 60L * 60 * 1000

    /** The wall clock; the person can set it. [pass] moves both clocks, as time does. */
    private var now = 100 * hour
    private var elapsed = 7 * hour
    private var boot = 3
    private val sessionFile = MemoryFile()
    private val endingMark = MemoryMark()
    private val account = MemoryMark()
    private val pausedMark = MemoryMark()
    private val removedMark = MemoryMark()
    private var data: String? = "synced"
    private var wipeFails = false
    private val wiped = mutableListOf<String>()

    /** The server's side of a sign-out: true once it has ended the token. */
    private var logout: (String) -> Boolean = { true }
    private val loggedOut = mutableListOf<String>()
    private val offline: (String) -> Boolean = { throw java.io.IOException("no network") }

    private val answers = mutableMapOf<String, Pair<Int, String>>()
    private val asked = mutableListOf<String>()

    /** Runs before the server answers. */
    @Volatile
    private var whileAsked: () -> Unit = {}
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { ex ->
            val route = ex.requestURI.path.substringAfterLast('/')
            synchronized(asked) { asked += route }
            whileAsked()
            val (status, body) = answers.getValue(route)
            ex.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.length.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        start()
    }
    private val http = HttpSyncApi.clientBuilder().build()

    /** Whose keys went; null is everybody's. */
    private val keysDropped = mutableListOf<String?>()
    private val floorKept = mutableListOf<Boolean>()

    private fun keeper() = SessionKeeper(
        ORIGIN, sessionFile, endingMark, account, pausedMark, removedMark,
        data = localData(
            any = { data != null },
            wipeAll = { if (wipeFails) error("busy") else { data = null; wiped += "all" } },
            dropKeys = { if (wipeFails) error("busy") else keysDropped += it },
            onWipe = { floorKept += it },
        ) { store -> if (wipeFails) error("busy") else { data = null; wiped += store } },
        logout = { token -> logout(token).also { ok -> if (ok) loggedOut += token } },
        generation = Generation(waitMs = 300),
        tellLimitMs = 300,
    ) { PhoneTime(now, elapsed, boot) }

    private fun pass(ms: Long) {
        now += ms
        elapsed += ms
    }

    /** Starts the phone again, [away] later by the clock it then has. */
    private fun restartPhone(away: Long) {
        now += away
        elapsed = 1_000
        boot++
        keeper = keeper()
    }

    private var keeper = keeper()

    private fun api(k: SessionKeeper = keeper): SyncApi =
        k.checked(HttpSyncApi("http://127.0.0.1:${server.address.port}", http, { k.current()?.token }, ProofSource.NONE))

    private fun session(token: String = "t1", user: String = "u1") = HostedSession(ORIGIN, token, user, "o1", "s-$user")

    @AfterEach
    fun stop() = server.stop(0)

    private fun both(answer: Pair<Int, String>) {
        answers["calendars"] = answer
        answers["wraps"] = answer
    }

    private val ok = 200 to """{"calendars":[],"calendar_wraps":[]}"""
    private val revoked = 401 to """{"error":"Account revoked","code":"account_revoked"}"""
    private val phoneRemoved = 401 to """{"error":"Device revoked","code":"device_revoked"}"""
    private val verdicts = listOf(revoked, phoneRemoved)
    private val signedOutThere = 401 to """{"error":"Session revoked","code":"session_revoked"}"""

    private val refused = 401 to """{"error":"Authentication required"}"""
    private val paused = SessionState.Paused(expired = false, refused = true)

    private fun assertKept(what: Any) {
        assertEquals("synced", data, "data was deleted on $what")
        assertNotNull(sessionFile.bytes, "the session was deleted on $what")
    }

    @Test
    fun `the account's keys are stored for the new sign-in before its session`() {
        val seen = mutableListOf<Pair<String, ByteArray?>>()
        keeper.signedIn(session(), keep = { seen += it to sessionFile.bytes }) { true }
        assertEquals(keeper.shown()!!.id, seen.single().first)
        assertNull(seen.single().second)
        assertThrows(IllegalStateException::class.java) { keeper.signedIn(session("t2"), keep = { error("full") }) { true } }
        assertEquals("t1", keeper.current()?.token)
        // Refused before anything is stored.
        assertThrows(SignInException::class.java) { keeper.signedIn(session("t3", "u2"), keep = { seen += it to null }) { true } }
        assertThrows(SignInException::class.java) { keeper.signedIn(session("t3"), keep = { seen += it to null }) { false } }
        assertEquals(1, seen.size)
    }

    @Test
    fun `only the person's own sign-out lets go of what was verified`() {
        keeper.signedIn(session())
        both(verdicts.first())
        api().calendars()
        assertEquals(listOf(true), floorKept)
        keeper.signedIn(session())
        keeper.signOut()
        assertEquals(listOf(true, false), floorKept)
    }

    @Test
    fun `a confirmed revocation finished after a restart keeps what was verified too`() {
        keeper.signedIn(session())
        both(verdicts.first())
        wipeFails = true
        api().calendars()
        wipeFails = false
        floorKept.clear()
        keeper = keeper()
        keeper.load()
        assertEquals(listOf(true), floorKept)
    }

    @Test
    fun `keys never outlive their session`() {
        val session = session()
        // A start without a session looks for leftovers.
        keeper.load()
        assertEquals(listOf(null), keysDropped)
        keysDropped.clear()
        keeper.signedIn(session)
        assertEquals(emptyList<String?>(), keysDropped)
        keeper.undo(session)
        assertEquals(listOf<String?>(session.storeId), keysDropped, "another account's keys went too")
        assertEquals("synced", data)
        // Left by a sign-in that was cut short.
        keeper = keeper()
        keeper.load()
        assertEquals(listOf(session.storeId, null), keysDropped)
        keeper.signedIn(session("t2"))
        keeper = keeper()
        keeper.load()
        assertEquals(listOf(session.storeId, null), keysDropped)
    }

    @Test
    fun `calendars are shown only while the sign-in is active`() {
        assertNull(keeper.shown())
        keeper.signedIn(session())
        assertEquals("t1", keeper.shown()?.session?.token)
        pass(SessionKeeper.GRACE_MS + 1)
        keeper = keeper()
        keeper.load()
        assertNull(keeper.shown())
        assertEquals("t1", keeper.current()?.token)
    }

    @Test
    fun `reminders ring for a phone that is offline or restarted but not for a sign-in that ended`() {
        assertNull(keeper.reminding())
        val session = session()
        keeper.signedIn(session)
        assertEquals(session.storeId, keeper.reminding())
        pass(SessionKeeper.GRACE_MS + 1)
        assertEquals(session.storeId, keeper.reminding())
        restartPhone(hour)
        assertEquals(session.storeId, keeper.reminding(), "asked before anything else loaded the session")
        val ends = listOf(refused, signedOutThere, 403 to """{"error":"x","code":"org_not_active"}""", 401 to """{"error":"x","code":"session_expired"}""")
        for (end in ends) {
            keeper.signedIn(session("t-$end"))
            both(end)
            api().calendars()
            assertNull(keeper.reminding(), "$end")
            assertNull(keeper().reminding(), "$end, after a restart")
        }
        keeper.signedIn(session("t3"))
        wipeFails = true
        keeper.signOut()
        assertNull(keeper.reminding(), "while the sign-out isn't finished")
        wipeFails = false
        keeper.load()
        assertNull(keeper.reminding())
    }

    @Test
    fun `nothing but a confirmed revocation deletes data`() {
        keeper.signedIn(session())
        for (answer in listOf(
            401 to "", 401 to "<html>account_revoked</html>", 401 to "{}", 401 to """{"error":{"code":"account_revoked"}}""",
            403 to """{"code":"account_revoked"}""", 403 to """{"code":"device_revoked"}""", 403 to "",
            404 to "", 410 to """{"code":"account_revoked"}""", 429 to "", 500 to """{"code":"account_revoked"}""", 502 to "<html>", 503 to "",
            200 to "<html>", 200 to "{}", 200 to """{"code":"account_revoked"}""", 302 to "",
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
        for (first in verdicts) {
            answers["calendars"] = first
            for (second in listOf(
                503 to "", 401 to "", 403 to """{"code":"account_revoked"}""", 403 to """{"code":"device_revoked"}""",
                refused, signedOutThere, 401 to """{"code":"session_expired"}""", verdicts.first { it != first },
            )) {
                answers["wraps"] = second
                api().calendars()
                assertKept(second)
                assertEquals(paused, keeper.state.value, "$first, then $second")
            }
            answers["wraps"] = ok
            api().calendars()
            assertEquals(SessionState.Active, keeper.state.value, "the second route accepted the session")
        }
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
        for (answer in verdicts) {
            data = "synced"
            asked.clear()
            keeper.signedIn(session())
            both(answer)
            assertEquals(ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT), api().calendars())
            assertEquals(listOf("calendars", "wraps"), asked)
            assertNull(data, "$answer")
            assertNull(sessionFile.bytes)
            assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
            assertNull(keeper.current())
        }
    }

    @Test
    fun `an answer to an earlier session never ends the current one`() {
        keeper.signedIn(session("old"))
        both(revoked)
        val inner = HttpSyncApi("http://127.0.0.1:${server.address.port}", http, { "old" }, ProofSource.NONE)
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
    fun `a session the server ended keeps the data and waits for the same account`() {
        for (alone in listOf(503 to "", refused, revoked, phoneRemoved)) { // the other route says something else
            keeper.signedIn(session())
            answers["calendars"] = signedOutThere
            answers["wraps"] = alone
            api().calendars()
            assertKept(alone)
            assertEquals(paused, keeper.state.value, "$alone")
        }
        both(signedOutThere)
        api().calendars()
        assertKept("a session ended on the server")
        assertEquals(SessionState.Paused(expired = true), keeper.state.value)
        assertNull(keeper.current(), "an ended token is still used")
        keeper = keeper()
        assertEquals(SessionState.Paused(expired = true), keeper.load(), "forgotten at restart")
        assertNotNull(runCatching { keeper.signedIn(session("t3", user = "u2")) }.exceptionOrNull())
        keeper.signedIn(session("t2"))
        assertEquals(SessionState.Active, keeper.state.value)
        assertKept("the next sign-in")
    }

    private fun askAfterEnd() =
        keeper.askAfterEnd { ended -> HttpSyncApi("http://127.0.0.1:${server.address.port}", http, { ended.token }, ProofSource.NONE) }

    private fun endThere(answer: Pair<Int, String> = signedOutThere) {
        keeper.signedIn(session())
        both(answer)
        api().calendars()
        assertEquals(SessionState.Paused(expired = true), keeper.state.value)
        asked.clear()
    }

    @Test
    fun `an ended session is still asked about and a revocation both routes confirm deletes`() {
        for (end in listOf(signedOutThere, 401 to """{"code":"session_expired"}""")) for (answer in verdicts) {
            data = "synced"
            endThere(end)
            restartPhone(away = 99 * 24 * hour)
            keeper.load()
            both(answer)
            askAfterEnd()
            assertEquals(listOf("calendars", "wraps"), asked)
            assertNull(data, "$end, then $answer")
            assertNull(sessionFile.bytes)
            assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
        }
    }

    @Test
    fun `asking about an ended session deletes on nothing else and never ends the pause`() {
        endThere()
        for (answer in listOf(ok, signedOutThere, refused, 401 to "", 401 to """{"code":"session_expired"}""", 403 to """{"error":"x","code":"account_revoked"}""", 403 to """{"error":"x","code":"device_revoked"}""", 403 to """{"error":"x","code":"org_not_active"}""", 503 to "")) {
            both(answer)
            askAfterEnd()
            for (first in verdicts) { // and the second route says something else
                answers["calendars"] = first
                askAfterEnd()
                answers["wraps"] = verdicts.first { it != first }
                askAfterEnd()
                answers["wraps"] = answer
            }
            assertKept(answer)
            assertEquals(SessionState.Paused(expired = true), keeper.state.value, "$answer")
            assertNull(keeper.current(), "an ended token is used again")
        }
    }

    @Test
    fun `after 100 days an ended session is not asked about any more`() {
        endThere()
        both(revoked)
        pass(100 * 24 * hour + 1)
        askAfterEnd()
        assertEquals(emptyList<String>(), asked)
        assertNull(keeper.ended())
        assertKept("100 days")
    }

    @Test
    fun `the 100 days count from the end and not from the last accepted request`() {
        keeper.signedIn(session())
        pass(60 * 24 * hour) // offline all that time
        both(signedOutThere)
        api().calendars()
        pass(60 * 24 * hour)
        keeper = keeper()
        keeper.load()
        assertEquals("t1", keeper.ended()?.token)
    }

    /** An ended session as an older version of the app stored it, [away] after the last accepted request. */
    private fun endedInAnOlderVersion(away: Long) {
        endThere()
        sessionFile.bytes = org.json.JSONObject(sessionFile.bytes!!.decodeToString()).apply { remove("expired_wall_ms") }.toString().toByteArray()
        restartPhone(away)
        both(revoked)
    }

    @Test
    fun `an ended session of an older app version is asked about from now on`() {
        endedInAnOlderVersion(away = 150 * 24 * hour)
        keeper.load()
        askAfterEnd()
        assertNull(data)
        assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
    }

    @Test
    fun `the days of an older app version's ended session start once, as soon as that can be saved`() {
        endedInAnOlderVersion(away = 150 * 24 * hour)
        sessionFile.writeFails = true
        keeper.load()
        assertEquals("t1", keeper.ended()?.token, "for this process")
        assertKept("a failed save")

        pass(60 * 24 * hour)
        sessionFile.writeFails = false
        keeper.load() // the same start of the app saves it later, with the time it began
        restartPhone(away = 41 * 24 * hour)
        keeper.load()
        assertNull(keeper.ended())
        assertKept("100 days")
    }

    @Test
    fun `an answer about an ended session never touches the next sign-in`() {
        endThere()
        both(revoked)
        val inner = HttpSyncApi("http://127.0.0.1:${server.address.port}", http, { "t1" }, ProofSource.NONE)
        keeper.askAfterEnd {
            object : SyncApi by inner {
                override fun wraps() = inner.wraps().also { keeper.signedIn(session("t2")) }
            }
        }
        assertKept("a late answer")
        assertEquals("t2", keeper.current()?.token)
        assertNull(keeper.ended())
    }

    @Test
    fun `an answer about an ended session never touches a newer one that ended meanwhile`() {
        for (early in listOf(true, false)) { // replaced before the first question goes out, or while it is under way
            endThere()
            fun replace() {
                keeper.signedIn(session("t2"))
                both(signedOutThere)
                api().calendars()
                assertEquals("t2", keeper.ended()?.token)
                both(revoked)
            }
            both(revoked)
            val tokens = mutableListOf<String>()
            keeper.askAfterEnd { ended ->
                val inner = HttpSyncApi("http://127.0.0.1:${server.address.port}", http, { ended.token.also { tokens += it } }, ProofSource.NONE)
                if (early) replace()
                object : SyncApi by inner {
                    override fun calendars() = inner.calendars().also { if (!early) replace() }
                }
            }
            assertEquals(listOf("t1", "t1"), tokens)
            assertKept("a late answer")
            assertEquals("t2", keeper.ended()?.token)
        }
    }

    @Test
    fun `a check is due 15 minutes after the last accepted request and only while calendars may be shown`() {
        assertFalse(keeper.isCheckDue(), "nothing read yet")
        keeper.load()
        assertFalse(keeper.isCheckDue(), "signed out")
        keeper.signedIn(session())
        pass(SessionKeeper.CONFIRM_EVERY_MS)
        assertFalse(keeper.isCheckDue())
        pass(1)
        assertTrue(keeper.isCheckDue())
        both(503 to "")
        api().calendars()
        assertTrue(keeper.isCheckDue(), "an outage settled it")
        both(ok)
        api().calendars()
        assertFalse(keeper.isCheckDue(), "confirmed")
        pass(SessionKeeper.CONFIRM_EVERY_MS + 1)
        answers["calendars"] = revoked
        answers["wraps"] = 503 to ""
        api().calendars()
        assertEquals(paused, keeper.state.value)
        assertFalse(keeper.isCheckDue(), "paused: nothing is shown")
    }

    @Test
    fun `the wait for a check ends with the answer or at its limit`() = runBlocking<Unit> {
        keeper.signedIn(session())
        pass(SessionKeeper.CONFIRM_EVERY_MS + 1)
        both(503 to "")
        val unanswered = launch(Dispatchers.IO) { keeper.awaitCheck(limitMs = 300) }
        api().calendars()
        assertTrue(unanswered.isActive, "no answer lifted the cover")
        withTimeout(20_000) { unanswered.join() }
        for (answer in listOf(ok, refused, revoked)) {
            both(answer)
            val waits = launch(Dispatchers.IO) { keeper.awaitCheck(limitMs = 60_000) }
            delay(100)
            assertTrue(waits.isActive, "$answer")
            api().calendars()
            withTimeout(20_000) { waits.join() }
            if (answer == ok) pass(SessionKeeper.CONFIRM_EVERY_MS + 1)
            if (answer == refused) {
                both(ok)
                api().calendars()
                pass(SessionKeeper.CONFIRM_EVERY_MS + 1)
            }
        }
        assertNull(data)
    }

    @Test
    fun `why an account was removed is still said after a restart and until the next sign-in`() {
        keeper.signedIn(session())
        both(revoked)
        api().calendars()
        keeper = keeper()
        assertEquals(SessionState.SignedOut(revoked = true), keeper.load())
        keeper.signedIn(session("t2"))
        assertNull(removedMark.text)
        keeper.signOut()
        keeper = keeper()
        assertEquals(SessionState.SignedOut(), keeper.load())
    }

    @Test
    fun `a reason that couldn't be cleared at the next sign-in goes with its sign-out`() {
        keeper.signedIn(session())
        both(revoked)
        api().calendars()
        removedMark.clearFails = true
        keeper.signedIn(session("t2"))
        removedMark.clearFails = false
        keeper.signOut()
        keeper = keeper()
        assertEquals(SessionState.SignedOut(), keeper.load())
    }

    @Test
    fun `the limit of the wait starts once the session is loaded`() = runBlocking<Unit> {
        keeper.signedIn(session())
        pass(SessionKeeper.CONFIRM_EVERY_MS + 1)
        keeper = keeper()
        val waits = launch(Dispatchers.IO) { keeper.awaitCheck(limitMs = 1_000) }
        delay(1_500)
        assertTrue(waits.isActive, "it ended before the session was loaded")
        keeper.load()
        delay(300)
        assertTrue(waits.isActive, "the time before the load was counted")
        withTimeout(20_000) { waits.join() }
    }

    @Test
    fun `a removal doesn't wait for its reason to be kept`() {
        keeper.signedIn(session())
        removedMark.setFails = true
        both(revoked)
        api().calendars()
        assertNull(data)
        assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
    }

    @Test
    fun `a pause that can't be saved never opens after a restart`() {
        for (answer in listOf(refused, signedOutThere, 403 to """{"error":"x","code":"org_not_active"}""")) {
            sessionFile.writeFails = false
            keeper.signedIn(session())
            sessionFile.writeFails = true
            both(answer)
            api().calendars()
            assertTrue(keeper.state.value is SessionState.Paused, "$answer")
            both(503 to "")
            keeper = keeper()
            assertEquals(SessionState.SignedOut(leftovers = true), keeper.load(), "$answer: the older session opened")
            assertNull(keeper.current())
            assertEquals("synced", data)
        }
        sessionFile.writeFails = false
        keeper.signedIn(session("t2"))
        assertEquals(SessionState.Active, keeper.state.value)
        // Once there is room again, the answer that ends the pause saves the session.
        sessionFile.writeFails = true
        both(refused)
        api().calendars()
        sessionFile.writeFails = false
        both(ok)
        api().calendars()
        assertEquals(SessionState.Active, keeper().load())
    }

    @Test
    fun `an outage pauses access after 24 hours and ends when the server answers`() {
        keeper.signedIn(session())
        both(503 to "")
        pass(24 * hour)
        api().calendars()
        assertEquals(SessionState.Active, keeper.state.value, "paused within 24 hours")
        pass(1)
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
        val api = api()
        server.stop(0)
        pass(25 * hour)
        assertEquals(ApiResult.Unreachable, api.calendars())
        assertEquals(SessionState.Paused(expired = false), keeper.state.value)
        assertKept("no network")
    }

    @Test
    fun `an answer counts from when the server was asked`() {
        keeper.signedIn(session())
        both(ok)
        pass(2 * hour)
        whileAsked = { pass(hour) } // the phone slept before it read the answer
        api().calendars()
        whileAsked = {}
        assertEquals(SessionState.Active, keeper.load())
        pass(23 * hour + 1)
        assertEquals(SessionState.Paused(expired = false), keeper.load())
        assertKept("a day without the server")
    }

    @Test
    fun `setting the clock changes nothing`() {
        keeper.signedIn(session())
        for (moved in listOf(-300 * hour, 700 * hour)) {
            now += moved
            assertEquals(SessionState.Active, keeper.load(), "moved by $moved")
        }
        elapsed += 24 * hour + 1
        now -= 400 * hour
        assertEquals(SessionState.Paused(expired = false), keeper.load(), "a clock set back hid an outage")
        assertKept("a clock change")
    }

    @Test
    fun `a restarted phone opens only once the server accepts the session`() {
        keeper.signedIn(session())
        for (away in listOf(60_000L, -10 * hour, 700 * hour)) {
            restartPhone(away)
            elapsed = 100 * hour // later than the last answer by this clock too, so only the count tells
            assertEquals(SessionState.Paused(expired = false), keeper.load(), "away $away")
            both(503 to "")
            api().calendars()
            assertEquals(SessionState.Paused(expired = false), keeper.state.value, "an outage opened it")
            assertKept("a restart")
            both(ok)
            api().calendars()
            assertEquals(SessionState.Active, keeper.state.value)
            assertEquals(SessionState.Active, keeper().load(), "the answer wasn't kept")
        }
    }

    @Test
    fun `without a boot count time counts only while the app runs`() {
        boot = -5
        keeper.signedIn(session())
        pass(23 * hour)
        assertEquals(SessionState.Active, keeper.load())
        pass(hour + 1)
        assertEquals(SessionState.Paused(expired = false), keeper.load())
        both(ok)
        api().calendars()
        assertEquals(SessionState.Active, keeper.state.value)
        for (unknown in listOf(-6, 4)) { // another process, or a count that works again
            boot = unknown
            keeper = keeper()
            assertEquals(SessionState.Paused(expired = false), keeper.load(), "boot $unknown")
        }
    }

    @Test
    fun `a time that can't be read pauses until the server answers`() {
        keeper.signedIn(session())
        val whole = sessionFile.bytes!!.decodeToString()
        for (field in listOf("confirmed_wall_ms", "confirmed_elapsed_ms", "confirmed_boot")) {
            sessionFile.bytes = org.json.JSONObject(whole).put(field, "x").toString().toByteArray()
            keeper = keeper()
            assertEquals(SessionState.Paused(expired = false), keeper.load(), field)
            both(ok)
            api().calendars()
            assertEquals(SessionState.Active, keeper.state.value, field)
            assertEquals(SessionState.Active, keeper().load(), "$field: the answer wasn't kept")
        }
    }

    @Test
    fun `a suspended organisation pauses at once and deletes nothing`() {
        keeper.signedIn(session())
        both(403 to """{"error":"x","code":"org_not_active"}""")
        repeat(3) { api().calendars() }
        assertKept("a suspended organisation")
        assertEquals(paused.copy(suspended = true), keeper.state.value)
        assertEquals("t1", keeper.current()?.token)
        both(503 to "")
        api().calendars()
        assertEquals(paused.copy(suspended = true), keeper.state.value, "an outage changed the reason")
        assertEquals(paused.copy(suspended = true), keeper().load(), "a restart forgot the reason")
        answers["calendars"] = revoked // not confirmed by the second route
        api().calendars()
        assertKept("one route saying revoked")
        assertEquals(paused, keeper.state.value, "only the server's own word names the organisation")
        both(403 to """{"error":"x","code":"org_not_active"}""")
        api().calendars()
        both(refused)
        api().calendars()
        assertEquals(paused, keeper.state.value, "a plain refusal still named the organisation")
        both(ok)
        api().calendars()
        assertEquals(SessionState.Active, keeper.state.value)
    }

    @Test
    fun `a pause saved by an older version is no suspension`() {
        keeper.signedIn(session())
        both(refused)
        api().calendars()
        val older = org.json.JSONObject(sessionFile.bytes!!.decodeToString()).apply { remove("suspended") }
        sessionFile.bytes = older.toString().toByteArray()
        assertEquals(paused, keeper().load())
    }

    @Test
    fun `signing out tells the server before it deletes`() {
        keeper.signedIn(session())
        var held: String? = null
        logout = { held = data; assertNotNull(endingMark.text); assertEquals(SessionState.SigningOut, keeper.state.value); true }
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals("synced", held, "deleted before the server was told")
        assertEquals(listOf("t1"), loggedOut)
        assertEquals(SessionState.SignedOut(), keeper.state.value)
        assertNull(data)
        assertNull(sessionFile.bytes)
        assertNull(endingMark.text)
    }

    @Test
    fun `signing out offline deletes everything, the token too, and says so`() {
        for (failing in listOf(offline, { _: String -> false })) {
            data = "synced"
            keeper.signedIn(session())
            logout = failing
            assertEquals(SignOut.DONE, keeper.signOut())
            assertNull(data)
            assertNull(sessionFile.bytes, "the token stayed on this device")
            assertEquals(SessionState.SignedOut(untold = true), keeper.state.value)
        }
    }

    @Test
    fun `a server that never answers holds a sign-out up only for its limit`() {
        val release = CountDownLatch(1)
        keeper.signedIn(session())
        logout = { release.await(20, TimeUnit.SECONDS) }
        val started = System.nanoTime()
        assertEquals(SignOut.DONE, keeper.signOut())
        val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        release.countDown()
        assertTrue(took in 250..10_000, "took $took ms")
        assertNull(data)
        assertEquals(SessionState.SignedOut(untold = true), keeper.state.value)
        assertEquals(5_000L, SessionKeeper.TELL_LIMIT_MS)
    }

    @Test
    fun `a second tap while the server is told changes nothing`() {
        val asking = CountDownLatch(1)
        val release = CountDownLatch(1)
        keeper = SessionKeeper(
            ORIGIN, sessionFile, endingMark, account, pausedMark, removedMark, localData { data = null },
            { loggedOut += it; asking.countDown(); release.await(20, TimeUnit.SECONDS) }, tellLimitMs = 20_000,
        ) { PhoneTime(now, elapsed, boot) }
        keeper.signedIn(session())
        val first = thread { keeper.signOut() }
        assertTrue(asking.await(10, TimeUnit.SECONDS))
        assertEquals(SignOut.UNFINISHED, keeper.signOut())
        assertEquals(SessionState.SigningOut, keeper.load())
        assertEquals("synced", data)
        assertNull(keeper.current(), "a session being ended is still used")
        assertEquals(SignInFailure.OTHER_ACCOUNT, runCatching { keeper.signedIn(session("t2")) }.exceptionOrNull().let { (it as SignInException).failure })
        release.countDown()
        first.join()
        assertEquals(listOf("t1"), loggedOut)
        assertEquals(SessionState.SignedOut(), keeper.state.value)
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(listOf("t1"), loggedOut)
    }

    @Test
    fun `a sign-out cut short is finished at the next start without asking the server`() {
        keeper.signedIn(session())
        endingMark.text = markOfStored() // the app stopped while the server was being told
        logout = { error("asked") }
        keeper = keeper()
        assertEquals(SessionState.SignedOut(untold = true), keeper.load())
        assertNull(data)
        assertNull(sessionFile.bytes)
        assertNull(endingMark.text)
        assertTrue(loggedOut.isEmpty())
    }

    @Test
    fun `an ending finished later still says what the server knew`() {
        val ended = SessionState.SignedOut()
        val byServer = SessionState.SignedOut(revoked = true)
        val endings = listOf<Pair<SessionState, () -> Unit>>(
            ended to { keeper.signOut() },
            SessionState.SignedOut(untold = true) to { logout = offline; keeper.signOut() },
            byServer to { both(revoked); api().calendars() },
        )
        for (restart in listOf(false, true)) {
            for ((want, end) in endings) {
                data = "synced"
                logout = { true }
                keeper.signedIn(session())
                wipeFails = true
                end()
                assertEquals(SessionState.Ending, keeper.state.value)
                wipeFails = false
                if (restart) keeper = keeper()
                logout = { error("asked") }
                assertEquals(want, keeper.load(), "restart: $restart")
                assertNull(data)
                assertNull(endingMark.text)
            }
        }
        // A sign-out tapped while a revocation is being finished doesn't hide the revocation.
        both(revoked)
        keeper.signedIn(session())
        wipeFails = true
        api().calendars()
        wipeFails = false
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(byServer, keeper.state.value)
    }

    private fun markOfStored() = SavedSession.decode(sessionFile.bytes!!).let { EndingMark(it.session.storeId, it.id).toString() }

    @Test
    fun `an ending deletes only its own account's files`() {
        keeper.signedIn(session())
        val mark = markOfStored()
        logout = { assertEquals(mark, endingMark.text); true }
        keeper.signOut()
        assertEquals(listOf(session().storeId), wiped)
        // The session went first and the app stopped: the mark alone says whose files are left.
        wiped.clear()
        endingMark.text = mark
        keeper = keeper()
        assertEquals(SessionState.SignedOut(untold = true), keeper.load())
        assertEquals(listOf(session().storeId), wiped)
        // A session nobody can read: the account's name is kept beside it.
        for (named in listOf(true, false)) {
            wiped.clear()
            sessionFile.readFails = false
            keeper.signedIn(session("t2"))
            sessionFile.readFails = true
            if (!named) account.text = ""
            keeper = keeper()
            keeper.load()
            logout = { true }
            // Cut short, and readable again by the next start: the sign-out still counts.
            data = "synced"
            sessionFile.deleteFails = true
            assertEquals(SignOut.UNFINISHED, keeper.signOut())
            sessionFile.deleteFails = false
            sessionFile.readFails = false
            wiped.clear()
            data = "synced"
            keeper = keeper()
            assertEquals(SessionState.SignedOut(untold = true, leftovers = !named), keeper.load())
            assertEquals(if (named) listOf(session().storeId) else emptyList(), wiped)
            assertEquals(if (named) null else "synced", data)
            assertNull(sessionFile.bytes, "signed out either way")
        }
        assertNull(account.text)
    }

    @Test
    fun `data nobody can name stays until the person removes it all`() {
        keeper.signedIn(session())
        assertFalse(keeper.removeAll(), "only while signed out")
        sessionFile.readFails = true
        account.text = null
        keeper = keeper()
        keeper.load()
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals("synced", data)
        sessionFile.readFails = false
        // Still known after a restart, and hidden from another account, whose sign-out leaves it alone.
        keeper = keeper()
        assertEquals(SessionState.SignedOut(leftovers = true), keeper.load())
        keeper.signedIn(session("t2", "u2"))
        assertEquals(emptyList<String>(), wiped)
        keeper.signOut()
        assertEquals(listOf(session(user = "u2").storeId), wiped)

        data = "synced"
        wiped.clear()
        keeper = keeper()
        keeper.load()
        wipeFails = true
        assertFalse(keeper.removeAll())
        assertEquals(SessionState.SignedOut(leftovers = true), keeper.state.value, "offered again")
        wipeFails = false
        assertTrue(keeper.removeAll())
        assertEquals(listOf("all"), wiped)
        assertEquals(SessionState.SignedOut(), keeper.state.value)
    }

    @Test
    fun `a mark about another sign-in ends nothing of this one`() {
        keeper.signedIn(session("old"))
        val old = markOfStored()
        keeper.signedIn(session("new"))
        endingMark.text = old
        keeper = keeper()
        assertEquals(SessionState.Active, keeper.load())
        assertKept("a mark for an earlier sign-in")
        assertNull(endingMark.text)
        // Another account's leftovers go; this account's stay.
        endingMark.text = EndingMark(session(user = "u2").storeId, "0".repeat(32)).toString()
        keeper = keeper()
        assertEquals(SessionState.Active, keeper.load())
        assertEquals(listOf(session(user = "u2").storeId), wiped)
        assertNotNull(sessionFile.bytes)
    }

    @Test
    fun `a mark that can't be read deletes nothing and is read again`() {
        for (text in listOf("", "x")) for (unreadable in listOf(false, true)) {
            val what = "mark '$text', session unreadable: $unreadable"
            data = "synced"
            wiped.clear()
            keeper.signedIn(session())
            val mark = markOfStored()
            endingMark.text = text
            sessionFile.readFails = unreadable
            keeper = keeper()
            repeat(3) { assertEquals(SessionState.Ending, keeper.load(), what) }
            assertNull(keeper.current(), what)
            assertKept(what)
            assertEquals(text, endingMark.text, what)
            assertTrue(runCatching { keeper.signedIn(session("t2", "u2")) }.isFailure, what)
            // Readable again, it ends what it was for.
            endingMark.text = mark
            assertTrue(keeper.load() is SessionState.SignedOut, what)
            assertEquals(listOf(session().storeId), wiped, what)
            sessionFile.readFails = false
        }
        // About another sign-in, it ends nothing.
        data = "synced"
        keeper.signedIn(session())
        endingMark.text = ""
        keeper = keeper()
        assertEquals(SessionState.Ending, keeper.load())
        endingMark.text = EndingMark(session().storeId, "0".repeat(32)).toString()
        assertEquals(SessionState.Active, keeper.load())
        assertKept("a mark for an earlier sign-in")
        // Never readable: the person's own sign-out settles it, for this account alone.
        wiped.clear()
        endingMark.text = "x"
        keeper = keeper()
        keeper.load()
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(listOf(session().storeId), wiped)
        assertNull(endingMark.text)
    }

    @Test
    fun `nobody signs in while an ending is unfinished`() {
        keeper.signedIn(session())
        wipeFails = true
        keeper.signOut()
        for (next in listOf(session("t2"), session("t3", "u2"))) assertTrue(runCatching { keeper.signedIn(next) }.isFailure)
        assertEquals(SessionState.Ending, keeper.state.value)
        assertEquals("t1", SavedSession.decode(sessionFile.bytes!!).session.token)
        wipeFails = false
        keeper.signedIn(session("t3", "u2")) // the clean-up is finished first
        assertNull(data)
        assertEquals("t3", keeper.current()?.token)
        assertNull(endingMark.text)
    }

    @Test
    fun `a deletion that fails is tried again until it works`() {
        keeper.signedIn(session())
        wipeFails = true
        assertEquals(SignOut.UNFINISHED, keeper.signOut())
        assertEquals(SessionState.Ending, keeper.state.value)
        assertNull(keeper.current(), "a session being ended is still used")
        keeper = keeper()
        assertEquals(SessionState.Ending, keeper.load(), "a restart brought the session back")
        wipeFails = false
        assertTrue(keeper.load() is SessionState.SignedOut)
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
        logout = offline
        sessionFile.writeFails = true
        assertEquals(SignOut.UNFINISHED, keeper.signOut())
        for (unreadable in listOf(false, true)) {
            sessionFile.readFails = unreadable
            keeper = keeper()
            assertEquals(SessionState.Ending, keeper.load(), "unreadable: $unreadable")
            assertNull(keeper.current())
        }
        wipeFails = false
        assertEquals(SessionState.SignedOut(untold = true), keeper.load(), "an unreadable token kept the data")
        assertNull(data)
        assertNull(sessionFile.bytes)
        assertNull(endingMark.text)
    }

    @Test
    fun `a revocation deletes nothing before it is on disk and is tried again`() {
        keeper.signedIn(session())
        endingMark.setFails = true
        both(revoked)
        api().calendars()
        assertEquals(SessionState.Ending, keeper.state.value)
        assertEquals("synced", data, "the deletion began without a mark to finish it by")
        assertNull(keeper.current())
        // Stopped here and offline, the stored session must not open.
        both(503 to "")
        val restarted = keeper()
        assertEquals(paused, restarted.load(), "a restart opened a revoked session")
        endingMark.setFails = false
        assertEquals(SessionState.SignedOut(revoked = true), keeper.load())
        assertNull(data)
        assertNull(sessionFile.bytes)
        assertTrue(loggedOut.isEmpty(), "asked to end a token the server had ended")
    }

    @Test
    fun `a revocation on a full disk makes room for its mark`() {
        keeper.signedIn(session())
        sessionFile.writeFails = true
        endingMark.setFails = true
        endingMark.onSet = { if (sessionFile.bytes == null) endingMark.setFails = false }
        both(revoked)
        api().calendars()
        assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
        assertEquals(listOf(session().storeId), wiped)
    }

    @Test
    fun `a pause that can be neither saved nor its old session removed is tried until it can`() {
        for (answer in listOf(refused, signedOutThere, 403 to """{"error":"x","code":"org_not_active"}""")) {
            keeper.signedIn(session())
            sessionFile.writeFails = true
            sessionFile.deleteFails = true
            pausedMark.setFails = true
            both(answer)
            assertEquals(ApiResult.Unreachable, api().calendars(), "$answer: the pass doesn't come back for it")
            assertTrue(keeper.state.value is SessionState.Paused)
            assertEquals(ApiResult.Unreachable, api().calendars(), "$answer: a second pass")
            // Once a mark can be set, the older session starts paused, also without the server.
            pausedMark.setFails = false
            keeper.load()
            both(503 to "")
            val restarted = keeper()
            assertEquals(paused, restarted.load(), "$answer: the older session opened after a restart")
            api(restarted).calendars()
            assertEquals(paused, restarted.state.value, "$answer: an outage opened it")
            both(ok)
            api(restarted).calendars()
            assertEquals(SessionState.Active, restarted.state.value, "$answer: a valid answer didn't open it")
            both(answer)
            sessionFile.deleteFails = false
            sessionFile.writeFails = false
            keeper = keeper() // room again: the pause is saved with the next start
            keeper.load()
            assertTrue(keeper().load() is SessionState.Paused, "$answer")
            assertNull(pausedMark.text, "$answer: the mark outlived the saved pause")
            assertTrue(api().calendars() is ApiResult.Failed, "$answer: still counted as unsaved")
            assertEquals("synced", data)
        }
    }

    @Test
    fun `an ending stopped at any step is finished and never brings the session back`() {
        for (revocation in listOf(false, true)) for (step in 0..12) {
            val what = "revocation: $revocation, stopped at step $step"
            val file = MemoryFile()
            val mark = MemoryMark()
            val name = MemoryMark()
            var stored: String? = "synced"
            var left = Int.MAX_VALUE
            fun step() {
                if (left-- <= 0) throw ThreadDeath() // the app is stopped here
            }
            fun stepping(m: DurableMark) = object : DurableMark {
                override fun read() = m.read()
                override fun set(text: String) = step().also { m.set(text) }.also { step() }
                override fun clear() = step().also { m.clear() }.also { step() }
            }
            val files = object : SealedFile {
                override fun read() = file.read()
                override fun write(bytes: ByteArray) = step().also { file.write(bytes) }
                override fun delete() = step().also { file.delete() }.also { step() }
            }
            fun new(files: SealedFile, mark: DurableMark, name: DurableMark) =
                SessionKeeper(ORIGIN, files, mark, name, MemoryMark(), MemoryMark(), localData { step(); stored = null }, { true }, clock = { PhoneTime(now, elapsed, boot) })
            val dying = new(files, stepping(mark), stepping(name))
            dying.signedIn(session())
            left = step
            both(revoked)
            runCatching { if (revocation) api(dying).calendars() else dying.signOut() }
            left = Int.MAX_VALUE
            val began = mark.text != null || file.bytes == null || stored == null
            val state = new(file, mark, name).load()
            if (began) {
                assertTrue(state is SessionState.SignedOut, "$what: $state")
                assertNull(stored, what)
                assertNull(file.bytes, what)
                assertNull(mark.text, what)
            } else {
                assertEquals(SessionState.Active, state, what)
                assertEquals("synced", stored, what)
            }
        }
    }

    @Test
    fun `a new sign-in ends the earlier token and never keeps it`() {
        keeper.signedIn(session("old"))
        keeper.signedIn(session("new"))
        assertEquals(listOf("old"), loggedOut)
        logout = offline
        keeper.signedIn(session("newer"))
        assertEquals("newer", keeper.current()?.token)
        assertEquals(SessionState.Active, keeper.state.value)
        assertFalse("\"new\"" in sessionFile.bytes!!.decodeToString(), "a replaced token stayed on this device")
        assertEquals("synced", data)
    }

    @Test
    fun `an expired session is signed out without asking the server`() {
        keeper.signedIn(session())
        both(401 to """{"code":"session_expired"}""")
        api().calendars()
        logout = { error("asked") }
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(SessionState.SignedOut(), keeper.state.value)
    }

    @Test
    fun `nothing started before an ending can write after it`() {
        keeper.signedIn(session())
        val generation = keeper.generation
        val before = generation.now
        var written = 0
        generation.commit(before) { written++ }
        logout = { runCatching { generation.commit(before) { written++ } }; true }
        keeper.signOut()
        assertEquals(1, written, "a write went through while the server was told")
        assertTrue(runCatching { generation.commit(before) { written++ } }.exceptionOrNull() is EndedException)
        keeper.signedIn(session("t2"))
        both(revoked)
        val second = generation.now
        api().calendars()
        assertTrue(runCatching { generation.commit(second) { written++ } }.exceptionOrNull() is EndedException)
        assertEquals(1, written)
    }

    @Test
    fun `an ending waits for a write under way, but not for one that hangs`() {
        for ((hangs, waitMs) in listOf(false to 20_000L, true to 200L)) {
            val generation = Generation(waitMs)
            val inside = CountDownLatch(1)
            val release = CountDownLatch(1)
            var over = false
            val writer = thread { generation.commit(0) { inside.countDown(); release.await(20, TimeUnit.SECONDS); over = true } }
            assertTrue(inside.await(10, TimeUnit.SECONDS))
            if (!hangs) thread { Thread.sleep(100); release.countDown() }
            generation.raise()
            assertEquals(!hangs, over)
            assertEquals(!hangs, generation.settled())
            release.countDown()
            writer.join()
            assertTrue(generation.settled())
        }
    }

    @Test
    fun `an ending is over only once no write from before it can come`() {
        fun hanging(end: () -> Unit) {
            val generation = keeper.generation
            val release = CountDownLatch(1)
            val inside = CountDownLatch(1)
            val writer = thread { generation.commit(generation.now) { inside.countDown(); release.await(20, TimeUnit.SECONDS); data = "late" } }
            assertTrue(inside.await(10, TimeUnit.SECONDS))
            end()
            assertNull(data, "the deletion waited for the write")
            release.countDown()
            writer.join()
            assertEquals("late", data)
        }
        keeper.signedIn(session())
        hanging {
            assertEquals(SignOut.UNFINISHED, keeper.signOut())
            assertEquals(SessionState.Ending, keeper.state.value)
        }
        keeper.load()
        assertEquals(SessionState.SignedOut(), keeper.state.value)
        assertNull(data)

        keeper.signedIn(session("t2"))
        data = "synced"
        both(revoked)
        hanging {
            api().calendars()
            assertEquals(SessionState.Ending, keeper.state.value)
        }
        keeper.load()
        assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
        assertNull(data)

        hanging {
            assertFalse(keeper.removeAll())
            assertEquals(SessionState.SignedOut(revoked = true, leftovers = true), keeper.state.value, "not offered again")
        }
        assertTrue(keeper.removeAll())
        assertNull(data)
        assertEquals(SessionState.SignedOut(revoked = true), keeper.state.value)
    }

    @Test
    fun `an ending drops every sign-in's keys only when it can't tell whose they are`() {
        keeper.load()
        keysDropped.clear()
        keeper.signedIn(session())
        keeper.signOut()
        assertEquals(emptyList<String?>(), keysDropped)
        assertNull(data)
        sessionFile.readFails = true
        account.text = null
        sessionFile.bytes = byteArrayOf(1)
        keeper = keeper()
        assertEquals(SessionState.Unreadable, keeper.load())
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(listOf(null), keysDropped)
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
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(SessionState.SignedOut(untold = true), keeper.state.value, "nobody could tell the server")
        assertNull(data)
        assertNull(sessionFile.bytes)
    }

    @Test
    fun `a session for another server is never used`() {
        sessionFile.bytes = SavedSession(HostedSession("https://calendar.krotri.app", "prod", "u", "o", "s"), PhoneTime(now, elapsed, boot)).encode()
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
