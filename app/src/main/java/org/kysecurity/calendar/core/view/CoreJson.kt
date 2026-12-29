package org.kysecurity.calendar.core.view

import org.json.JSONException
import org.json.JSONObject

// Reads of the Go core's JSON at the boundary: each throws when a field is missing or has another type.

internal fun JSONObject.string(key: String, missing: String? = null): String =
    if (missing != null && !has(key)) missing else get(key) as? String ?: throw JSONException("$key is not a string")

internal fun JSONObject.bool(key: String): Boolean = get(key) as? Boolean ?: throw JSONException("$key is not a boolean")

/** Present only when true. */
internal fun JSONObject.flag(key: String): Boolean = has(key) && bool(key)
