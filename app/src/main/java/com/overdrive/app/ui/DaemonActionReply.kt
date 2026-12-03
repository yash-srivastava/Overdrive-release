package com.overdrive.app.ui

import org.json.JSONObject

/**
 * Reads the reply of a daemon action such as a reset. Only an explicit `"success": true`
 * counts as done: the daemon answers HTTP 200 for its own failures too, with the reason in
 * `error`.
 */
internal object DaemonActionReply {

    /** Null when the daemon reported success, otherwise the reason to show the user. */
    fun failureReason(httpCode: Int, body: String?): String? {
        val data = body?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (httpCode in 200..299 && data?.optBoolean("success", false) == true) return null
        return data?.let { errorText(it) } ?: "HTTP $httpCode"
    }

    /** The reply's `error`, or null when it is missing or blank. */
    fun errorText(reply: JSONObject): String? =
        if (reply.isNull("error")) null else reply.optString("error").takeIf { it.isNotBlank() }
}
