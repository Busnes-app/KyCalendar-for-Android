package org.kysecurity.calendar.core.open

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.session.HostedSession
import org.kysecurity.calendar.core.session.SignInException
import org.kysecurity.calendar.core.session.SignInFailure
import org.kysecurity.calendar.core.sync.ApiResult
import org.kysecurity.calendar.core.sync.CalendarWrap
import org.kysecurity.calendar.core.sync.ChainKind
import org.kysecurity.calendar.core.sync.ChainRecord
import org.kysecurity.calendar.core.sync.FakeApi
import org.kysecurity.calendar.core.sync.KeyringSlot
import org.kysecurity.calendar.core.sync.PinSeal
import org.kysecurity.calendar.core.sync.SyncApi
import java.io.IOException

class AccountUnlockTest {
    private val vector = JSONObject(javaClass.getResource("/keyring/slot-seed-vector.json")!!.readText())
    private fun hex(name: String) = vector.getString(name).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val session = HostedSession("https://c", "t1", "acc-1", vector.getString("org_id"), vector.getString("user_id"))
    private val store = session.storeId

    private val core = FakeCore()
    private val phone = FakePhone()
    private val accounts = MemoryAccounts()
    private val api = FakeApi().apply {
        keyringSlot = ApiResult.Ok(KeyringSlot(hex("envelope_hex"), byteArrayOf(1), byteArrayOf(2), byteArrayOf(3)))
        wrapList = ApiResult.Ok(listOf(CalendarWrap("cal", 1, byteArrayOf(4), byteArrayOf(5), false)))
        chains[ChainKind.PINS to null] = listOf(ChainRecord(1, byteArrayOf(6), PinSeal(byteArrayOf(7), 1)))
    }
    private var asked: HostedSession? = null
    private val unlock = AccountUnlock(
        core, phone, accounts::of, { asked = it; api }, Any(),
        signedIn = { id, address ->
            told += id to address
            if (tellFails) error("disk full")
        },
        writing = AccountUnlock.Writing({ writer }, { _, body -> registered += String(body); answers.removeFirstOrNull() ?: ApiResult.Ok(Unit) }, { 5L }),
    )
    private val signing = MemorySigningKeys()
    private val writerFile = MemoryRecordFile()
    private val writer = PhoneWriter("writer.$store.", writerFile, signing)
    private val registered = mutableListOf<String>()
    private val answers = ArrayDeque<ApiResult<Unit>>()
    private val told = mutableListOf<Pair<String, String>>()
    private var tellFails = false
    private val appKey = hex("subkey_hex")

    private fun signIn(id: String = "s1", save: () -> Unit = {}) =
        unlock.unlock(session, appKey).use { account -> account.hold { keep -> keep(id); save() } }

    private fun refused(block: () -> Unit) = assertThrows(SignInException::class.java) { block() }.failure

    @Test
    fun `the account opens with the server's own envelope and leaves only calendar keys`() {
        signIn()
        assertEquals(session, asked)
        assertArrayEquals(hex("plaintext_hex"), core.payloads.single())
        val kept = accounts.of(store).open("s1")!!
        assertEquals("keys of [cal]", String(kept.secret))
        assertEquals("12345 67890", kept.safetyNumber)
        assertEquals("state 1", String(accounts.of(store).floor()))
        assertEquals(0, core.openHandles)
        assertTrue(core.secrets.all { s -> s.all { it == 0.toByte() } })
        // Nothing on disk holds what opened the account.
        for (file in listOf(accounts.floorFile(store), accounts.keysFile(store))) {
            val text = String(file.bytes!!, Charsets.ISO_8859_1)
            for (secret in listOf(hex("plaintext_hex"), appKey)) assertTrue(!text.contains(String(secret, Charsets.ISO_8859_1)))
        }
    }

    @Test
    fun `the reminders learn the account's address, and failing at it stops no sign-in`() {
        tellFails = true
        signIn()
        assertEquals(listOf(store to "mailto:me@example.com"), told)
        assertEquals("keys of [cal]", String(accounts.of(store).open("s1")!!.secret))
        assertEquals(SignInFailure.STORAGE, refused { signIn("s2") { error("the session wasn't saved") } })
        assertEquals(1, told.size, "told about a sign-in that failed")
    }

    @Test
    fun `kept keys open only for their own sign-in`() {
        signIn("s1")
        assertThrows(UnreadableRecord::class.java) { accounts.of(store).open("s2") }
        signIn("s2")
        assertThrows(UnreadableRecord::class.java) { accounts.of(store).open("s1") }
        assertEquals("keys of [cal]", String(accounts.of(store).open("s2")!!.secret))
    }

    @Test
    fun `long chains are read to their end`() {
        api.chains[ChainKind.DEVICE to null] = (1L..130).map { ChainRecord(it, byteArrayOf(1)) }
        signIn()
        assertEquals(130, core.served.first().getJSONArray("Devices").length())
        api.chainAnswer = { kind, _ -> if (kind == ChainKind.DEVICE) ApiResult.Ok(listOf(ChainRecord(2, byteArrayOf(1)))) else null }
        assertEquals(SignInFailure.SERVER, refused { signIn() })
        // One that never ends is left.
        var seq = 0L
        api.chainAnswer = { kind, _ -> if (kind == ChainKind.DEVICE) ApiResult.Ok(List(SyncApi.CHAIN_PAGE) { ChainRecord(++seq, byteArrayOf(1)) }) else null }
        assertEquals(SignInFailure.SERVER, refused { signIn() })
    }

    @Test
    fun `a calendar that doesn't open doesn't stop the sign-in`() {
        core.refused["cal"] = Refusal.SHARED
        signIn()
        assertEquals("keys of []", String(accounts.of(store).open("s1")!!.secret))
    }

    @Test
    fun `the core also sees the records of a calendar without a wrap`() {
        api.wrapList = ApiResult.Ok(emptyList())
        api.chains[ChainKind.CALENDAR to "cal"] = listOf(ChainRecord(1, byteArrayOf(9)))
        core.refused["cal"] = Refusal.FAILED
        signIn()
        val seen = core.asked.single()
        assertEquals("cal", seen.getString("ID"))
        assertEquals("", seen.getString("WrapRecord"))
        assertEquals("CQ==", seen.getJSONArray("Chain").getString(0))
        assertEquals("keys of []", String(accounts.of(store).open("s1")!!.secret))
    }

    @Test
    fun `each answer of the server has its reason`() {
        val slot = api.keyringSlot
        for ((answer, reason) in listOf(
            ApiResult.Ok(null) to SignInFailure.NOT_SET_UP, ApiResult.Unreachable to SignInFailure.OFFLINE,
            ApiResult.Failed(429) to SignInFailure.BUSY, ApiResult.Failed(403) to SignInFailure.REFUSED, ApiResult.Failed(500) to SignInFailure.SERVER,
        )) {
            api.keyringSlot = answer
            assertEquals(reason, refused { signIn() })
        }
        api.keyringSlot = slot
        core.unlockFails = true
        assertEquals(SignInFailure.SERVER, refused { signIn() })
        assertNull(accounts.of(store).open("s1"))
        assertEquals(0, core.openHandles)
    }

    @Test
    fun `nothing is asked or kept without a screen lock or while the phone is locked`() {
        phone.secure = false
        assertEquals(SignInFailure.NO_SCREEN_LOCK, refused { unlock.check() })
        assertEquals(SignInFailure.NO_SCREEN_LOCK, refused { signIn() })
        assertNull(asked)
        phone.secure = true
        phone.locked = true
        assertEquals(SignInFailure.PHONE_LOCKED, refused { signIn() })
        phone.locked = false
        // The lock taken off while the account opens.
        val account = unlock.unlock(session, appKey)
        phone.secure = false
        assertEquals(SignInFailure.NO_SCREEN_LOCK, refused { account.hold { keep -> keep("s1") } })
        assertTrue(accounts.keys.held.isEmpty())
    }

    @Test
    fun `an older or other account is refused and changes nothing`() {
        core.state = 5
        signIn("s1")
        val floor = accounts.floorFile(store).bytes!!
        val keys = accounts.keysFile(store).bytes!!
        core.state = 4
        assertEquals(SignInFailure.ACCOUNT_CHANGED, refused { signIn("s2") })
        assertArrayEquals(floor, accounts.floorFile(store).bytes)
        assertArrayEquals(keys, accounts.keysFile(store).bytes)
    }

    @Test
    fun `a floor that is damaged, swapped or gone is never silently replaced`() {
        signIn("s1")
        val file = accounts.floorFile(store)
        val good = file.bytes!!
        for (bad in listOf(null, ByteArray(5), good.copyOf(good.size - 1))) {
            file.bytes = bad
            assertEquals(SignInFailure.ACCOUNT_CHANGED, refused { signIn("s2") })
            assertArrayEquals(bad, file.bytes)
        }
    }

    @Test
    fun `a floor that can't be read right now is no change of the account`() {
        signIn("s1")
        accounts.floorFile(store).readFails = true
        assertEquals(SignInFailure.STORAGE, refused { signIn("s2") })
    }

    @Test
    fun `cut short at any step, the earlier sign-in's keys or none are there and the floor stands`() {
        signIn("s1")
        core.state = 2
        accounts.keysFile(store).beforeWrite = { throw IOException("full") }
        assertEquals(SignInFailure.STORAGE, refused { signIn("s2") })
        accounts.keysFile(store).beforeWrite = {}
        assertEquals("state 2", String(accounts.of(store).floor()))

        // The session itself isn't kept: the new keys go, the floor stays.
        core.state = 3
        assertEquals(SignInFailure.CANCELLED, refused { signIn("s3") { throw SignInException(SignInFailure.CANCELLED) } })
        assertNull(accounts.of(store).open("s3"))
        assertEquals("state 3", String(accounts.of(store).floor()))
        assertEquals(1, accounts.keys.held.size)
    }

    @Test
    fun `keys are zeroed also when the floor can't be written`() {
        signIn("s1")
        core.state = 2
        accounts.floorFile(store).beforeWrite = { throw IOException("full") }
        assertEquals(SignInFailure.STORAGE, refused { signIn("s2") })
        assertTrue(core.secrets.all { s -> s.all { it == 0.toByte() } })
        assertEquals("keys of [cal]", String(accounts.of(store).open("s1")!!.secret))
    }

    @Test
    fun `a save that fails before keys are stored leaves the earlier ones`() {
        signIn("s1")
        unlock.unlock(session, appKey).use { account ->
            assertEquals(SignInFailure.OTHER_ACCOUNT, refused { account.hold { throw SignInException(SignInFailure.OTHER_ACCOUNT) } })
        }
        assertEquals("keys of [cal]", String(accounts.of(store).open("s1")!!.secret))
    }

    @Test
    fun `an unchanged floor is not written again`() {
        signIn("s1")
        val before = accounts.floorFile(store).bytes!!
        signIn("s2")
        assertArrayEquals(before, accounts.floorFile(store).bytes)
    }

    private val bound = HostedSession("https://c", "t1", "acc-1", vector.getString("org_id"), vector.getString("user_id"), proofBinding = "b1")
    private fun signInBound(id: String = "s1", save: () -> Unit = {}) =
        unlock.unlock(bound, appKey).use { account -> account.hold { keep -> keep(id); save() } }

    @Test
    fun `a sign-in brings a signing key of its own, and the one before goes`() {
        signInBound()
        val first = signing.names.single()
        assertTrue(writer.has("s1"))
        assertEquals(listOf("take public $first for b1, signed by $first"), registered)
        assertEquals(5L, core.writers.single().nowMs)
        assertEquals(false, first in String(writerFile.bytes!!).replace("\"key\":\"$first\"", ""))
        signInBound("s2")
        assertTrue(writer.has("s2") && !writer.has("s1") && first !in signing.names && signing.names.size == 1)
    }

    @Test
    fun `whatever goes wrong with the signing key, the account opens for reading`() {
        val no = ApiResult.Failed(403, "phone_writer_late")
        for ((what, set) in mapOf<String, () -> Unit>(
            "the server refuses it" to { answers += no },
            "the core can't use it" to { core.refusesWriter = true },
            "the phone can't sign" to { signing.locked = true },
        )) {
            signing.locked = false
            core.refusesWriter = false
            signInBound("earlier")
            assertTrue(writer.has("earlier"))
            set()
            signInBound(what)
            assertEquals("keys of [cal]", String(accounts.of(store).open(what)!!.secret), what)
            assertTrue(!writer.has(what) && signing.names.isEmpty() && writerFile.bytes == null, what)
            assertEquals(0, core.openHandles, what)
        }
        signing.locked = false
        signIn("no binding")
        assertTrue(signing.names.isEmpty())
    }

    @Test
    fun `with no clear answer it asks once more and keeps the key`() {
        answers += listOf(ApiResult.Unreachable, ApiResult.Failed(503, null))
        signInBound()
        assertEquals(2, registered.size)
        assertEquals(registered[0], registered[1])
        assertTrue(writer.has("s1"))
    }

    @Test
    fun `a sign-in that isn't kept leaves the key in use alone`() {
        signInBound()
        val inUse = signing.names.toSet()
        refused { signInBound("s2") { error("the session wasn't saved") } }
        assertEquals(inUse, signing.names)
        assertTrue(writer.has("s1"))
        core.unlockFails = true
        refused { signInBound("s3") }
        assertEquals(inUse, signing.names)
    }
}
