package com.overdrive.app.ui.fragment

/** Copy response headers for the intercept-to-WebView connection, not the upstream connection. */
internal fun webViewResponseHeaders(fields: Map<out String?, List<String>>?): MutableMap<String, String> {
    val headers = mutableMapOf<String, String>()
    fields?.forEach { (key, values) ->
        if (key == null || values.isEmpty()) return@forEach
        // HttpURLConnection may decode gzip; upstream encoding/length and hop-by-hop
        // headers no longer describe the stream handed to WebView.
        when (key.lowercase()) {
            "content-encoding", "content-length", "transfer-encoding", "connection",
            "keep-alive", "proxy-authenticate", "trailer", "te", "upgrade" -> return@forEach
        }
        headers[key] = values.last()
    }
    headers["Access-Control-Allow-Origin"] = "*"
    return headers
}

/** WebResourceResponse throws on an empty or non-ASCII reason phrase; fall back to "OK" then. */
internal fun webViewReasonPhrase(message: String?): String =
    message?.takeIf { it.isNotBlank() && it.all { c -> c.code in 0x20..0x7E } } ?: "OK"
