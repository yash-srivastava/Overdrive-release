package com.overdrive.app.ui.util

import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection

/**
 * Daemon calls behind the SafeKeep pill and actions on the native recordings list.
 * Blocking; call from a background thread.
 */
object SafeKeepClipClient {

    /** One clip's backup state as reported by /api/safekeep/clips. */
    data class ClipState(
        val state: String,
        val progress: Int,
        val reason: String?,
        val link: String?,
        val locked: Boolean
    ) {
        /** Still moving: the list keeps refreshing while any visible clip is in one of these. */
        val inFlight: Boolean
            get() = state == "uploading" || state == "queued" || state == "waiting"
    }

    /** [disabled] = SafeKeep was switched off since the status check (HTTP 409). */
    data class StatesResult(val states: Map<String, ClipState>, val disabled: Boolean)

    /** On a lock_quota refusal of lockClips: how many videos needed room and which would have fit. */
    data class ActionResult(
        val ok: Boolean,
        val error: String?,
        val message: String?,
        val needed: Int = 0,
        val fits: List<String> = emptyList()
    )

    const val MAX_FILES_PER_CALL = 200

    /** An event's pill: [partly] when some of its videos are locked and not all. */
    data class EventState(val state: ClipState, val partly: Boolean)

    private val ORDER = listOf("failed", "uploading", "queued", "waiting", "saved")

    /**
     * One state for an event ([files] = names and sizes, the 360° video first): the least advanced video wins,
     * the progress counts every video's bytes, locked only when every video is. A video outside the SafeKeep
     * rules ("none") does not hold the others back. Null while the 360° video has no state.
     */
    fun combine(files: List<Pair<String, Long>>, states: Map<String, ClipState>): EventState? {
        val main = states[files.firstOrNull()?.first] ?: return null
        if (files.size < 2) return EventState(main, false)
        var worst: ClipState? = null
        var locked = 0
        var known = 0
        var total = 0L
        var sent = 0L
        for ((name, size) in files) {
            val st = states[name] ?: continue
            known++
            if (st.locked) locked++
            val rank = ORDER.indexOf(st.state)
            if (rank < 0) continue
            if (worst == null || rank < ORDER.indexOf(worst.state)) worst = st
            val weight = size.coerceAtLeast(1L)
            total += weight
            sent += weight * when (st.state) { "saved" -> 100; "uploading" -> st.progress; else -> 0 }
        }
        val base = worst ?: main
        val progress = if (total > 0L) (sent / total).toInt() else 0
        return EventState(base.copy(progress = progress, link = main.link, locked = locked == known), locked in 1 until known)
    }

    /** On, with at least one storage linked. Null when the daemon can't be reached or answers an error. */
    fun isActive(): Boolean? {
        val (code, json) = request("/api/safekeep/status", "GET", null) ?: return null
        if (code !in 200..299 || json == null) return null
        if (!json.optBoolean("enabled", false)) return false
        return (json.optJSONArray("destinations")?.length() ?: 0) > 0
    }

    fun clipStates(names: List<String>): StatesResult? {
        if (names.isEmpty()) return StatesResult(emptyMap(), false)
        val files = JSONArray()
        names.take(MAX_FILES_PER_CALL).forEach { files.put(it) }
        val (code, json) = request("/api/safekeep/clips", "POST", JSONObject().put("files", files))
            ?: return null
        if (code == 409) return StatesResult(emptyMap(), true)
        if (json == null || !json.optBoolean("success", false)) return null
        val raw = json.optJSONObject("states") ?: return StatesResult(emptyMap(), false)
        val out = HashMap<String, ClipState>(raw.length())
        val keys = raw.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val st = raw.optJSONObject(name) ?: continue
            out[name] = ClipState(
                state = st.optString("state", "none"),
                progress = st.optInt("progress", 0).coerceIn(0, 100),
                reason = st.optString("reason", "").ifEmpty { null },
                link = st.optString("link", "").takeIf { it.startsWith("https://") },
                locked = st.optBoolean("locked", false)
            )
        }
        return StatesResult(out, false)
    }

    fun uploadNow(name: String): ActionResult =
        action("/api/safekeep/upload", JSONObject().put("file", name).put("mobileOk", false))

    fun setLocked(name: String, locked: Boolean): ActionResult =
        action("/api/safekeep/lock", JSONObject().put("file", name).put("locked", locked))

    /** An event's videos (the 360° one first), locked together all or none, or unlocked together. */
    fun lockClips(names: List<String>, locked: Boolean): ActionResult =
        action("/api/safekeep/lock-clips", JSONObject().put("files", JSONArray(names)).put("locked", locked))

    private fun action(path: String, body: JSONObject): ActionResult {
        val (_, json) = request(path, "POST", body) ?: return ActionResult(false, "unreachable", null)
        if (json == null) return ActionResult(false, "bad_response", null)
        val fits = json.optJSONArray("fits")
        return ActionResult(
            json.optBoolean("success", false),
            json.optString("error", "").ifEmpty { null },
            json.optString("message", "").ifEmpty { null },
            json.optInt("needed", 0),
            if (fits == null) emptyList() else (0 until fits.length()).map { fits.optString(it) }
        )
    }

    /** (status, parsed body or null). Null when the request itself failed. */
    private fun request(path: String, method: String, body: JSONObject?): Pair<Int, JSONObject?>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = DaemonHttpClient.open(path, method, 1500, 5000)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = try {
                if (text.isEmpty()) null else JSONObject(text)
            } catch (_: Exception) {
                null
            }
            code to json
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }
}
