package org.kysecurity.calendar.core.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertThrows
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** The sync transport against a loopback server (plain HTTP is allowed only in tests). */
class HttpSyncApiTest {
    private companion object {
        /** Versions as the server writes them (KyCalendar `objectETag`): a SHA-256 in hex, without quotation marks. */
        val TAG1 = "3f".repeat(32)
        val TAG2 = "a0".repeat(32)
        val TAG3 = "07".repeat(32)
        val TAG4 = "e9".repeat(32)
    }

    private data class Seen(val method: String, val rawPath: String, val query: String?, val headers: Map<String, String?>, val body: String)
    private data class Reply(val status: Int, val body: String, val headers: Map<String, String> = emptyMap(), val chunked: Boolean = false)

    private val servers = mutableListOf<HttpServer>()
    private val client = HttpSyncApi.clientBuilder().build()

    @AfterEach
    fun stop() = servers.forEach { it.stop(0) }

    private fun serve(reply: (Seen) -> Reply): Pair<String, List<Seen>> {
        val seen = CopyOnWriteArrayList<Seen>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex: HttpExchange ->
            val s = Seen(
                ex.requestMethod, ex.requestURI.rawPath, ex.requestURI.rawQuery,
                listOf("Authorization", "Cookie", "If-Match", "If-None-Match", HttpSyncApi.PROOF_HEADER)
                    .associateWith { ex.requestHeaders.getFirst(it) },
                ex.requestBody.readBytes().toString(Charsets.UTF_8),
            )
            seen += s
            val r = reply(s)
            r.headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            val bytes = r.body.toByteArray()
            ex.sendResponseHeaders(r.status, if (r.chunked) 0 else if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}" to seen
    }

    private val proofsAsked = CopyOnWriteArrayList<WriteRequest>()
    private fun api(origin: String, token: String? = "tok", proof: String? = "proof") =
        HttpSyncApi(origin, client, { token }, { proofsAsked += it; proof })

    @Test
    fun `a read carries the bearer token, no cookie and no proof`() {
        val (origin, seen) = serve {
            Reply(200, """{"changes":[{"seq":4,"name":"a.ics","deleted":false},{"seq":5,"name":"b.ics","deleted":true}],"sync_token":"t2","has_more":true}""")
        }
        val page = api(origin).changes("cal_1", "t1 +/&") as ApiResult.Ok
        assertEquals(ChangesPage(listOf(Change(4, "a.ics", false), Change(5, "b.ics", true)), "t2", true), page.value)
        val s = seen.single()
        assertEquals("/api/e2ee/v1/calendars/cal_1/changes", s.rawPath)
        assertEquals("sync_token=t1%20%2B%2F%26", s.query)
        assertEquals("Bearer tok", s.headers["Authorization"])
        assertNull(s.headers["Cookie"])
        assertNull(s.headers[HttpSyncApi.PROOF_HEADER])
        assertTrue(proofsAsked.isEmpty())
    }

    @Test
    fun `the calendar list is read with the bearer token`() {
        val full = """{"id":"cal_1","kind":"personal","role":"owner","color":"#112233","components":["VEVENT","VTODO"],"sealed_metadata":"AQI=","rotate_required":true,"sync_token":"t","subscribed":true}"""
        val bare = """{"id":"cal_2","kind":"new-kind","role":"new-role","color":"","components":null,"rotate_required":false,"sync_token":"t","archived":true}"""
        var reply = Reply(200, """{"calendars":[$full,$bare]}""")
        val (origin, seen) = serve { reply }
        val (a, b) = (api(origin).calendars() as ApiResult.Ok).value
        assertEquals(listOf("cal_1", "personal", "owner", "#112233", listOf("VEVENT", "VTODO"), true, true, false), listOf(a.id, a.kind, a.role, a.color, a.components, a.rotateRequired, a.subscribed, a.archived))
        assertArrayEquals(byteArrayOf(1, 2), a.sealedMetadata)
        assertTrue(a.own && !b.own)
        assertEquals(listOf("cal_2", "new-kind", "new-role", emptyList<String>(), null, true), listOf(b.id, b.kind, b.role, b.components, b.sealedMetadata, b.archived))
        assertEquals("/api/e2ee/v1/calendars", seen.single().rawPath)
        assertNull(seen.single().headers[HttpSyncApi.PROOF_HEADER])
        for (bad in listOf(
            full.replace("cal_1", ""), full.replace("cal_1", ".."), full.replace("\"cal_1\"", "7"), "$full,$full",
            full.replace("\"owner\"", "null"), full.replace("\"VTODO\"", "3"), full.replace("AQI=", "AQI"), full.replace("AQI=", "AQJ="),
            full.replace("\"subscribed\":true", "\"subscribed\":\"true\""), full.replace("\"rotate_required\":true,", ""),
            full.replace("\"components\":[\"VEVENT\",\"VTODO\"],", ""),
        )) {
            reply = Reply(200, """{"calendars":[$bad]}""")
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).calendars(), bad)
        }
    }

    @Test
    fun `an object reads back with its sealed bytes`() {
        val sealed = byteArrayOf(1, 2, 3, -1)
        val (origin, _) = serve {
            Reply(200, JSONObject().put("name", "a.ics").put("etag", TAG1).put("parts_version", 7).put("uid", "u1").put("component", "VTODO")
                .put("skeleton", "BEGIN:VCALENDAR").put("sealed", Base64.getEncoder().encodeToString(sealed))
                .put("worker_keys", JSONArray("""[{"id":"w1","key_version":3,"wrapped":"AQI="}]""")).toString())
        }
        val obj = (api(origin).getObject("cal_1", "a.ics") as ApiResult.Ok).value
        assertEquals(TAG1, obj.etag)
        assertEquals(7, obj.partsVersion)
        assertArrayEquals(sealed, obj.sealed)
        assertEquals("u1" to "VTODO", obj.uid to obj.component)
        val key = obj.workerKeys.single()
        assertEquals("w1" to 3L, key.id to key.keyVersion)
        assertArrayEquals(byteArrayOf(1, 2), key.wrapped)
    }

    @Test
    fun `a first pass stores the event as the server serves it`() {
        // The answers of KyCalendar 34d360e8 field by field, those the app doesn't read too.
        val object1 = """{"name":"a.ics","uid":"u1","component":"VEVENT","etag":"$TAG1","parts_version":1,"skeleton":"BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n","sealed":"AQI=","updated_at":"2026-12-28T18:55:00.123456Z"}"""
        val (origin, _) = serve {
            when (it.rawPath.substringAfter("/api/e2ee/v1/")) {
                "calendars/cal_1/changes" -> Reply(200, """{"changes":[{"seq":1,"name":"a.ics","deleted":false}],"has_more":false,"sync_token":"t1"}""")
                "calendars/cal_1/objects" -> Reply(200, """{"has_more":false,"names":["a.ics"]}""")
                "calendars/cal_1/objects/a.ics" -> Reply(200, object1)
                else -> Reply(404, """{"error":"Not found","code":"not_found"}""")
            }
        }
        val store = MemoryStore()
        val engine = SyncEngine(api(origin), store, { Verdict.KeyMissing }, { _, _ -> null }, { false }, nothingLate)
        assertTrue(engine.pull("cal_1"))
        assertEquals(TAG1, store.get("cal_1", "a.ics")?.obj?.etag)
    }

    @Test
    fun `an object with a skeleton only comes without sealed bytes`() {
        val (origin, _) = serve { Reply(200, """{"name":"a.ics","etag":"$TAG1","parts_version":0,"uid":"u1","component":"VEVENT","skeleton":"S"}""") }
        assertEquals(0, (api(origin).getObject("cal_1", "a.ics") as ApiResult.Ok).value.sealed.size)
    }

    @Test
    fun `a chain is read from the stored head, in order and without gaps`() {
        var reply = Reply(200, """{"records":[{"seq":3,"hash":"AA==","record":"AQ==","created_at":"x"},{"seq":4,"record":"Ag=="}]}""")
        val (origin, seen) = serve { reply }
        val got = (api(origin).chain(ChainKind.CALENDAR, "cal_1", 2) as ApiResult.Ok).value
        assertEquals(listOf(3L, 4L), got.map { it.seq })
        assertArrayEquals(byteArrayOf(2), got[1].record)
        assertEquals("/api/e2ee/v1/calendars/cal_1/chains/calendar", seen.last().rawPath)
        assertEquals("limit=64&after=2", seen.last().query)

        reply = Reply(200, """{"records":[{"seq":1,"record":"AQ==","sealed":"Aw==","account_key_version":2}]}""")
        val pin = (api(origin).chain(ChainKind.PINS, null, 0) as ApiResult.Ok).value.single()
        assertEquals("/api/e2ee/v1/accounts/me/chains/pins", seen.last().rawPath)
        assertEquals(2L, pin.seal!!.accountKeyVersion)
        assertArrayEquals(byteArrayOf(3), pin.seal.sealed)

        val many = (1..65).joinToString(",") { """{"seq":$it,"record":"AQ=="}""" }
        for ((kind, bad) in listOf(
            ChainKind.DEVICE to """{"seq":2,"record":"AQ=="}""", // a gap
            ChainKind.DEVICE to """{"seq":1,"record":"AQ=="},{"seq":1,"record":"AQ=="}""",
            ChainKind.DEVICE to """{"seq":"1","record":"AQ=="}""",
            ChainKind.DEVICE to """{"seq":1,"record":""}""",
            ChainKind.DEVICE to """{"seq":1}""",
            ChainKind.DEVICE to many,
            ChainKind.PINS to """{"seq":1,"record":"AQ=="}""", // pins without their seal
            ChainKind.PINS to """{"seq":1,"record":"AQ==","sealed":"Aw==","account_key_version":0}""",
        )) {
            reply = Reply(200, """{"records":[$bad]}""")
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).chain(kind, null, 0), bad.take(80))
        }
        assertThrows(IllegalArgumentException::class.java) { api(origin).chain(ChainKind.GRANT, null, 0) }
    }

    @Test
    fun `wraps are read for every calendar and an empty one is left out`() {
        val good = """{"calendar_id":"cal_1","version":2,"wrap_record":"AQ==","wrapped_seed":"Ag=="}"""
        val former = """{"calendar_id":"cal_2","version":1,"wrap_record":"AQ==","wrapped_seed":"Ag==","former":true}"""
        val empty = """{"calendar_id":"cal_3","version":1,"wrap_record":null,"wrapped_seed":""}"""
        var reply = Reply(200, """{"calendar_wraps":[$good,$former,$empty],"group_wraps":[],"calendar_group_wraps":[]}""")
        val (origin, seen) = serve { reply }
        val got = (api(origin).wraps() as ApiResult.Ok).value
        assertEquals("/api/e2ee/v1/accounts/me/wraps", seen.single().rawPath)
        assertEquals(listOf(Triple("cal_1", 2L, false), Triple("cal_2", 1L, true)), got.map { Triple(it.calendar, it.version, it.former) })
        assertArrayEquals(byteArrayOf(2), got[0].wrappedSeed)
        for (bad in listOf(good.replace(":2,", ":0,"), good.replace("Ag==", "!"), good.replace("cal_1", ".."), good.dropLast(1) + ""","former":1}""")) {
            reply = Reply(200, """{"calendar_wraps":[$bad]}""")
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).wraps(), bad)
        }
    }

    @Test
    fun `the keyring slot is read strictly and none means not set up`() {
        val good = """{"slot_id":"keyring","kind":"keyring","wrapped":"AQ==","params":"-_8","account_wrap":"Aw==","account_wrap_record":"BA=="}"""
        var reply = Reply(200, """{"slots":[$good]}""")
        val (origin, seen) = serve { reply }
        val got = (api(origin).slot() as ApiResult.Ok).value!!
        assertEquals("/api/e2ee/v1/accounts/me/slots", seen.single().rawPath)
        assertArrayEquals(byteArrayOf(1), got.wrapped)
        assertArrayEquals(byteArrayOf(-5, -1), got.inboxWrap)
        assertArrayEquals(byteArrayOf(3), got.accountWrap)
        assertArrayEquals(byteArrayOf(4), got.accountWrapRecord)
        // Another way to unlock, beside it.
        val device = """{"slot_id":"d1","kind":"device","wrapped":"AQ==","params":"","account_wrap":"","account_wrap_record":null}"""
        reply = Reply(200, """{"slots":[$device,$good]}""")
        assertArrayEquals(byteArrayOf(3), (api(origin).slot() as ApiResult.Ok).value!!.accountWrap)
        reply = Reply(200, """{"slots":[]}""")
        assertEquals(ApiResult.Ok(null), api(origin).slot())
        for (bad in listOf(
            "$good,$good", device, "$device,$good,$good", good.replace(""""kind":"keyring"""", """"kind":"passkey""""), good.replace(""""slot_id":"keyring"""", """"slot_id":"x""""),
            good.replace("-_8", "+/8="), good.replace("-_8", ""), good.replace("Aw==", ""), good.replace("BA==", "!"), "{}",
        )) {
            reply = Reply(200, """{"slots":[$bad]}""")
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).slot(), bad)
        }
    }

    @Test
    fun `a create is conditional on absence and carries a proof over the decoded path`() {
        val (origin, seen) = serve { Reply(201, """{"name":"my ev.ics","uid":"u","etag":"$TAG2","parts_version":1}""") }
        val body = HttpSyncApi.putBody("BEGIN:VCALENDAR", byteArrayOf(9, 8), 0)
        val obj = (api(origin).putObject("cal_1", "my ev.ics", null, body) as ApiResult.Ok).value
        val s = seen.single()
        assertEquals("/api/e2ee/v1/calendars/cal_1/objects/my%20ev.ics", s.rawPath)
        val asked = proofsAsked.single()
        assertEquals(listOf("PUT", "/api/e2ee/v1/calendars/cal_1/objects/my ev.ics", null, null, "*"), listOf(asked.method, asked.path, asked.query, asked.ifMatch, asked.ifNoneMatch))
        assertArrayEquals(body, asked.body)
        assertEquals("proof", s.headers[HttpSyncApi.PROOF_HEADER])
        assertEquals("*", s.headers["If-None-Match"])
        assertNull(s.headers["If-Match"])
        assertEquals(String(body), s.body)
        assertEquals(Written(TAG2, 1), obj)
    }

    @Test
    fun `an update names the version it replaces`() {
        val (origin, seen) = serve { Reply(200, """{"name":"a.ics","uid":"u","etag":"$TAG3","parts_version":2}""") }
        api(origin).putObject("cal_1", "a.ics", TAG2, HttpSyncApi.putBody("S", byteArrayOf(1), 4))
        assertEquals(TAG2, seen.single().headers["If-Match"])
        assertEquals(TAG2, proofsAsked.single().ifMatch)
        assertEquals(4, JSONObject(seen.single().body).getInt("expect_parts_version"))
        assertNull(seen.single().headers["If-None-Match"])
    }

    @Test
    fun `a write without a proof, a token, a version or a well-formed body is never sent`() {
        val (origin, seen) = serve { Reply(204, "") }
        val body = HttpSyncApi.putBody("S", byteArrayOf(1), 0)
        assertEquals(ApiResult.Failed(0, HttpSyncApi.NO_WRITER_PROOF), api(origin, proof = null).putObject("cal_1", "a.ics", null, body))
        assertEquals(ApiResult.Failed(0, HttpSyncApi.NO_WRITER_PROOF), api(origin, proof = null).deleteObject("cal_1", "a.ics", TAG1, 7))
        assertEquals(ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT), api(origin, token = null).changes("cal_1", null))
        assertEquals(ApiResult.Failed(428, HttpSyncApi.PRECONDITION_REQUIRED), api(origin).deleteObject("cal_1", "a.ics", null, 7))
        for (bad in listOf("not json", """{"skeleton":"S"}""", """{"skeleton":"S","sealed":"!!","expect_parts_version":0}""", """{"skeleton":"S","sealed":"AQ=="}""")) {
            assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_BODY), api(origin).putObject("cal_1", "a.ics", null, bad.toByteArray()))
        }
        // Both halves say the same: a new object, or exactly one version of an old one.
        assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_BODY), api(origin).putObject("cal_1", "a.ics", TAG1, body))
        assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_BODY), api(origin).putObject("cal_1", "a.ics", null, HttpSyncApi.putBody("S", byteArrayOf(1), 4)))
        for (parts in listOf(null, 0L, -1L)) {
            assertEquals(ApiResult.Failed(428, HttpSyncApi.PRECONDITION_REQUIRED), api(origin).deleteObject("cal_1", "a.ics", TAG1, parts))
        }
        assertTrue(seen.isEmpty(), "sent: $seen")
    }

    @Test
    fun `a delete names its version and carries a proof`() {
        val (origin, seen) = serve { Reply(204, "") }
        assertEquals(ApiResult.Ok(Unit), api(origin).deleteObject("cal_1", "a.ics", TAG4, 7))
        val s = seen.single()
        assertEquals("DELETE", s.method)
        assertEquals(TAG4, s.headers["If-Match"])
        assertEquals("expect_parts_version=7", s.query)
        val asked = proofsAsked.single()
        assertEquals(listOf("DELETE", "/api/e2ee/v1/calendars/cal_1/objects/a.ics", "expect_parts_version=7", TAG4, null), listOf(asked.method, asked.path, asked.query, asked.ifMatch, asked.ifNoneMatch))
        assertEquals(0, asked.body.size)
        assertEquals("proof", s.headers[HttpSyncApi.PROOF_HEADER])
    }

    @Test
    fun `server refusals keep their code`() {
        var reply = Reply(409, """{"error":"Reset in progress","code":"reset_in_progress"}""")
        val (origin, _) = serve { reply }
        val body = HttpSyncApi.putBody("S", byteArrayOf(1), 4)
        assertEquals(ApiResult.Failed(409, SyncEngine.RESET_IN_PROGRESS), api(origin).putObject("cal_1", "a.ics", TAG1, body))
        reply = Reply(410, """{"error":"Sync token expired","code":"sync_token_expired"}""")
        assertEquals(ApiResult.Failed(410, "sync_token_expired"), api(origin).changes("cal_1", "old"))
        reply = Reply(502, "<html>bad gateway</html>")
        assertEquals(ApiResult.Failed(502, null), api(origin).changes("cal_1", null))
        for (page in listOf(
            """{"changes":"nope"}""",
            """{"changes":[],"sync_token":"t"}""",
            """{"changes":[],"sync_token":"t","has_more":"false"}""",
            """{"changes":[{"seq":1,"name":"a.ics"}],"sync_token":"t","has_more":false}""",
        )) {
            reply = Reply(200, page)
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).changes("cal_1", null), page)
        }
        reply = Reply(202, "")
        assertEquals(ApiResult.Failed(202, HttpSyncApi.BAD_RESPONSE), api(origin).deleteObject("cal_1", "a.ics", TAG1, 7))
    }

    @Test
    fun `a redirect is never followed, so the token stays with its origin`() {
        val (elsewhere, stolen) = serve { Reply(200, """{"changes":[],"sync_token":"t","has_more":false}""") }
        val (origin, _) = serve { Reply(307, "", mapOf("Location" to "$elsewhere/api/e2ee/v1/calendars/cal_1/changes")) }
        assertEquals(ApiResult.Failed(307, null), api(origin).changes("cal_1", null))
        assertTrue(stolen.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { HttpSyncApi(origin, OkHttpClient(), { "tok" }, { "p" }) }
    }

    @Test
    fun `an object must be the one asked for, with a version of the server and exact types`() {
        val good = JSONObject().put("name", "a.ics").put("etag", TAG1).put("parts_version", 1)
            .put("skeleton", "S").put("sealed", Base64.getEncoder().encodeToString(byteArrayOf(1))).put("uid", "u").put("component", "VEVENT")
        fun keys(json: String) = JSONObject(good.toString()).put("worker_keys", JSONArray(json))
        val key = """{"id":"w","key_version":0,"wrapped":"AQ=="}"""
        var reply = Reply(200, good.toString())
        val (origin, _) = serve { reply }
        assertTrue(api(origin).getObject("cal_1", "a.ics") is ApiResult.Ok)
        // As many as the server serves: what the core doesn't open must not stop the calendar.
        reply = Reply(200, keys(List(64) { key }.toString()).toString())
        assertEquals(64, (api(origin).getObject("cal_1", "a.ics") as ApiResult.Ok).value.workerKeys.size)
        for (bad in listOf(
            JSONObject(good.toString()).put("name", "b.ics"), // another object (M1)
            JSONObject(good.toString()).put("etag", "$TAG1\r\nX-Evil: 1"), // not a version (M2)
            JSONObject(good.toString()).put("etag", "$TAG1\n"),
            JSONObject(good.toString()).put("etag", "\"$TAG1\""), // the server never quotes it
            JSONObject(good.toString()).put("etag", TAG1.uppercase()),
            JSONObject(good.toString()).put("etag", TAG1.dropLast(1)),
            JSONObject(good.toString()).put("etag", ""),
            JSONObject(good.toString()).put("parts_version", "1"), // a string, not a number (L1)
            JSONObject(good.toString()).put("parts_version", 1.5),
            JSONObject(good.toString()).put("skeleton", 7),
            JSONObject(good.toString()).put("sealed", JSONObject.NULL),
            JSONObject(good.toString()).put("sealed", ""),
            JSONObject(good.toString()).also { it.remove("uid") },
            JSONObject(good.toString()).put("uid", ""),
            JSONObject(good.toString()).also { it.remove("component") },
            JSONObject(good.toString()).put("component", 1),
            JSONObject(good.toString()).put("worker_keys", "none"),
            keys("[${key.replace("\"w\"", "\"\"")}]"),
            keys("[${key.replace(":0", ":-1")}]"),
            keys("[${key.replace("AQ==", "")}]"),
            keys(List(65) { key }.toString()),
        )) {
            reply = Reply(200, bad.toString())
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).getObject("cal_1", "a.ics"), bad.toString())
        }
        reply = Reply(201, """{"name":"other.ics","uid":"u","etag":"$TAG2","parts_version":1}""")
        assertEquals(ApiResult.Failed(201, HttpSyncApi.BAD_RESPONSE), api(origin).putObject("cal_1", "a.ics", null, HttpSyncApi.putBody("S", byteArrayOf(1), 0)))
    }

    @Test
    fun `names the server sends are never dot segments or paths`() {
        var reply = Reply(200, "")
        val (origin, seen) = serve { reply }
        for (name in listOf("", ".", "..", "a/b")) {
            reply = Reply(200, JSONObject().put("changes", JSONArray().put(JSONObject().put("seq", 1).put("name", name).put("deleted", false)))
                .put("sync_token", "t").put("has_more", false).toString())
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).changes("cal_1", null), name)
        }
        val before = seen.size
        for (name in listOf("", ".", "..", "a/b")) {
            assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_NAME), api(origin).getObject("cal_1", name))
            assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_NAME), api(origin).getObject(name, "a.ics"))
        }
        assertEquals(before, seen.size, "a request went out for an unsafe name")
    }

    @Test
    fun `an unsendable If-Match fails instead of throwing`() {
        val (origin, seen) = serve { Reply(204, "") }
        assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_REQUEST), api(origin).deleteObject("cal_1", "a.ics", "\"e\r\n\"", 7))
        assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_REQUEST), api(origin).putObject("cal_1", "a.ics", "\"é\"", HttpSyncApi.putBody("S", byteArrayOf(1), 4)))
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `a body over the cap is refused unread`() {
        val big = "x".repeat((HttpSyncApi.MAX_BODY_BYTES + 1).toInt())
        var reply = Reply(200, big)
        val (origin, _) = serve { reply }
        assertEquals(ApiResult.Failed(200, HttpSyncApi.TOO_LARGE), api(origin).changes("cal_1", null))
        reply = Reply(500, big)
        assertEquals(ApiResult.Failed(500, HttpSyncApi.TOO_LARGE), api(origin).changes("cal_1", null))
        // No length to check up front: the read itself stops at the cap.
        reply = Reply(200, big, chunked = true)
        assertEquals(ApiResult.Failed(200, HttpSyncApi.TOO_LARGE), api(origin).changes("cal_1", null))
    }

    @Test
    fun `the client never follows redirects and every call has a deadline`() {
        val c = HttpSyncApi.clientBuilder().build()
        assertTrue(!c.followRedirects && !c.followSslRedirects)
        assertEquals(60_000, c.callTimeoutMillis)
    }

    @Test
    fun `the origin is HTTPS, or loopback in tests`() {
        assertThrows(IllegalArgumentException::class.java) { HttpSyncApi("http://calendar.example", client, { "t" }, { "p" }) }
        HttpSyncApi("https://calendar.example", client, { "t" }, { "p" })
        HttpSyncApi("http://127.0.0.1:1", client, { "t" }, { "p" })
    }

    @Test
    fun `a closed port is unreachable, not a failure`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        assertEquals(ApiResult.Unreachable, api("http://127.0.0.1:$port").changes("cal_1", null))
    }

    @Test
    fun `object names are listed page by page and checked`() {
        var reply = Reply(200, """{"names":["a.ics","b.ics"],"has_more":true}""")
        val (origin, seen) = serve { reply }
        assertEquals(ApiResult.Ok(NamesPage(listOf("a.ics", "b.ics"), true)), api(origin).names("cal_1", null))
        api(origin).names("cal_1", "b +.ics")
        assertEquals(listOf("/api/e2ee/v1/calendars/cal_1/objects"), seen.map { it.rawPath }.distinct())
        assertEquals(listOf(null, "after=b%20%2B.ics"), seen.map { it.query })
        for (page in listOf("""{"names":["../x"],"has_more":false}""", """{"names":[1],"has_more":false}""", """{"names":["a"]}""", """{"has_more":false}""")) {
            reply = Reply(200, page)
            assertEquals(ApiResult.Failed(200, HttpSyncApi.BAD_RESPONSE), api(origin).names("cal_1", null), page)
        }
    }
}
