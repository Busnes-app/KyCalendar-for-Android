package org.kysecurity.calendar.core.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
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
    private data class Seen(val method: String, val rawPath: String, val query: String?, val headers: Map<String, String?>, val body: String)
    private data class Reply(val status: Int, val body: String, val headers: Map<String, String> = emptyMap())

    private val servers = mutableListOf<HttpServer>()
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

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
            ex.sendResponseHeaders(r.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}" to seen
    }

    private val proofsAsked = CopyOnWriteArrayList<String>()
    private fun api(origin: String, token: String? = "tok", proof: String? = "proof") =
        HttpSyncApi(origin, client, { token }, { m, p -> proofsAsked += "$m $p"; proof })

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
    fun `an object reads back with its sealed bytes`() {
        val sealed = byteArrayOf(1, 2, 3, -1)
        val (origin, _) = serve {
            Reply(200, JSONObject().put("name", "a.ics").put("etag", "\"e1\"").put("parts_version", 7)
                .put("skeleton", "BEGIN:VCALENDAR").put("sealed", Base64.getEncoder().encodeToString(sealed)).toString())
        }
        val obj = (api(origin).getObject("cal_1", "a.ics") as ApiResult.Ok).value
        assertEquals("\"e1\"", obj.etag)
        assertEquals(7, obj.partsVersion)
        assertArrayEquals(sealed, obj.sealed)
    }

    @Test
    fun `a create is conditional on absence and carries a proof over the decoded path`() {
        val (origin, seen) = serve { Reply(201, """{"name":"my ev.ics","uid":"u","etag":"\"e2\"","parts_version":1}""") }
        val body = HttpSyncApi.putBody("BEGIN:VCALENDAR", byteArrayOf(9, 8))
        val obj = (api(origin).putObject("cal_1", "my ev.ics", null, body) as ApiResult.Ok).value
        val s = seen.single()
        assertEquals("/api/e2ee/v1/calendars/cal_1/objects/my%20ev.ics", s.rawPath)
        assertEquals(listOf("PUT /api/e2ee/v1/calendars/cal_1/objects/my ev.ics"), proofsAsked)
        assertEquals("proof", s.headers[HttpSyncApi.PROOF_HEADER])
        assertEquals("*", s.headers["If-None-Match"])
        assertNull(s.headers["If-Match"])
        assertEquals(String(body), s.body)
        assertEquals("\"e2\"", obj.etag)
        assertEquals("BEGIN:VCALENDAR", obj.skeleton)
        assertArrayEquals(byteArrayOf(9, 8), obj.sealed)
    }

    @Test
    fun `an update names the version it replaces`() {
        val (origin, seen) = serve { Reply(200, """{"name":"a.ics","uid":"u","etag":"\"e3\"","parts_version":2}""") }
        api(origin).putObject("cal_1", "a.ics", "\"e2\"", HttpSyncApi.putBody("S", byteArrayOf(1)))
        assertEquals("\"e2\"", seen.single().headers["If-Match"])
        assertNull(seen.single().headers["If-None-Match"])
    }

    @Test
    fun `a write without a device proof, a token, a version or a well-formed body is never sent`() {
        val (origin, seen) = serve { Reply(204, "") }
        val body = HttpSyncApi.putBody("S", byteArrayOf(1))
        assertEquals(ApiResult.Failed(0, HttpSyncApi.NO_DEVICE_PROOF), api(origin, proof = null).putObject("cal_1", "a.ics", null, body))
        assertEquals(ApiResult.Failed(0, HttpSyncApi.NO_DEVICE_PROOF), api(origin, proof = null).deleteObject("cal_1", "a.ics", "\"e\""))
        assertEquals(ApiResult.Failed(401, HttpSyncApi.SIGNED_OUT), api(origin, token = null).changes("cal_1", null))
        assertEquals(ApiResult.Failed(428, HttpSyncApi.PRECONDITION_REQUIRED), api(origin).deleteObject("cal_1", "a.ics", null))
        for (bad in listOf("not json", """{"skeleton":"S"}""", """{"skeleton":"S","sealed":"!!"}""")) {
            assertEquals(ApiResult.Failed(0, HttpSyncApi.BAD_BODY), api(origin).putObject("cal_1", "a.ics", null, bad.toByteArray()))
        }
        assertTrue(seen.isEmpty(), "sent: $seen")
    }

    @Test
    fun `a delete names its version and carries a proof`() {
        val (origin, seen) = serve { Reply(204, "") }
        assertEquals(ApiResult.Ok(Unit), api(origin).deleteObject("cal_1", "a.ics", "\"e4\""))
        val s = seen.single()
        assertEquals("DELETE", s.method)
        assertEquals("\"e4\"", s.headers["If-Match"])
        assertEquals("proof", s.headers[HttpSyncApi.PROOF_HEADER])
    }

    @Test
    fun `server refusals keep their code`() {
        var reply = Reply(409, """{"error":"Reset in progress","code":"reset_in_progress"}""")
        val (origin, _) = serve { reply }
        val body = HttpSyncApi.putBody("S", byteArrayOf(1))
        assertEquals(ApiResult.Failed(409, SyncEngine.RESET_IN_PROGRESS), api(origin).putObject("cal_1", "a.ics", "\"e\"", body))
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
        assertEquals(ApiResult.Failed(202, HttpSyncApi.BAD_RESPONSE), api(origin).deleteObject("cal_1", "a.ics", "\"e\""))
    }

    @Test
    fun `a redirect is never followed, so the token stays with its origin`() {
        val (elsewhere, stolen) = serve { Reply(200, """{"changes":[],"sync_token":"t","has_more":false}""") }
        val (origin, _) = serve { Reply(307, "", mapOf("Location" to "$elsewhere/api/e2ee/v1/calendars/cal_1/changes")) }
        assertEquals(ApiResult.Failed(307, null), api(origin).changes("cal_1", null))
        assertTrue(stolen.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { HttpSyncApi(origin, OkHttpClient(), { "tok" }, { _, _ -> "p" }) }
    }

    @Test
    fun `a closed port is unreachable, not a failure`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        assertEquals(ApiResult.Unreachable, api("http://127.0.0.1:$port").changes("cal_1", null))
    }
}
