package org.kysecurity.calendar.core.sync

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** The bearer session token for each request (design §5.1); null once signed out. */
fun interface TokenSource {
    fun token(): String?
}

/**
 * The `X-Ky-Device-Proof` value for a request, signed by this phone's device key over the method
 * and the decoded request path (EE13). Null when it can't sign: the phone is locked, or the
 * device isn't enrolled. Reads go without one; a write without one is never sent.
 */
fun interface ProofSource {
    fun proof(method: String, path: String): String?
}

/**
 * [SyncApi] over the E2EE sync routes (`/api/e2ee/v1/`). Every request carries the bearer token
 * and never a cookie. Objects travel as the server stores them: the readable skeleton and the
 * sealed bytes. The [client] must not follow redirects, so a token never leaves [origin], and
 * [origin] must be HTTPS (plain HTTP only on loopback, for tests).
 *
 * Everything the server sends is checked here, at the boundary: names, ETags, flags and numbers
 * have their exact types and shapes, an object is the one asked for, and a body over
 * [MAX_BODY_BYTES] is refused unread.
 */
class HttpSyncApi(
    origin: String,
    private val client: OkHttpClient,
    private val token: TokenSource,
    private val proofs: ProofSource,
) : SyncApi {
    private val base: HttpUrl = origin.toHttpUrl()

    init {
        require(base.isHttps || base.host in LOOPBACK) { "the sync origin must be HTTPS" }
        require(!client.followRedirects && !client.followSslRedirects) { "the sync client must not follow redirects" }
    }

    override fun calendars(): ApiResult<List<String>> =
        call("GET", emptyList()) { body ->
            val arr = JSONObject(body).getJSONArray("calendars")
            (0 until arr.length()).map { arr.getJSONObject(it).getString("id").also { id -> require(id.isNotEmpty()) } }
        }

    override fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage> =
        call("GET", listOf(calendar, "changes"), query = syncToken?.let { "sync_token" to it }) { body ->
            val j = JSONObject(body)
            val arr = j.getJSONArray("changes")
            ChangesPage(
                (0 until arr.length()).map { i ->
                    val c = arr.getJSONObject(i)
                    Change(c.strictLong("seq"), c.strictString("name").also(::requireName), c.strictBoolean("deleted"))
                },
                j.strictString("sync_token"),
                j.strictBoolean("has_more"),
            )
        }

    override fun getObject(calendar: String, name: String): ApiResult<ServerObject> =
        call("GET", listOf(calendar, "objects", name)) { body ->
            val j = JSONObject(body)
            ServerObject(
                calendar, j.sameName(name), j.etag(), j.strictLong("parts_version"),
                j.strictString("skeleton"), Base64.getDecoder().decode(j.strictString("sealed")),
            )
        }

    /**
     * [body] is the queued request, `{"skeleton": …, "sealed": <base64>}` ([putBody]). The server
     * answers with the new ETag only, so the served object is the request plus that answer.
     */
    override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<ServerObject> {
        // The queued body is a persisted blob: a malformed one is refused here, never sent.
        val (skeleton, sealed) = runCatching {
            val j = JSONObject(String(body, Charsets.UTF_8))
            j.strictString("skeleton") to Base64.getDecoder().decode(j.strictString("sealed"))
        }.getOrElse { return ApiResult.Failed(0, BAD_BODY) }
        val conditional = if (ifMatch != null) "If-Match" to ifMatch else "If-None-Match" to "*"
        return call("PUT", listOf(calendar, "objects", name), body = body, header = conditional) { resp ->
            val j = JSONObject(resp)
            ServerObject(calendar, j.sameName(name), j.etag(), j.strictLong("parts_version"), skeleton, sealed)
        }
    }

    /** A delete always names the version it removes; without one it is never sent. */
    override fun deleteObject(calendar: String, name: String, ifMatch: String?): ApiResult<Unit> {
        if (ifMatch == null) return ApiResult.Failed(428, PRECONDITION_REQUIRED)
        // Only the documented 204 means the object is gone; any other success is not trusted.
        return call("DELETE", listOf(calendar, "objects", name), header = "If-Match" to ifMatch, expect = 204) { }
    }

    private fun <T> call(
        method: String,
        segments: List<String>,
        query: Pair<String, String>? = null,
        body: ByteArray? = null,
        header: Pair<String, String>? = null,
        expect: Int? = null,
        parse: (String) -> T,
    ): ApiResult<T> {
        if (!segments.all(::isName)) return ApiResult.Failed(0, BAD_NAME)
        val bearer = token.token() ?: return ApiResult.Failed(401, SIGNED_OUT)
        val url = base.newBuilder().addPathSegments("api/e2ee/v1/calendars").apply {
            segments.forEach { addPathSegment(it) }
            query?.let { addQueryParameter(it.first, it.second) }
        }.build()
        val request = try {
            Request.Builder().url(url).header("Authorization", "Bearer $bearer").apply {
                header?.let { header(it.first, it.second) }
                if (method != "GET") {
                    val proof = proofs.proof(method, "/" + url.pathSegments.joinToString("/"))
                        ?: return ApiResult.Failed(0, NO_DEVICE_PROOF)
                    header(PROOF_HEADER, proof)
                }
                method(method, body?.toRequestBody(JSON) ?: if (method == "PUT") ByteArray(0).toRequestBody(JSON) else null)
            }.build()
        } catch (_: IllegalArgumentException) {
            // OkHttp refuses a header value it can't send (a control or non-ASCII character).
            return ApiResult.Failed(0, BAD_REQUEST)
        }
        return try {
            client.newCall(request).execute().use { resp ->
                val text = readCapped(resp.body) ?: return ApiResult.Failed(resp.code, TOO_LARGE)
                when {
                    resp.isSuccessful && expect != null && resp.code != expect -> ApiResult.Failed(resp.code, BAD_RESPONSE)
                    resp.isSuccessful -> try {
                        ApiResult.Ok(parse(text))
                    } catch (_: Exception) {
                        ApiResult.Failed(resp.code, BAD_RESPONSE) // never trust a malformed answer
                    }
                    else -> ApiResult.Failed(resp.code, runCatching { JSONObject(text).strictString("code") }.getOrNull())
                }
            }
        } catch (_: IOException) {
            ApiResult.Unreachable
        }
    }

    /** The body as text, or null when it is longer than [MAX_BODY_BYTES]; never reads past the cap. */
    private fun readCapped(body: okhttp3.ResponseBody): String? {
        if (body.contentLength() > MAX_BODY_BYTES) return null
        val source = body.source()
        if (source.request(MAX_BODY_BYTES + 1)) return null
        return source.buffer.readUtf8()
    }

    companion object {
        const val PROOF_HEADER = "X-Ky-Device-Proof"
        const val SIGNED_OUT = "signed_out"
        const val NO_DEVICE_PROOF = "no_device_proof"
        const val PRECONDITION_REQUIRED = "precondition_required"
        const val BAD_RESPONSE = "bad_response"
        const val BAD_BODY = "bad_body"
        const val BAD_NAME = "bad_name"
        const val BAD_REQUEST = "bad_request"
        const val TOO_LARGE = "too_large"

        /** The server's own cap on an E2EE body (`e2eeMaxBody`). */
        const val MAX_BODY_BYTES = 2L * 1024 * 1024

        private val LOOPBACK = setOf("127.0.0.1", "localhost", "::1")
        private val JSON = "application/json".toMediaType()

        /** A strong or weak entity tag of visible ASCII (RFC 9110 §8.8.3), safe to send back in If-Match. */
        private val ETAG = Regex("""(W/)?"[\x21\x23-\x7E]*"""")

        /** A path segment the server may name: never empty, `.`, `..` or containing `/`. */
        fun isName(s: String): Boolean = s.isNotEmpty() && s != "." && s != ".." && '/' !in s

        private fun requireName(s: String) {
            if (!isName(s)) throw JSONException("unsafe name")
        }

        /** A JSON boolean, never a default: a missing or mistyped flag is a malformed page. */
        private fun JSONObject.strictBoolean(key: String): Boolean =
            get(key) as? Boolean ?: throw JSONException("$key is not a boolean")

        private fun JSONObject.strictString(key: String): String =
            get(key) as? String ?: throw JSONException("$key is not a string")

        private fun JSONObject.strictLong(key: String): Long = when (val v = get(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> throw JSONException("$key is not an integer")
        }

        private fun JSONObject.etag(): String =
            strictString("etag").takeIf { ETAG.matches(it) } ?: throw JSONException("etag is not an entity tag")

        private fun JSONObject.sameName(requested: String): String =
            strictString("name").takeIf { it == requested } ?: throw JSONException("a different object")

        /** The client settings every sync client needs; [org.kysecurity.calendar.DeviceTls] adds TLS. */
        fun clientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)

        /** The PUT body for an object: what the outbox stores and [putObject] sends. */
        fun putBody(skeleton: String, sealed: ByteArray): ByteArray =
            JSONObject().put("skeleton", skeleton).put("sealed", Base64.getEncoder().encodeToString(sealed))
                .toString().toByteArray(Charsets.UTF_8)
    }
}
