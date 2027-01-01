package org.kysecurity.calendar.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.core.session.Generation
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SyncRunnerTest {
    private val store = MemoryStore()
    private val api = FakeApi()
    private var unlocked = true
    private val engine = SyncEngine(api, store, { Verdict.Good }, { _, _ -> null }, { unlocked }, nothingLate)
    private val runner = SyncRunner(api, engine, store)

    @Test
    fun aPassPullsEveryCalendarVerifiesAndNeverWrites() {
        api.calendarList = ApiResult.Ok(listOf(calendar("cal"), calendar("team")))
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        store.enqueue("cal", "queued", OutboxOp.Kind.PUT, null, "x".toByteArray())
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(listOf("cal", "team"), api.pulled)
        assertTrue(store.get("cal", "a")!!.verified, "an unlocked pass left a row unverified")
        assertTrue(api.writes.isEmpty(), "a pull-and-verify pass wrote: ${api.writes}")
        assertEquals(listOf("queued"), store.outbox().map { it.name })
    }

    @Test
    fun aPassThatWaitsReadsWhatWasThereWhenItWasAskedFor() {
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)
        var lists = 0
        val slow = object : SyncApi by api {
            override fun calendars(): ApiResult<List<ServerCalendar>> {
                if (++lists == 1) {
                    reading.countDown()
                    go.await(5, TimeUnit.SECONDS)
                }
                return api.calendars()
            }
        }
        val runner = SyncRunner(slow, engine, store)
        val first = thread { runner.run() }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(1, lists, "one that doesn't wait leaves it to the pass under way")
        val second = thread { runner.run(wait = true) }
        go.countDown()
        first.join(5_000)
        second.join(5_000)
        assertEquals(2, lists)
    }

    @Test
    fun onlyTheAccountsOwnLiveCalendarsArePulledAndAllAreRemembered() {
        val listed = listOf(
            calendar("mine"), calendar("shared", role = "reader"), calendar("team", kind = "group"), calendar("old", archived = true),
        )
        api.calendarList = ApiResult.Ok(listed)
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(listOf("mine"), api.pulled)
        assertTrue(api.chainReads.none { "shared" in it || "team" in it || "old" in it }, "${api.chainReads}")
        assertEquals(listed, store.calendars())
    }

    @Test
    fun aCalendarTheServerStopsListingKeepsItsData() {
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        api.chains[ChainKind.CALENDAR to "cal"] = records(1L..2L)
        runner.run()
        api.calendarList = ApiResult.Ok(emptyList())
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertTrue(store.calendars().isEmpty())
        assertTrue(store.get("cal", "a") != null && store.chain(ChainKind.CALENDAR, "cal").size == 2, "an unlisted calendar lost its data")
    }

    @Test
    fun aMigratedRowIsJudgedOnlyOnceItIsReadAgain() {
        // As the v1 to v2 migration leaves it: no UID, unverified and no sync token.
        store.putServed(ServerObject("cal", "a", "e-a", 1, "skel-a", byteArrayOf(1), uid = "", component = ""))
        val engine = SyncEngine(api, store, { verdict(it.uid.isNotEmpty()) }, { _, _ -> null }, { unlocked }, nothingLate)
        val runner = SyncRunner(api, engine, store)
        api.objects["a"] = api.obj("a")
        api.heads += ApiResult.Failed(503)
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        assertEquals(false, store.get("cal", "a")?.verified, "the row was judged without what opening needs")
        assertTrue(store.quarantined.isEmpty())

        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(true, store.get("cal", "a")?.verified)
    }

    @Test
    fun eachPassSaysWhetherItGotEverything() {
        val said = mutableListOf<Boolean>()
        var here = true
        val runner = SyncRunner(api, engine, store, { here }) { said += it }
        api.objects["a"] = api.obj("a")
        api.heads += ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE)
        runner.run() // one calendar couldn't be pulled
        runner.run()
        val list = api.calendarList
        api.calendarList = ApiResult.Unreachable
        runner.run()
        api.calendarList = list
        api.wrapList = ApiResult.Failed(503)
        runner.run()
        assertEquals(listOf(false, true, false, false), said)

        api.calendarList = ApiResult.Failed(401, "session_expired")
        runner.run()
        here = false
        api.calendarList = ApiResult.Unreachable
        runner.run()
        assertEquals(4, said.size, "a sign-in that ended said something")
    }

    @Test
    fun aFailedKeyReadStillPullsObjectsAndRetries() {
        api.wrapList = ApiResult.Failed(503)
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        assertEquals(listOf("cal"), api.pulled)
    }

    /** Good only with every record of the calendar's chain and its wrap, as with the real core. */
    private val keyed = SyncRunner(
        api,
        SyncEngine(api, store, { verdict(store.chain(ChainKind.CALENDAR, it.calendar).size == 2 && store.wraps(it.calendar).isNotEmpty()) }, { _, _ -> null }, { unlocked }, nothingLate),
        store,
    )
    private val wrap = CalendarWrap("cal", 1, byteArrayOf(1), byteArrayOf(2), former = false)

    private fun serveA() {
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        api.chains[ChainKind.CALENDAR to "cal"] = records(1L..2L)
        api.wrapList = ApiResult.Ok(listOf(wrap))
    }

    @Test
    fun anObjectWhoseKeysCouldNotBeReadWaitsAndIsVerifiedLater() {
        val failures = listOf<Pair<String, () -> Unit>>(
            "wraps" to { api.wrapList = ApiResult.Failed(503) },
            "a calendar chain" to { api.chainAnswer = { kind, _ -> if (kind == ChainKind.CALENDAR) ApiResult.Unreachable else null } },
            "an account chain" to { api.chainAnswer = { kind, _ -> if (kind == ChainKind.DEVICE) ApiResult.Failed(403) else null } },
        )
        for ((what, fail) in failures) {
            store.rows.clear()
            store.tokens.clear()
            serveA()
            fail()
            assertEquals(SyncRunner.Outcome.Retry, keyed.run(), what)
            assertEquals(false, store.get("cal", "a")?.verified, "$what: the object was judged or lost")
            assertTrue(store.quarantined.isEmpty(), what)
            api.chainAnswer = { _, _ -> null }
            api.wrapList = ApiResult.Ok(listOf(wrap))
            assertEquals(SyncRunner.Outcome.Done, keyed.run(), what)
            assertTrue(store.get("cal", "a")!!.verified, "$what: not checked again")
        }
    }

    @Test
    fun anObjectSealedWithAKeyAddedDuringThePassIsNotQuarantined() {
        serveA()
        api.chains[ChainKind.CALENDAR to "cal"] = records(1L..1L)
        val rotating = object : SyncApi by api {
            override fun getObject(calendar: String, name: String) =
                api.getObject(calendar, name).also { api.chains[ChainKind.CALENDAR to "cal"] = records(1L..2L) }
        }
        val engine = SyncEngine(rotating, store, { verdict(store.chain(ChainKind.CALENDAR, "cal").size == 2) }, { _, _ -> null }, { unlocked }, nothingLate)
        assertEquals(SyncRunner.Outcome.Done, SyncRunner(rotating, engine, store).run())
        assertTrue(store.get("cal", "a")!!.verified)
    }

    @Test
    fun oneCalendarsMissingKeysHoldUpOnlyThatCalendar() {
        api.calendarList = ApiResult.Ok(listOf(calendar("cal"), calendar("team")))
        serveA()
        api.chainAnswer = { _, calendar -> if (calendar == "team") ApiResult.Failed(503) else null }
        assertEquals(SyncRunner.Outcome.Retry, keyed.run())
        assertTrue(store.get("cal", "a")!!.verified)
    }

    @Test
    fun anObjectThatFailsWithEveryKeyPresentIsQuarantined() {
        serveA()
        val engine = SyncEngine(api, store, { Verdict.Bad }, { _, _ -> null }, { unlocked }, nothingLate)
        assertEquals(SyncRunner.Outcome.Done, SyncRunner(api, engine, store).run())
        assertTrue(store.isQuarantined("cal", "a", "e-a"))
    }

    @Test
    fun aLockedPassPullsButVerifiesNothing() {
        unlocked = false
        api.objects["a"] = api.obj("a")
        api.pages += ApiResult.Ok(ChangesPage(listOf(Change(1, "a", false)), "t1", false))
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(false, store.get("cal", "a")!!.verified)
    }

    @Test
    fun failuresMapToRetryOrSignedOut() {
        api.calendarList = ApiResult.Failed(401, "session_expired")
        assertEquals(SyncRunner.Outcome.SignedOut, runner.run())
        api.calendarList = ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT)
        assertEquals(SyncRunner.Outcome.SignedOut, runner.run())
        // A plain refusal, or a revocation nothing has confirmed, is tried again.
        for (answer in listOf(ApiResult.Failed(401), ApiResult.Failed(401, "session_revoked"), ApiResult.Failed(401, "device_revoked"), ApiResult.Failed(403), ApiResult.Failed(403, "device_revoked"))) {
            api.calendarList = answer
            assertEquals(SyncRunner.Outcome.Retry, runner.run(), "$answer")
        }
        assertTrue(api.pulled.isEmpty(), "a signed-out pass pulled")
        api.calendarList = ApiResult.Unreachable
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        api.calendarList = ApiResult.Failed(503, "unavailable")
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        // One calendar failing still pulls the others, and the pass is retried.
        api.calendarList = ApiResult.Ok(listOf(calendar("cal"), calendar("team")))
        api.pages += ApiResult.Failed(503)
        assertEquals(SyncRunner.Outcome.Retry, runner.run())
        assertEquals(listOf("cal", "team"), api.pulled)
    }

    @Test
    fun aPassWhoseSessionEndsWritesNothingMore() {
        val generation = Generation()
        val guarded = GenerationStore(store, generation, generation.now)
        var pulls = 0
        // The sign-out comes while an object is being fetched.
        val ending = object : SyncApi by api {
            override fun getObject(calendar: String, name: String) = api.getObject(calendar, name).also { generation.raise(); pulls++ }
        }
        serveA()
        val runner = SyncRunner(ending, SyncEngine(ending, guarded, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate), guarded, { guarded.current })
        assertEquals(SyncRunner.Outcome.SignedOut, runner.run())
        assertEquals(1, pulls)
        assertTrue(store.rows.isEmpty() && store.restoring("cal"), "an ended pass wrote: ${store.rows.keys} ${store.tokens}")
        assertEquals(SyncRunner.Outcome.SignedOut, runner.run())
        assertEquals(1, pulls, "an ended runner asked the server again")
    }

    @Test
    fun whatAPassFoundIsNotSaidOfTheNextSession() {
        val generation = Generation()
        val guarded = GenerationStore(store, generation, generation.now)
        val said = mutableListOf<String>()
        guarded.whileCurrent { said += "before" }
        generation.raise()
        guarded.whileCurrent { said += "after" }
        assertEquals(listOf("before"), said)
    }

    @Test
    fun whoOpensCalendarsHearsWhenTheKeysAreRead() {
        api.calendarList = ApiResult.Ok(listOf(calendar("cal")))
        val heard = mutableListOf<Any>()
        val watched = object : SyncApi by api {
            override fun wraps() = api.wraps().also { heard += "keys" }
        }
        val runner = SyncRunner(watched, SyncEngine(watched, store, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate), store, readingKeys = {
            heard += "before"
            { complete -> heard += complete }
        })
        runner.run()
        assertEquals(listOf<Any>("before", "keys", true), heard)
        heard.clear()
        api.wrapList = ApiResult.Failed(503)
        runner.run()
        assertEquals(listOf<Any>("before", "keys", false), heard)
    }

    @Test
    fun passesNeverOverlap() {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        var calls = 0
        val slow = object : SyncApi by api {
            override fun calendars(): ApiResult<List<ServerCalendar>> {
                if (calls++ > 0) return api.calendars()
                inside.countDown()
                release.await(5, TimeUnit.SECONDS)
                return ApiResult.Ok(emptyList())
            }
        }
        val shared = SyncRunner(slow, engine, store)
        val first = thread { shared.run() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        api.calendarList = ApiResult.Ok(listOf(calendar("cal")))
        val second = thread { shared.run() }
        second.join(500)
        val overlapped = api.pulled.isNotEmpty()
        release.countDown()
        first.join()
        second.join()
        assertTrue(!overlapped, "a second pass ran while the first was in progress")
        assertTrue(api.pulled.isEmpty(), "a pass that found another running waited and then ran")
    }
}
