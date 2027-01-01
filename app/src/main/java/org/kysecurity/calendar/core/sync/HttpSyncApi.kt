package org.kysecurity.calendar.core.sync

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import org.kysecurity.calendar.core.keyring.KeyringProtocol
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** The bearer session token for each request (design §5.1); null once signed out. */
fun interface TokenSource {
    fun token(): String?
}

/** A write exactly as it is sent: [path] decoded, [query] raw, a header that isn't sent null. */
class WriteRequest(
    val method: String, val path: String, val query: String?,
    val ifMatch: String?, val ifNoneMatch: String?, val body: ByteArray,
)

/**
 * The [HttpSyncApi.PROOF_HEADER] value for a write, signed by this phone's writer key over the whole
 * request. Null when it can't sign: the phone is locked, or the key isn't registered for this sign-in.
 * Reads go without one; a write without one is never sent.
 */
fun interface ProofSource {
    fun proof(write: WriteRequest): String?

    companion object {
        /** For what only reads. */
        val NONE = ProofSource { null }
    }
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

    override fun calendars(): ApiResult<List<ServerCalendar>> =
        call("GET", listOf("calendars")) { body ->
            val listed = JSONObject(body).objects("calendars").map { c ->
                ServerCalendar(
                    id = c.strictString("id").also(::requireName),
                    kind = c.strictString("kind"),
                    role = c.strictString("role"),
                    color = c.strictString("color"),
                    components = if (c.get("components") == JSONObject.NULL) emptyList() else c.getJSONArray("components").strings(),
                    sealedMetadata = if (c.isNull("sealed_metadata")) null else c.bytes("sealed_metadata"),
                    rotateRequired = c.strictBoolean("rotate_required"),
                    subscribed = c.flag("subscribed"),
                    archived = c.flag("archived"),
                )
            }
            if (listed.distinctBy { it.id }.size != listed.size) throw JSONException("a calendar is listed twice")
            listed
        }

    override fun chain(kind: ChainKind, calendar: String?, after: Long): ApiResult<List<ChainRecord>> {
        require(kind.perCalendar == (calendar != null)) { "a calendar is named for its own chains only" }
        val owner = if (calendar != null) listOf("calendars", calendar) else ACCOUNT
        return call(
            "GET", owner + listOf("chains", kind.wire),
            query = listOf("limit" to SyncApi.CHAIN_PAGE.toString(), "after" to after.toString()),
        ) { body ->
            val records = JSONObject(body).objects("records").mapIndexed { i, r ->
                // The server numbers a chain without gaps. Stored records are never replaced, so
                // a gap accepted here could never be filled.
                val seq = r.strictLong("seq")
                if (seq != after + i + 1) throw JSONException("a chain record is out of order")
                val seal = if (kind == ChainKind.PINS) PinSeal(r.bytes("sealed"), r.version("account_key_version")) else null
                ChainRecord(seq, r.bytes("record"), seal)
            }
            if (records.size > SyncApi.CHAIN_PAGE) throw JSONException("more records than asked for")
            records
        }
    }

    /** A row without its record or seed can't open anything: it is left out, and the others are kept. */
    override fun wraps(): ApiResult<List<CalendarWrap>> =
        call("GET", ACCOUNT + "wraps") { body ->
            JSONObject(body).objects("calendar_wraps").filter { !it.blank("wrap_record") && !it.blank("wrapped_seed") }.map { w ->
                CalendarWrap(
                    w.strictString("calendar_id").also(::requireName), w.version("version"),
                    w.bytes("wrap_record"), w.bytes("wrapped_seed"), w.flag("former"),
                )
            }
        }

    /**
     * The inbox wrap travels in `params`, in the URL alphabet. Slots of other kinds are for other ways to
     * unlock and stay unread; slots without the keyring one are not an account this app can read.
     */
    override fun slot(): ApiResult<KeyringSlot?> =
        call("GET", ACCOUNT + "slots") { body ->
            val slots = JSONObject(body).objects("slots")
            if (slots.isEmpty()) return@call null
            val slot = slots.singleOrNull { it.strictString("slot_id") == KEYRING } ?: throw JSONException("not one keyring slot")
            if (slot.strictString("kind") != KEYRING) throw JSONException("not a keyring slot")
            KeyringSlot(
                wrapped = slot.bytes("wrapped"),
                inboxWrap = KeyringProtocol.decodeStrictBase64UrlNoPad(slot.strictString("params"))?.takeIf { it.isNotEmpty() }
                    ?: throw JSONException("params is not base64url"),
                accountWrap = slot.bytes("account_wrap"),
                accountWrapRecord = slot.bytes("account_wrap_record"),
            )
        }

    override fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage> =
        call("GET", listOf("calendars", calendar, "changes"), query = listOfNotNull(syncToken?.let { "sync_token" to it })) { body ->
            val j = JSONObject(body)
            ChangesPage(
                j.objects("changes").map { c ->
                    Change(c.strictLong("seq"), c.strictString("name").also(::requireName), c.strictBoolean("deleted"))
                },
                j.strictString("sync_token"),
                j.strictBoolean("has_more"),
            )
        }

    override fun names(calendar: String, after: String?): ApiResult<NamesPage> =
        call("GET", listOf("calendars", calendar, "objects"), query = listOfNotNull(after?.let { "after" to it })) { body ->
            val j = JSONObject(body)
            NamesPage(j.getJSONArray("names").strings().onEach(::requireName), j.strictBoolean("has_more"))
        }

    override fun getObject(calendar: String, name: String): ApiResult<ServerObject> =
        call("GET", listOf("calendars", calendar, "objects", name)) { body ->
            val j = JSONObject(body)
            ServerObject(
                calendar, j.sameName(name), j.etag(), j.strictLong("parts_version"),
                j.strictString("skeleton"),
                // The server leaves the field out for an object that has a skeleton only.
                sealed = if (j.has("sealed")) j.bytes("sealed") else ByteArray(0),
                uid = j.strictString("uid").ifEmpty { throw JSONException("uid is empty") },
                component = j.strictString("component").ifEmpty { throw JSONException("component is empty") },
                workerKeys = if (j.has("worker_keys")) WorkerKeyJson.parse(j.getJSONArray("worker_keys")) else emptyList(),
            )
        }

    /**
     * [body] is the queued request, `{"skeleton": …, "sealed": <base64>, "expect_parts_version": …}`
     * ([putBody]). The server answers with the new ETag and parts version only.
     */
    override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<Written> {
        // The queued body is a persisted blob: a malformed one is refused here, never sent.
        runCatching {
            val j = JSONObject(String(body, Charsets.UTF_8))
            j.strictString("skeleton")
            j.bytes("sealed")
            // 0 is a new object's, and only a new object's.
            require(if (ifMatch == null) j.strictLong(EXPECT_PARTS) == 0L else j.strictLong(EXPECT_PARTS) > 0)
        }.getOrElse { return ApiResult.Failed(0, BAD_BODY) }
        val conditional = if (ifMatch != null) "If-Match" to ifMatch else "If-None-Match" to "*"
        return call("PUT", listOf("calendars", calendar, "objects", name), body = body, header = conditional) { resp ->
            val j = JSONObject(resp)
            j.sameName(name)
            Written(j.etag(), j.strictLong("parts_version"))
        }
    }

    /** A delete always names the version it removes; without one it is never sent. */
    override fun deleteObject(calendar: String, name: String, ifMatch: String?, partsVersion: Long?): ApiResult<Unit> {
        if (ifMatch == null || partsVersion == null || partsVersion <= 0) return ApiResult.Failed(428, PRECONDITION_REQUIRED)
        // Only the documented 204 means the object is gone; any other success is not trusted.
        return call(
            "DELETE", listOf("calendars", calendar, "objects", name),
            query = listOf(EXPECT_PARTS to partsVersion.toString()), header = "If-Match" to ifMatch, expect = 204,
        ) { }
    }

    /** Asks the server to take this phone's key for the session: the body carries its own proof. The same body may be sent again. */
    fun registerWriter(body: ByteArray): ApiResult<Unit> = call("POST", ACCOUNT + "phone-writer", body = body, proven = false) { }

    /**
     * The server's own `code`. Its plain `401` has none, only `{"error": "…"}`: that is [REFUSED], so
     * that it can't be mistaken for a proxy's `401`, which has no code here.
     */
    private fun errorCode(status: Int, body: String): String? {
        val answer = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (answer.has("code")) return runCatching { answer.strictString("code") }.getOrNull()
        val ours = status == 401 && runCatching { answer.strictString("error") }.getOrNull()?.isNotBlank() == true
        return if (ours) REFUSED else null
    }

    private fun <T> call(
        method: String,
        segments: List<String>,
        query: List<Pair<String, String>> = emptyList(),
        body: ByteArray? = null,
        header: Pair<String, String>? = null,
        expect: Int? = null,
        proven: Boolean = method != "GET",
        parse: (String) -> T,
    ): ApiResult<T> {
        if (!segments.all(::isName)) return ApiResult.Failed(0, BAD_NAME)
        val bearer = token.token() ?: return ApiResult.Failed(401, SIGNED_OUT)
        val url = base.newBuilder().addPathSegments("api/e2ee/v1").apply {
            segments.forEach { addPathSegment(it) }
            query.forEach { addQueryParameter(it.first, it.second) }
        }.build()
        val request = try {
            Request.Builder().url(url).header("Authorization", "Bearer $bearer").apply {
                header?.let { header(it.first, it.second) }
                if (proven) {
                    val write = WriteRequest(
                        method, "/" + url.pathSegments.joinToString("/"), url.encodedQuery,
                        ifMatch = header?.takeIf { it.first == "If-Match" }?.second,
                        ifNoneMatch = header?.takeIf { it.first == "If-None-Match" }?.second,
                        body = body ?: ByteArray(0),
                    )
                    val proof = proofs.proof(write) ?: return ApiResult.Failed(0, NO_WRITER_PROOF)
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
                    else -> ApiResult.Failed(resp.code, errorCode(resp.code, text))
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
        const val PROOF_HEADER = "X-Ky-Phone-Writer-Proof"
        const val SIGNED_OUT = "signed_out"
        private const val KEYRING = "keyring"
        /** The server itself refused the session without saying why. */
        const val REFUSED = "refused"
        const val NO_WRITER_PROOF = "no_writer_proof"
        private const val EXPECT_PARTS = "expect_parts_version"
        const val PRECONDITION_REQUIRED = "precondition_required"
        const val BAD_RESPONSE = "bad_response"
        const val BAD_BODY = "bad_body"
        const val BAD_NAME = "bad_name"
        const val BAD_REQUEST = "bad_request"
        const val TOO_LARGE = "too_large"

        /** The server's own cap on an E2EE body (`e2eeMaxBody`). */
        const val MAX_BODY_BYTES = 2L * 1024 * 1024

        private val LOOPBACK = setOf("127.0.0.1", "localhost", "::1")
        private val ACCOUNT = listOf("accounts", "me")
        private val JSON = "application/json".toMediaType()

        /**
         * An object's version, as the server writes it: a SHA-256 in lower-case hex, without the quotation
         * marks of an HTTP entity tag. The server compares `If-Match` as text, so it goes back as it came.
         */
        private val ETAG = Regex("[0-9a-f]{64}")

        /** A path segment the server may name: never empty, `.`, `..` or containing `/`. */
        fun isName(s: String): Boolean = s.isNotEmpty() && s != "." && s != ".." && '/' !in s

        private fun requireName(s: String) {
            if (!isName(s)) throw JSONException("unsafe name")
        }

        private fun JSONObject.etag(): String =
            strictString("etag").takeIf { ETAG.matches(it) } ?: throw JSONException("etag is not a version of the server's")

        private fun JSONObject.sameName(requested: String): String =
            strictString("name").takeIf { it == requested } ?: throw JSONException("a different object")

        /** The client settings every sync client needs; [org.kysecurity.calendar.DeviceTls] adds TLS. */
        fun clientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)

        /** The PUT body for an object: what the outbox stores and [putObject] sends. [partsVersion] is the
         * version it changes, 0 for a new object. */
        /** The skeleton in a [putBody]. */
        fun skeletonOf(body: ByteArray): String = JSONObject(String(body)).strictString("skeleton")

        fun putBody(skeleton: String, sealed: ByteArray, partsVersion: Long): ByteArray =
            JSONObject().put("skeleton", skeleton).put("sealed", Base64.getEncoder().encodeToString(sealed)).put(EXPECT_PARTS, partsVersion)
                .toString().toByteArray(Charsets.UTF_8)
    }
}
