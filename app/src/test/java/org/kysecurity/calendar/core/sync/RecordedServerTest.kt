package org.kysecurity.calendar.core.sync

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The sync code against answers KyCalendar's own handlers gave (commit 34d360e8, a local server with made-up data).
 * `kycalendar-server/sync.json` holds three states of that server, each with only the answers that changed since the one
 * before: two events, then one of them edited, then the other deleted. Record it again rather than change it by hand.
 */
class RecordedServerTest {
    private val states = JSONArray(javaClass.getResource("/kycalendar-server/sync.json")!!.readText())
    private val answers = mutableMapOf<String, String>()

    private fun state(number: Int) = states.getJSONObject(number).let { new -> new.keys().forEach { answers[it] = new.get(it).toString() } }

    @Test
    fun aPassReadsWhatTheServerReallyAnswers() {
        val unknown = mutableListOf<String>()
        val client = HttpSyncApi.clientBuilder().addInterceptor { chain ->
            val asked = chain.request().url.let { it.encodedPath + (it.encodedQuery?.let { query -> "?$query" } ?: "") }
            val answer = answers[asked].also { if (it == null) unknown += asked }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("")
                .code(if (answer == null) 404 else 200).body((answer ?: "{}").toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = HttpSyncApi("https://calendar.example", client, { "tok" }, ProofSource.NONE)
        val store = MemoryStore()
        val complete = mutableListOf<Boolean>()
        val runner = SyncRunner(api, SyncEngine(api, store, { Verdict.Good }, { _, _ -> null }, { true }, nothingLate), store, passed = { complete += it })
        fun versions() = store.rows.values.associate { it.obj.name to (it.obj.etag to it.obj.partsVersion) }

        state(0)
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        val two = "0375aa09196a6abd6c6117bbefbfa8c24e79c8b2a5e39fa2c7cde196592d46f0" to 1L
        assertEquals(mapOf("one.ics" to ("aba1b1540bb49e11bf2ed88521c6f87e6967a4b5ccecdab4b69ded0e2f45c6e0" to 1L), "two.ics" to two), versions())
        assertEquals(true, (api.slot() as ApiResult.Ok).value != null)
        assertEquals(3, store.calendars().size)

        state(1)
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        val edited = "dc0dfa8bec7a91267350bcdbb8c8f0faef089ab6494ce66227489c2b61ec4f9c" to 2L
        assertEquals(mapOf("one.ics" to edited, "two.ics" to two), versions())

        state(2)
        assertEquals(SyncRunner.Outcome.Done, runner.run())
        assertEquals(mapOf("one.ics" to edited), versions())

        assertEquals(emptyList<String>(), unknown)
        assertEquals(listOf(true, true, true), complete)
    }
}
