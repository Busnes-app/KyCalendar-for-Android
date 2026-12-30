package org.kysecurity.calendar.core.session

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.kysecurity.calendar.core.keyring.KeyringBinding
import org.kysecurity.calendar.core.sync.strictBoolean
import org.kysecurity.calendar.core.sync.strictString
import java.io.IOException

/** Why a sign-in stopped. The screen says it in words; nothing from the server is shown. */
enum class SignInFailure {
    /** No answer: no network, or a timeout. */
    OFFLINE,

    /** The server answered with something this app can't use. */
    SERVER,

    /** Too many attempts. */
    BUSY,

    /** The server doesn't let this account in. */
    REFUSED,

    /** The code, the flow or the key handoff ran out, or was used already. */
    EXPIRED,

    /** The person stopped in the browser, or the issuer ended the sign-in there. */
    CANCELLED,

    /** The sign-in brought no encryption key, or one that doesn't open. */
    NO_KEY,

    /** Another account's data is on this device. */
    OTHER_ACCOUNT,

    /** This device couldn't keep the sign-in. */
    STORAGE,

    /** Calendar isn't set up for the account yet: the browser does that. */
    NOT_SET_UP,

    /** The phone has no PIN, pattern or password, so it can't protect the calendar keys. */
    NO_SCREEN_LOCK,
    PHONE_LOCKED,

    /** The account isn't the one this phone kept, or the server shows an older or different one. */
    ACCOUNT_CHANGED,
}

class SignInException(val failure: SignInFailure) : Exception(failure.name)

class NativeStart(val authorizeUrl: String, val state: String)

/**
 * The hosted sign-in routes. JSON only, no cookies. The [client] must not follow redirects, so a
 * code or token never leaves [origin]; [origin] must be HTTPS (plain HTTP only on loopback, for
 * tests). A failure is a [SignInException]; an answer with a missing or mistyped field is one too.
 */
class AuthApi(origin: String, private val client: OkHttpClient) {
    private val base: HttpUrl = origin.toHttpUrl()

    init {
        require(base.isHttps || base.host == "127.0.0.1") { "the sign-in origin must be HTTPS" }
        require(!client.followRedirects && !client.followSslRedirects) { "the sign-in client must not follow redirects" }
    }

    fun start(keyringPk: String, codeChallenge: String, fresh: Boolean): NativeStart {
        val body = JSONObject().put("keyring_pk", keyringPk).put("code_challenge", codeChallenge)
            .put("code_challenge_method", "S256").put("fresh", fresh)
        return post("api/sso/kysignon/native/start", body, bearer = null) { NativeStart(it.text("authorize_url"), it.text("state")) }
    }

    /** Spends the code. The returned session is live on the server from here on. */
    fun exchange(origin: String, code: String, state: String, codeVerifier: String, keyringPk: String): HostedSession {
        val body = JSONObject().put("code", code).put("state", state).put("code_verifier", codeVerifier).put("keyring_pk", keyringPk)
        return post("api/sso/kysignon/native/exchange", body, bearer = null) {
            HostedSession(origin, it.text("token"), it.text("user_id"), it.text("org_id"), it.text("subject"),
                proofBinding = if (it.has("proof_binding")) it.text("proof_binding") else null)
        }
    }

    /** Claims the key handoff's coordinates; the server answers once, within a minute. */
    fun claimBinding(token: String): KeyringBinding =
        post("api/auth/sso/keyring-binding", JSONObject(), bearer = token) {
            KeyringBinding(
                handoffExpected = it.strictBoolean("handoff_expected"),
                issuer = it.text("issuer"),
                orgId = it.text("org_id"),
                userId = it.text("user_id"),
                clientId = it.text("client_id"),
                redirectUri = it.text("redirect_uri"),
                code = it.text("code"),
                nonce = it.text("nonce"),
                keyringPk = it.text("keyring_pk"),
            )
        }

    /** True only once the server says the session has ended; anything else is tried again later. */
    fun logout(token: String): Boolean = try {
        post("api/auth/logout", JSONObject(), bearer = token) { it.strictBoolean("logged_out") }
    } catch (_: SignInException) {
        false
    }

    private fun <T> post(path: String, body: JSONObject, bearer: String?, parse: (JSONObject) -> T): T {
        val request = try {
            Request.Builder().url(base.newBuilder().addPathSegments(path).build())
                .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
                .post(body.toString().toRequestBody(JSON)).build()
        } catch (_: IllegalArgumentException) {
            throw SignInException(SignInFailure.SERVER) // a token no header can carry
        }
        val (status, text) = try {
            client.newCall(request).execute().use { resp ->
                val source = resp.body.source()
                if (source.request(MAX_BODY_BYTES + 1)) throw SignInException(SignInFailure.SERVER)
                resp.code to source.buffer.readUtf8()
            }
        } catch (_: IOException) {
            throw SignInException(SignInFailure.OFFLINE)
        }
        if (status != 200) throw SignInException(failure(status, text))
        return try {
            parse(JSONObject(text))
        } catch (_: Exception) {
            throw SignInException(SignInFailure.SERVER)
        }
    }

    private fun failure(status: Int, text: String): SignInFailure = when (status) {
        // 404: the state or handoff is unknown, spent or too old. The server doesn't say which.
        404 -> SignInFailure.EXPIRED
        400 -> if (runCatching { JSONObject(text).strictString("code") }.getOrNull() == "code_expired") SignInFailure.EXPIRED else SignInFailure.SERVER
        401, 403 -> SignInFailure.REFUSED
        429 -> SignInFailure.BUSY
        else -> SignInFailure.SERVER
    }

    private fun JSONObject.text(key: String): String =
        strictString(key).also { require(it.isNotEmpty()) { "$key is empty" } }

    private companion object {
        const val MAX_BODY_BYTES = 256L * 1024
        val JSON = "application/json".toMediaType()
    }
}
