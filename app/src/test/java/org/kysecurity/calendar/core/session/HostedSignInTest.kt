package org.kysecurity.calendar.core.session

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.crypto.XWing
import org.kysecurity.calendar.core.keyring.AllowedBrowser
import org.kysecurity.calendar.core.keyring.AppLinkPreflightResult
import org.kysecurity.calendar.core.keyring.BrowserAllowList
import org.kysecurity.calendar.core.keyring.BrowserSelection
import org.kysecurity.calendar.core.keyring.CanonicalTranscript
import org.kysecurity.calendar.core.keyring.KeyringBinding
import org.kysecurity.calendar.core.keyring.KeyringProtocol
import org.kysecurity.calendar.core.keyring.KeyringUiState
import org.kysecurity.calendar.core.keyring.NativeSignIn
import org.kysecurity.calendar.core.keyring.PendingFlows
import org.kysecurity.calendar.core.keyring.PendingNativeFlow
import org.kysecurity.calendar.core.sync.HttpSyncApi
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

const val ORIGIN = "https://calendar.staging.krotri.app"
private const val ISSUER = "https://id.staging.krotri.app"

class MemoryFile(var bytes: ByteArray? = null) : SealedFile {
    var readFails = false
    var writeFails = false
    var deleteFails = false

    /** Runs while the file is being written. */
    var onWrite: () -> Unit = {}
    override fun read(): ByteArray? = if (readFails) error("keystore") else bytes
    override fun write(bytes: ByteArray) {
        if (writeFails) error("disk full")
        onWrite()
        this.bytes = bytes
    }
    override fun delete() {
        if (deleteFails) error("busy")
        bytes = null
    }
}

class MemoryMark(var text: String? = null) : DurableMark {
    var setFails = false
    var onSet: () -> Unit = {}
    override fun read() = text
    override fun set(text: String) {
        onSet()
        if (setFails) error("disk full")
        this.text = text
    }
    var clearFails = false
    override fun clear() {
        if (clearFails) error("busy")
        text = null
    }
}

/** Data that [wipe] deletes for one account; whether any is left is up to [any]. */
fun localData(any: () -> Boolean = { false }, wipeAll: () -> Unit = {}, dropKeys: (String?) -> Unit = {}, onWipe: (Boolean) -> Unit = {}, wipe: (String) -> Unit) = object : LocalData {
    override fun wipe(storeId: String, keepFloor: Boolean) { onWipe(keepFloor); wipe(storeId) }
    override fun dropKeys(storeId: String?) = dropKeys(storeId)
    override fun any() = any()
    override fun wipeAll() = wipeAll()
}

/** The whole sign-in against a loopback server that behaves as the hosted cell does. */
class HostedSignInTest {
    /** The server's side of one sign-in: single-use state, code and handoff. */
    private inner class Cell {
        val seen = CopyOnWriteArrayList<Pair<String, String?>>()
        val overrides = mutableMapOf<String, Pair<Int, String>>()
        val live = mutableSetOf<String>()

        /** Runs while the server works on that request, so before the app has its answer. */
        var during: Pair<String, () -> Unit>? = null
        var account = "u1"
        var bindingSubject: String? = null
        private var pk = ""
        private var challenge = ""
        private var flow: String? = null
        private var claimable = false
        private var n = 0
        val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

        init {
            server.createContext("/") { ex ->
                val path = ex.requestURI.path
                val bearer = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
                seen += path to bearer
                val body = JSONObject(ex.requestBody.readBytes().decodeToString())
                during?.takeIf { it.first == path.substringAfterLast('/') }?.second?.invoke()
                val (status, text) = overrides[path.substringAfterLast('/')] ?: answer(path, body, bearer)
                val bytes = text.toByteArray()
                ex.sendResponseHeaders(status, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        private fun answer(path: String, body: JSONObject, bearer: String?): Pair<Int, String> = when (path.substringAfterLast('/')) {
            "start" -> {
                pk = body.getString("keyring_pk")
                challenge = body.getString("code_challenge")
                flow = "state-${++n}"
                fun q(v: String) = URLEncoder.encode(v, "UTF-8")
                200 to JSONObject().put("state", flow).put(
                    "authorize_url",
                    "$ISSUER/oidc/authorize?client_id=kycalendar&keyring_pk=$pk&code_challenge=$challenge&code_challenge_method=S256" +
                        "&redirect_uri=${q("$ORIGIN/auth/android/callback")}&state=$flow",
                ).toString()
            }
            "exchange" -> if (body.getString("state") != flow || body.getString("keyring_pk") != pk) {
                404 to """{"error":"Not found"}"""
            } else {
                flow = null
                claimable = true
                val token = "token-$n"
                live += token
                200 to """{"token":"$token","user_id":"$account","org_id":"o1","subject":"s-$account","handoff_expected":true,"fresh_mfa":false,"proof_binding":"x"}"""
            }
            "keyring-binding" -> if (!claimable || bearer !in live) {
                404 to """{"error":"Not found"}"""
            } else {
                claimable = false
                val b = binding()
                200 to JSONObject().put("handoff_expected", true).put("issuer", b.issuer).put("org_id", b.orgId).put("user_id", b.userId)
                    .put("client_id", b.clientId).put("redirect_uri", b.redirectUri).put("code", b.code).put("nonce", b.nonce)
                    .put("keyring_pk", b.keyringPk).put("delivered", true).toString()
            }
            "logout" -> {
                live -= bearer.orEmpty()
                200 to """{"logged_out":true}"""
            }
            else -> 404 to ""
        }

        private fun binding() = KeyringBinding(true, ISSUER, "o1", bindingSubject ?: "s-$account", "kycalendar", "$ORIGIN/auth/android/callback", "code-1", "nonce", pk)

        /** What the browser hands back: the code, the state and the sealed app key. */
        fun callback(state: String = flow!!): String {
            val rv = "11111111-2222-3333-4444-555555555555"
            val (info, aad) = CanonicalTranscript.handoffTranscript(binding(), 1, rv)
            val key = XWing.parsePublicKey(KeyringProtocol.decodeStrictBase64UrlNoPad(pk)!!)
            val kh = KeyringProtocol.encodeBase64UrlNoPad(XWing.seal(key, info, aad, ByteArray(32) { 9 }))
            return "$ORIGIN/auth/android/callback?code=code-1&state=$state#kh=$kh&kh_pk=xwing:1&kh_kv=1&kh_rv=$rv"
        }
    }

    private class Flows : PendingFlows {
        var flow: PendingNativeFlow? = null
        override fun save(flow: PendingNativeFlow) {
            this.flow = flow.copy(seed = flow.seed.copyOf())
        }
        override fun load(nowMs: Long) = flow?.takeIf { it.expiresAtMs > nowMs }?.let { it.copy(seed = it.seed.copyOf()) }
        override fun clear() {
            flow = null
        }
    }

    private class Phone : SignInDevice {
        var link: AppLinkPreflightResult = AppLinkPreflightResult.Verified
        var opens = true
        val opened = mutableListOf<String>()
        override fun preflight() = link
        override fun browsers() = BrowserSelection.Direct(BrowserAllowList.ENTRIES[0])
        override fun open(url: String, browser: AllowedBrowser) = opens.also { opened += url }
    }

    private val cell = Cell()
    private val flows = Flows()
    private val phone = Phone()
    private var now = 1_000_000L
    private val sessionFile = MemoryFile()
    private var wipes = 0
    private val auth = AuthApi("http://127.0.0.1:${cell.server.address.port}", HttpSyncApi.clientBuilder().build())
    private val endingMark = MemoryMark()
    private val account = MemoryMark()
    private val pausedMark = MemoryMark()
    private fun newKeeper() =
        SessionKeeper(ORIGIN, sessionFile, endingMark, account, pausedMark, MemoryMark(), localData { wipes++ }, auth::logout) { PhoneTime(now, now, 1) }
    private val keeper = newKeeper()
    private val keys = Keys()
    private val callbacks = NativeSignIn(flows, "calendar.staging.krotri.app") { now }
    private fun signIn(enabled: Boolean = true) =
        HostedSignIn(enabled, ORIGIN, ISSUER, "kycalendar", auth, flows, callbacks, keeper, phone, keys, { it.name }) { now }
    private val signIn = signIn()

    /** Stands in for opening the account: the tests of that are [org.kysecurity.calendar.core.open.AccountUnlockTest]. */
    private inner class Keys : SignInKeys {
        var refused: SignInFailure? = null
        var unlockFails: SignInFailure? = null
        var appKey: ByteArray? = null
        val opened = mutableListOf<ByteArray>()
        val keptFor = mutableListOf<String>()
        var closed = 0
        override fun check() { refused?.let { throw SignInException(it) } }
        override fun unlock(session: HostedSession, appKey: ByteArray): UnlockedAccount {
            this.appKey = appKey
            opened += appKey.copyOf()
            unlockFails?.let { throw SignInException(it) }
            return object : UnlockedAccount {
                override fun hold(save: (keep: (String) -> Unit) -> Unit) = save { keptFor += it }
                override fun close() { closed++ }
            }
        }
    }

    @AfterEach
    fun stop() = cell.server.stop(0)

    private fun failure() = (signIn.state.value as? KeyringUiState.Locked)?.errorCode

    private fun paths() = cell.seen.map { it.first.substringAfterLast('/') }

    @Test
    fun `the app key opens the account once and is zeroed, also when that fails`() {
        for (failure in listOf(null, SignInFailure.NOT_SET_UP)) {
            keys.unlockFails = failure
            complete()
            assertArrayEquals(ByteArray(32) { 9 }, keys.opened.last())
            assertArrayEquals(ByteArray(32), keys.appKey)
            assertEquals(failure?.name, failure())
        }
        assertEquals(1, keys.closed)
    }

    @Test
    fun `an account that doesn't open keeps no session, here or on the server`() {
        keys.unlockFails = SignInFailure.NOT_SET_UP
        complete()
        assertEquals("NOT_SET_UP", failure())
        assertEquals(null, keeper.current())
        assertEquals(null, sessionFile.bytes)
        assertTrue(cell.live.isEmpty())
    }

    @Test
    fun `the keys belong to the sign-in that is kept`() {
        complete()
        assertEquals(listOf(keeper.shown()!!.id), keys.keptFor)
    }

    @Test
    fun `a phone that can't keep keys never opens the browser`() {
        keys.refused = SignInFailure.NO_SCREEN_LOCK
        signIn.begin()
        assertEquals("NO_SCREEN_LOCK", failure())
        assertTrue(cell.seen.isEmpty())
    }

    /** Starts, returns with [uri] and finishes. */
    private fun complete(uri: String? = null) {
        signIn.begin()
        assertTrue(callbacks.deliverCallback(uri ?: cell.callback()))
        assertTrue(signIn.resume())
    }

    @Test
    fun `a sign-in is kept once the key handoff opens, and nothing of the flow stays`() {
        signIn.begin()
        assertTrue(signIn.state.value is KeyringUiState.AwaitingBrowser, "${signIn.state.value}")
        assertTrue(phone.opened.single().startsWith("$ISSUER/"))
        val seed = flows.flow!!.seed.copyOf()
        assertTrue(callbacks.deliverCallback(cell.callback()))
        assertTrue(signIn.resume())
        assertEquals(KeyringUiState.Idle, signIn.state.value)
        assertEquals(SessionState.Active, keeper.state.value)
        assertEquals("token-1", keeper.current()!!.token)
        assertEquals(listOf("start", "exchange", "keyring-binding"), paths())
        assertEquals(listOf(null, null, "token-1"), cell.seen.map { it.second })
        assertNull(flows.flow)
        // Neither the app key nor the seed that opened it is kept.
        val disk = sessionFile.bytes!!.decodeToString()
        for (secret in listOf(ByteArray(32) { 9 }, seed)) {
            assertFalse(KeyringProtocol.encodeBase64UrlNoPad(secret) in disk || java.util.Base64.getEncoder().encodeToString(secret) in disk)
        }
    }

    @Test
    fun `a callback with another state is ignored and the real one still works`() {
        signIn.begin()
        assertFalse(callbacks.deliverCallback(cell.callback(state = "forged")))
        assertFalse(signIn.resume())
        assertEquals(listOf("start"), paths())
        assertTrue(callbacks.deliverCallback(cell.callback()))
        assertTrue(signIn.resume())
        assertEquals(SessionState.Active, keeper.state.value)
    }

    @Test
    fun `an expired code signs nobody in and can be tried again`() {
        cell.overrides["exchange"] = 400 to """{"error":"Code expired","code":"code_expired"}"""
        complete()
        assertEquals("EXPIRED", failure())
        assertTrue(keeper.load() is SessionState.SignedOut)
        assertNull(sessionFile.bytes)
        cell.overrides.clear()
        complete()
        assertEquals(SessionState.Active, keeper.state.value)
    }

    @Test
    fun `a replayed callback is never exchanged again`() {
        signIn.begin()
        val callback = cell.callback()
        assertTrue(callbacks.deliverCallback(callback))
        assertFalse(callbacks.deliverCallback(callback))
        assertTrue(signIn.resume())
        assertFalse(callbacks.deliverCallback(callback))
        assertFalse(signIn.resume())
        assertEquals(1, paths().count { it == "exchange" })
        assertEquals(SessionState.Active, keeper.state.value)
        // A state the server has already spent: 404.
        assertEquals(
            SignInFailure.EXPIRED,
            runCatching { auth.exchange(ORIGIN, "code-1", "state-1", "v", "pk") }.exceptionOrNull().let { (it as SignInException).failure },
        )
    }

    @Test
    fun `an answer that isn't a sign-in keeps nothing`() {
        for ((answer, want) in listOf(
            (401 to """{"error":"Unauthorized"}""") to "REFUSED",
            (403 to "<html>") to "REFUSED",
            (429 to "") to "BUSY",
            (503 to "") to "SERVER",
            (200 to "<html>welcome to the hotel wifi</html>") to "SERVER",
            (200 to """{"token":"","user_id":"u1","org_id":"o1","subject":"s"}""") to "SERVER",
            (200 to """{"token":"t","user_id":7,"org_id":"o1","subject":"s"}""") to "SERVER",
            (302 to "") to "SERVER",
        )) {
            cell.overrides["exchange"] = answer
            complete()
            assertEquals(want, failure(), "$answer")
            assertNull(sessionFile.bytes)
        }
        assertEquals(0, wipes, "a failed sign-in deleted something")
    }

    @Test
    fun `with no server the sign-in says so`() {
        cell.server.stop(0)
        signIn.begin()
        assertEquals("OFFLINE", failure())
        assertNull(flows.flow)
    }

    @Test
    fun `a session whose key handoff fails is ended on the server too`() {
        for ((step, want) in listOf<Pair<() -> Unit, String>>(
            { cell.overrides["keyring-binding"] = 404 to "" } to "EXPIRED", // over a minute late
            { cell.overrides.clear(); cell.bindingSubject = "someone-else" } to "NO_KEY",
        )) {
            step()
            complete()
            assertEquals(want, failure())
            assertTrue(cell.live.isEmpty(), "a session was left behind: ${cell.live}")
            assertNull(keeper.current())
            assertNull(sessionFile.bytes)
        }
    }

    @Test
    fun `a session that can't be saved is ended on the server too`() {
        sessionFile.writeFails = true
        complete()
        assertEquals("STORAGE", failure())
        assertTrue(cell.live.isEmpty())
    }

    @Test
    fun `without a key packet, or with a broken one, the sign-in fails closed`() {
        signIn.begin()
        assertTrue(callbacks.deliverCallback(cell.callback().substringBefore('#')))
        signIn.resume()
        assertEquals("NO_KEY", failure())
        assertFalse("exchange" in paths(), "a code was spent on a sign-in without a key")

        signIn.begin()
        val good = cell.callback()
        val at = good.indexOf("#kh=") + 900
        assertTrue(callbacks.deliverCallback(good.replaceRange(at, at + 1, if (good[at] == 'A') "B" else "A")))
        signIn.resume()
        assertEquals("NO_KEY", failure())
        assertTrue(cell.live.isEmpty())
        assertNull(sessionFile.bytes)
    }

    @Test
    fun `an authorize URL for another issuer or key is never opened`() {
        for (url in listOf("https://evil.example/oidc/authorize?state=s", "$ISSUER/oidc/authorize?state=s&keyring_pk=other")) {
            cell.overrides["start"] = 200 to JSONObject().put("state", "s").put("authorize_url", url).toString()
            signIn.begin()
            assertEquals("SERVER", failure())
        }
        assertTrue(phone.opened.isEmpty())
        assertNull(flows.flow)
    }

    @Test
    fun `the same account signs in again and its old session ends`() {
        complete()
        complete()
        assertEquals("token-2", keeper.current()!!.token)
        assertEquals(setOf("token-2"), cell.live)
        assertEquals(0, wipes)
    }

    @Test
    fun `another account never replaces the one on this device`() {
        complete()
        cell.account = "u2"
        complete()
        assertEquals("OTHER_ACCOUNT", failure())
        assertEquals("token-1", keeper.current()!!.token)
        assertEquals(setOf("token-1"), cell.live)
        assertEquals(0, wipes)
    }

    @Test
    fun `returning from the browser without a callback offers another try`() {
        signIn.begin()
        signIn.returnedWithoutCallback()
        assertTrue(signIn.state.value is KeyringUiState.NoCallback)
        assertNull(flows.flow)
        phone.opens = false
        signIn.begin()
        assertTrue(signIn.state.value is KeyringUiState.NoCallback)
        phone.link = AppLinkPreflightResult.UnverifiedBuild("h")
        signIn.begin()
        assertTrue(signIn.state.value is KeyringUiState.UnverifiedBuild)
        assertEquals(2, paths().count { it == "start" }, "an unverified build sent its key")
    }

    @Test
    fun `a cancel while the sign-in starts opens no browser`() {
        cell.during = "start" to { signIn.cancel() }
        signIn.begin()
        assertEquals(KeyringUiState.Idle, signIn.state.value)
        assertTrue(phone.opened.isEmpty())
        assertNull(flows.flow)
        // The next one is a new sign-in.
        cell.during = null
        complete()
        assertEquals(SessionState.Active, keeper.state.value)
    }

    @Test
    fun `a cancel while the code is exchanged or the key fetched keeps no session`() {
        for (step in listOf("exchange", "keyring-binding")) {
            cell.during = step to { signIn.cancel() }
            complete()
            assertEquals(KeyringUiState.Idle, signIn.state.value, step)
            assertNull(sessionFile.bytes, step)
            assertNull(keeper.current(), step)
            assertTrue(cell.live.isEmpty(), "$step left a session on the server: ${cell.live}")
        }
    }

    @Test
    fun `the 24 hours count from before the sign-in was exchanged`() {
        cell.during = "exchange" to { now += 60 * 60 * 1000 } // the phone slept before it read the answer
        complete()
        assertEquals(SessionState.Active, keeper.load())
        now += 23 * 60 * 60 * 1000 + 1
        assertEquals(SessionState.Paused(expired = false), keeper.load())
    }

    @Test
    fun `a cancel while the session is written ends that session and deletes no data`() {
        for (earlier in listOf(false, true)) {
            if (earlier) complete()
            sessionFile.onWrite = { signIn.cancel() }
            complete()
            sessionFile.onWrite = {}
            assertEquals(KeyringUiState.Idle, signIn.state.value)
            assertEquals(SessionState.SignedOut(), keeper.state.value, "earlier session: $earlier")
            assertNull(sessionFile.bytes)
            assertNull(keeper.current())
            assertTrue(cell.live.isEmpty(), "left on the server: ${cell.live}")
            assertNull(endingMark.text)
            assertEquals(0, wipes, "a cancel deleted data")
        }
        complete()
        assertEquals(SessionState.Active, keeper.state.value)
    }

    @Test
    fun `a cancelled session that can't be removed yet never opens, also after a restart`() {
        sessionFile.onWrite = { signIn.cancel() }
        sessionFile.deleteFails = true
        complete()
        assertNull(keeper.current())
        assertEquals(SessionState.Ending, keeper.state.value)
        assertEquals(SessionState.Ending, newKeeper().load())
        sessionFile.deleteFails = false
        assertTrue(newKeeper().load() is SessionState.SignedOut)
        assertNull(sessionFile.bytes)
        assertEquals(0, wipes)
    }

    @Test
    fun `a sign-out while the session is written still deletes the account's data`() {
        complete()
        val signingOut = CountDownLatch(1)
        var signedOut: Future<SignOut>? = null
        val person = Executors.newSingleThreadExecutor()
        sessionFile.onWrite = {
            sessionFile.onWrite = {}
            signIn.cancel()
            signedOut = person.submit(Callable { signingOut.countDown(); keeper.signOut() })
            signingOut.await()
        }
        complete()
        assertEquals(SignOut.DONE, signedOut!!.get(20, TimeUnit.SECONDS))
        person.shutdown()
        assertTrue(keeper.load() is SessionState.SignedOut)
        assertNull(sessionFile.bytes)
        assertTrue(cell.live.isEmpty(), "${cell.live}")
        assertEquals(1, wipes)
    }

    @Test
    fun `a sign-out right after a cancelled save deletes the account's data`() {
        sessionFile.onWrite = { signIn.cancel() }
        complete()
        assertEquals(0, wipes)
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(1, wipes)
        assertEquals(SessionState.SignedOut(), keeper.state.value)
        // Only once: a later one has nothing left to do.
        assertEquals(SignOut.DONE, keeper.signOut())
        assertEquals(1, wipes)
    }

    @Test
    fun `a cancel after the sign-in is complete changes nothing`() {
        complete()
        signIn.cancel()
        assertEquals(SessionState.Active, keeper.state.value)
        assertEquals(setOf("token-1"), cell.live)
    }

    /** The step has looked for a cancel for the last time, and is about to be complete. */
    @Test
    fun `a cancel just before the sign-in is complete ends the session`() {
        signIn.completing = { decided -> if (!decided && sessionFile.bytes != null) { signIn.completing = null; signIn.cancel() } }
        complete()
        assertNull(signIn.completing, "never got that far")
        assertEquals(KeyringUiState.Idle, signIn.state.value)
        assertEquals(SessionState.SignedOut(), keeper.state.value)
        assertNull(sessionFile.bytes)
        assertTrue(cell.live.isEmpty(), "left on the server: ${cell.live}")
        assertEquals(0, wipes)
    }

    /** It can't be counted and still find nothing to end: it comes wholly before or wholly after. */
    @Test
    fun `no cancel gets in while the sign-in becomes complete`() {
        val counted = mutableListOf<Boolean>()
        var person: Thread? = null
        signIn.completing = { decided ->
            if (decided && sessionFile.bytes != null && person == null) {
                val thread = Thread { signIn.cancel() }.apply { start() }
                person = thread
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (thread.state != Thread.State.BLOCKED && thread.isAlive && System.nanoTime() < until) Thread.sleep(5)
                counted += signIn.cancelled()
            }
        }
        complete()
        person!!.join(20_000)
        assertEquals(listOf(false), counted)
        assertEquals(SessionState.Active, keeper.state.value)
        assertEquals(setOf("token-1"), cell.live)
    }

    @Test
    fun `a sign-out during a sign-in leaves nobody signed in`() {
        complete()
        cell.during = "keyring-binding" to {
            signIn.cancel()
            assertEquals(SignOut.DONE, keeper.signOut())
        }
        complete()
        assertTrue(keeper.load() is SessionState.SignedOut, "${keeper.state.value}")
        assertNull(sessionFile.bytes)
        assertTrue(cell.live.isEmpty(), "${cell.live}")
    }

    @Test
    fun `a cancel between the browser and the callback spends no code`() {
        signIn.begin()
        val callback = cell.callback()
        signIn.cancel()
        assertEquals(KeyringUiState.Idle, signIn.state.value)
        assertFalse(callbacks.deliverCallback(callback))
        assertFalse(signIn.resume())
        assertEquals(listOf("start"), paths())
    }

    @Test
    fun `a build without sign-in does nothing`() {
        val off = signIn(enabled = false)
        off.begin()
        assertEquals(KeyringUiState.Idle, off.state.value)
        assertFalse(off.resume())
        assertTrue(cell.seen.isEmpty())
    }

    @Test
    fun `secrets never print`() {
        val s = HostedSession(ORIGIN, "secret-token", "u", "o", "s")
        assertFalse(listOf(s, SavedSession(s, PhoneTime(1, 1, 1))).any { "secret" in it.toString() })
    }

    @Test
    fun `the callback fixture carries the state it is given`() {
        signIn.begin()
        assertTrue("state=abc#" in URLDecoder.decode(cell.callback("abc"), "UTF-8"))
    }
}
