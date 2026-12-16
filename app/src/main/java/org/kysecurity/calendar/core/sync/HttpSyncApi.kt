package org.kysecurity.calendar.core.sync

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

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
 * sealed bytes. The [client] must not follow redirects, so a token never leaves [origin].
 */
class HttpSyncApi(
    origin: String,
    private val client: OkHttpClient,
    private val token: TokenSource,
    private val proofs: ProofSource,
) : SyncApi {
    private val base: HttpUrl = origin.toHttpUrl()

    init {
        require(!client.followRedirects && !client.followSslRedirects) { "the sync client must not follow redirects" }
    }

    override fun changes(calendar: String, syncToken: String?): ApiResult<ChangesPage> =
        call("GET", listOf(calendar, "changes"), query = syncToken?.let { "sync_token" to it }) { body ->
            val j = JSONObject(body)
            val arr = j.getJSONArray("changes")
            ChangesPage(
                (0 until arr.length()).map { i ->
                    val c = arr.getJSONObject(i)
                    Change(c.getLong("seq"), c.getString("name"), c.optBoolean("deleted"))
                },
                j.getString("sync_token"),
                j.optBoolean("has_more"),
            )
        }

    override fun getObject(calendar: String, name: String): ApiResult<ServerObject> =
        call("GET", listOf(calendar, "objects", name)) { body ->
            val j = JSONObject(body)
            ServerObject(
                calendar, j.getString("name"), j.getString("etag"), j.getLong("parts_version"),
                j.getString("skeleton"), Base64.getDecoder().decode(j.optString("sealed")),
            )
        }

    /**
     * [body] is the queued request, `{"skeleton": …, "sealed": <base64>}` ([putBody]). The server
     * answers with the new ETag only, so the served object is the request plus that answer.
     */
    override fun putObject(calendar: String, name: String, ifMatch: String?, body: ByteArray): ApiResult<ServerObject> {
        // The queued body is a persisted blob: a malformed one is refused here, never sent.
        val sent = runCatching {
            JSONObject(String(body, Charsets.UTF_8)).also {
                it.getString("skeleton")
                Base64.getDecoder().decode(it.getString("sealed"))
            }
        }.getOrElse { return ApiResult.Failed(0, BAD_BODY) }
        val conditional = if (ifMatch != null) "If-Match" to ifMatch else "If-None-Match" to "*"
        return call("PUT", listOf(calendar, "objects", name), body = body, header = conditional) { resp ->
            val j = JSONObject(resp)
            ServerObject(
                calendar, j.getString("name"), j.getString("etag"), j.getLong("parts_version"),
                sent.getString("skeleton"), Base64.getDecoder().decode(sent.getString("sealed")),
            )
        }
    }

    /** A delete always names the version it removes; without one it is never sent. */
    override fun deleteObject(calendar: String, name: String, ifMatch: String?): ApiResult<Unit> {
        if (ifMatch == null) return ApiResult.Failed(428, PRECONDITION_REQUIRED)
        return call("DELETE", listOf(calendar, "objects", name), header = "If-Match" to ifMatch) { }
    }

    private fun <T> call(
        method: String,
        segments: List<String>,
        query: Pair<String, String>? = null,
        body: ByteArray? = null,
        header: Pair<String, String>? = null,
        parse: (String) -> T,
    ): ApiResult<T> {
        val bearer = token.token() ?: return ApiResult.Failed(401, SIGNED_OUT)
        val url = base.newBuilder().addPathSegments("api/e2ee/v1/calendars").apply {
            segments.forEach { addPathSegment(it) }
            query?.let { addQueryParameter(it.first, it.second) }
        }.build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $bearer")
        header?.let { request.header(it.first, it.second) }
        if (method != "GET") {
            val proof = proofs.proof(method, "/" + url.pathSegments.joinToString("/"))
                ?: return ApiResult.Failed(0, NO_DEVICE_PROOF)
            request.header(PROOF_HEADER, proof)
        }
        request.method(method, body?.toRequestBody(JSON) ?: if (method == "PUT") ByteArray(0).toRequestBody(JSON) else null)
        return try {
            client.newCall(request.build()).execute().use { resp ->
                val text = resp.body.string()
                when {
                    resp.isSuccessful -> try {
                        ApiResult.Ok(parse(text))
                    } catch (_: Exception) {
                        ApiResult.Failed(resp.code, BAD_RESPONSE) // never trust a malformed answer
                    }
                    else -> ApiResult.Failed(resp.code, runCatching { JSONObject(text).optString("code").ifEmpty { null } }.getOrNull())
                }
            }
        } catch (_: IOException) {
            ApiResult.Unreachable
        }
    }

    companion object {
        const val PROOF_HEADER = "X-Ky-Device-Proof"
        const val SIGNED_OUT = "signed_out"
        const val NO_DEVICE_PROOF = "no_device_proof"
        const val PRECONDITION_REQUIRED = "precondition_required"
        const val BAD_RESPONSE = "bad_response"
        const val BAD_BODY = "bad_body"
        private val JSON = "application/json".toMediaType()

        /** The PUT body for an object: what the outbox stores and [putObject] sends. */
        fun putBody(skeleton: String, sealed: ByteArray): ByteArray =
            JSONObject().put("skeleton", skeleton).put("sealed", Base64.getEncoder().encodeToString(sealed))
                .toString().toByteArray(Charsets.UTF_8)
    }
}
