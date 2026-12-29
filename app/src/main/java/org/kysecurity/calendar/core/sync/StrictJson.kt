package org.kysecurity.calendar.core.sync

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64

// Readers for JSON from outside the app. Every field has its exact type; nothing is converted.

/** A JSON boolean, never a default: a missing or mistyped flag is a malformed answer. */
internal fun JSONObject.strictBoolean(key: String): Boolean =
    get(key) as? Boolean ?: throw JSONException("$key is not a boolean")

/** A flag the server leaves out when false; present, it must still be a boolean. */
internal fun JSONObject.flag(key: String): Boolean = has(key) && strictBoolean(key)

internal fun JSONObject.strictString(key: String): String =
    get(key) as? String ?: throw JSONException("$key is not a string")

internal fun JSONObject.strictLong(key: String): Long = when (val v = get(key)) {
    is Int -> v.toLong()
    is Long -> v
    else -> throw JSONException("$key is not an integer")
}

/** A key version: counted from 1. */
internal fun JSONObject.version(key: String): Long =
    strictLong(key).takeIf { it >= 1 } ?: throw JSONException("$key is not a version")

/** Non-empty bytes in canonical padded base64, the one spelling the server uses. */
internal fun JSONObject.bytes(key: String): ByteArray {
    val text = strictString(key)
    val bytes = try {
        Base64.getDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        throw JSONException("$key is not base64")
    }
    if (bytes.isEmpty() || Base64.getEncoder().encodeToString(bytes) != text) throw JSONException("$key is not canonical base64")
    return bytes
}

/** Whether a bytes field is missing, null or empty: how the server writes "none". */
internal fun JSONObject.blank(key: String): Boolean = isNull(key) || get(key) == ""

internal fun JSONObject.objects(key: String): List<JSONObject> =
    getJSONArray(key).let { a -> (0 until a.length()).map(a::getJSONObject) }

internal fun JSONArray.strings(): List<String> =
    (0 until length()).map { get(it) as? String ?: throw JSONException("not a string") }

/** The one form of an object's worker keys: how the server sends them and how the store keeps them. */
object WorkerKeyJson {
    /**
     * The most the server serves: one for each of an object's parts. The Go core opens fewer, but that is
     * for it to refuse: refused here, one such object would stop its whole calendar.
     */
    const val MAX = 64

    fun parse(keys: JSONArray): List<WorkerKey> {
        if (keys.length() > MAX) throw JSONException("too many worker keys")
        return (0 until keys.length()).map(keys::getJSONObject).map { k ->
            WorkerKey(
                k.strictString("id").ifEmpty { throw JSONException("id is empty") },
                k.strictLong("key_version").also { if (it < 0) throw JSONException("key_version is negative") },
                k.bytes("wrapped"),
            )
        }
    }

    fun encode(keys: List<WorkerKey>): String = JSONArray(
        keys.map { JSONObject().put("id", it.id).put("key_version", it.keyVersion).put("wrapped", Base64.getEncoder().encodeToString(it.wrapped)) },
    ).toString()
}
