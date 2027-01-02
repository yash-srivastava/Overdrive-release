package com.overdrive.app.ui.util

import android.util.Log
import androidx.annotation.StringRes
import com.overdrive.app.R
import com.overdrive.app.ui.model.RecordingFile
import com.overdrive.app.util.DaemonHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Thin HTTP client over the daemon's `/api/recordings` surface.
 *
 * <p>The daemon (UID 2000) owns an H2-backed RecordingsIndex; the app
 * (UID 10xxx) cannot open the H2 file directly across UIDs, so all reads
 * go via HTTP. This client lets {@link RecordingScanner} delegate to the
 * indexed SQL path, eliminating the legacy per-fragment 2-minute
 * filesystem walk.
 *
 * <p>All public methods are sync (caller is on a background executor) and
 * NEVER throw — failures map to null/false so {@link RecordingScanner} can
 * fall back to the direct-FS path. A short connect timeout (2s) keeps the
 * daemon-down case fast so the user doesn't wait when the index is
 * unreachable.
 *
 * <p>Daemon HTTP port = {@link com.overdrive.app.daemon.CameraDaemon#HTTP_PORT}
 * = 8080. Hardcoded here to keep the {@code com.overdrive.app.ui.util}
 * package free of daemon-process imports.
 */
object RecordingsApiClient {
    private const val TAG = "RecordingsApiClient"
    private val RECORDING_ID = Regex("^[0-9a-f]{32}$")
    private val PACK_ID = Regex("^[0-9a-f-]{36}$")

    // Confirmed via CameraDaemon.java:54 — `public static final int HTTP_PORT = 8080;`.
    // We don't reference CameraDaemon.HTTP_PORT directly to keep the UI
    // utility package decoupled from the daemon class.
    private const val BASE_URL = "http://127.0.0.1:8080"

    // Lazy so the OkHttpClient isn't built until first use — saves a few
    // ms on cold start when the recordings UI isn't opened.
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            // We drive fallback explicitly — let one connect failure
            // bubble straight up so the caller flips to the direct-FS
            // path instead of OkHttp's silent retry burning the connect
            // budget.
            .retryOnConnectionFailure(false)
            .build()
    }

    // -------------------------------------------------------------------
    // Filter / page DTOs
    // -------------------------------------------------------------------

    /**
     * Mirror of {@link com.overdrive.app.server.RecordingsIndex.Filter}.
     * Empty sets / null fields disable that narrowing dimension.
     */
    data class Filter @JvmOverloads constructor(
        /**
         * Single type: "normal" / "sentry" / "proximity" / "oemDashcam" / null=all.
         * Server auto-folds oemDashcam under "normal" for compat with web
         * clients. For multi-type queries (Dashcam segment = NORMAL +
         * PROXIMITY + OEM_DASHCAM together) use [types] instead — when
         * non-empty it supersedes [type] and the API handler emits the
         * CSV form.
         */
        val type: String? = null,
        /**
         * Multi-type filter. Empty = use [type]. When non-empty, sent to
         * the server as `type=a,b,c` CSV; server treats it as IN(...).
         * No auto-fold — caller must pass every wanted type explicitly.
         */
        val types: Set<String> = emptySet(),
        /** "yyyy-MM-dd" local; null = no date narrowing. */
        val date: String? = null,
        val classes: Set<String> = emptySet(),
        val severities: Set<String> = emptySet(),
        val proximities: Set<String> = emptySet(),
        /** Exact short-label match (chip selection). */
        val place: String? = null,
        /**
         * Free-text place substring search. Matches across short / medium /
         * displayName. Lowercased server-side. Stacks with [place] (both
         * must match). Use for search-box autocomplete or
         * "anything in Bay" style queries.
         */
        val placeContains: String? = null,
        /** ISO 3166-1 alpha-2 country, lowercased. */
        val country: String? = null,
        /**
         * Physical-volume filter: "INTERNAL" / "SD_CARD" / "USB". Empty = all
         * volumes (default; the index already spans every storage location).
         * Sent to the server as `storage=a,b` CSV.
         */
        val storages: Set<String> = emptySet(),
        /**
         * Parking Intelligence: only clips stamped with this parking session
         * ("park_yyyyMMdd_HHmmss"). Sent as `parkingSessionId=`; the server
         * ignores anything that is not a plain token.
         */
        val parkingSessionId: String? = null,
        /** "event": Events mode, a 360° video carries its dashcam front videos (rows' `partners`). */
        val group: String? = null
    ) {
        /** Resolve which type param to send: types takes precedence over type. */
        private fun typeParam(): String? = when {
            types.isNotEmpty() -> types.joinToString(",")
            !type.isNullOrEmpty() -> type
            else -> null
        }

        fun toQuery(page: Int, pageSize: Int): String = buildString {
            append("page=").append(page).append("&pageSize=").append(pageSize)
            appendFilters(this)
        }

        /** Same as toQuery but without paging — for /places. */
        fun toContextQuery(): String = buildString { appendFilters(this) }

        private fun appendFilters(sb: StringBuilder) {
            typeParam()?.let { appendParam(sb, "type", it) }
            if (!date.isNullOrEmpty()) appendParam(sb, "date", date)
            if (classes.isNotEmpty()) appendParam(sb, "class", classes.joinToString(","))
            if (severities.isNotEmpty()) appendParam(sb, "severity", severities.joinToString(","))
            if (proximities.isNotEmpty()) appendParam(sb, "proximity", proximities.joinToString(","))
            if (!place.isNullOrEmpty()) appendParam(sb, "place", place)
            if (!placeContains.isNullOrEmpty()) appendParam(sb, "placeContains", placeContains)
            if (!country.isNullOrEmpty()) appendParam(sb, "country", country)
            if (storages.isNotEmpty()) appendParam(sb, "storage", storages.joinToString(","))
            if (!parkingSessionId.isNullOrEmpty()) appendParam(sb, "parkingSessionId", parkingSessionId)
            if (!group.isNullOrEmpty()) appendParam(sb, "group", group)
        }

        private fun appendParam(sb: StringBuilder, k: String, v: String) {
            sb.append(if (sb.isEmpty()) "" else "&").append(k).append('=').append(enc(v))
        }
    }

    /** One page of /api/recordings, plus warmup state if the index is rebuilding. */
    data class Page(
        val recordings: List<RecordingFile>,
        val totalCount: Int,
        val totalPages: Int,
        val page: Int,
        val pageSize: Int,
        val warming: Boolean,
        val warmingDone: Int,
        val warmingTotal: Int,
        /**
         * Server-emitted hint that the index was empty for this query
         * but the filesystem actually has files (storage hot-plug,
         * type-switch, fresh boot). The daemon kicked an async reconcile;
         * caller should retry the same query after [retryAfterMs].
         */
        val reconciling: Boolean = false,
        val retryAfterMs: Long = 1500L,
        /**
         * Daemon reported its recordings index is down (H2 closed the store).
         * The clips are still on disk, so this is explicitly NOT an empty
         * library and NOT a reason to fall back to a direct-FS scan — the
         * caller should keep the current list and retry after [retryAfterMs].
         */
        val indexUnavailable: Boolean = false,
        /** "event" when the server grouped this page (an older daemon ignores the request). */
        val group: String? = null,
        /** Null when the daemon does not say (no group param sent, or an older daemon). */
        val hasDashcamClips: Boolean? = null
    )

    /** /api/recordings/stats — flat numbers + warmup state. */
    data class StatsPayload(
        val totalCount: Long, val totalSize: Long, val totalToday: Long,
        val normalCount: Long, val normalSize: Long, val normalToday: Long,
        val sentryCount: Long, val sentrySize: Long, val sentryToday: Long,
        val proximityCount: Long, val proximitySize: Long, val proximityToday: Long,
        // Instant replays (replay_*). Zero on daemons predating type='replay'.
        val replayCount: Long, val replaySize: Long, val replayToday: Long,
        val warming: Boolean, val warmingDone: Int, val warmingTotal: Int,
        /**
         * Daemon reported its recordings index is down. Every counter in this
         * payload is zero and NOT authoritative — render "unknown", never "0".
         */
        val indexUnavailable: Boolean = false,
        val hasDashcamClips: Boolean? = null
    )

    /** OverDrive's clips and the volume they're written to, as the daemon sees them. */
    data class StorageVolume(val usedBytes: Long, val availableBytes: Long, val totalBytes: Long)

    data class IncidentPackDownload(
        val file: File? = null,
        /** The daemon's own error text, already in the app language. */
        val error: String? = null,
        /** App-side failure, shown when the daemon sent no text. */
        @StringRes val errorRes: Int? = null
    )

    /** /api/recordings/places row. */
    data class PlaceBucket(val key: String, val label: String, val count: Int)

    // -------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------

    /**
     * Fetch one page. Returns null on any transport / parse failure so
     * the caller can fall back. A {@code warming=true} response is NOT a
     * failure — caller decides whether to surface the skeleton or wait.
     */
    fun fetchRecordings(filter: Filter, page: Int, pageSize: Int): Page? {
        return fetchJson("fetchRecordings", {
            "$BASE_URL/api/recordings?" + filter.toQuery(page, pageSize)
        }) { root ->
            // Index-down is a distinct, retryable state — surface it instead
            // of collapsing to null (which the caller treats as "daemon
            // unreachable" and answers with a latched direct-FS fallback).
            if (root.optBoolean("indexUnavailable", false)) {
                Log.w(TAG, "fetchRecordings: recordings index unavailable, retryable")
                return@fetchJson Page(
                    recordings = emptyList(),
                    totalCount = 0,
                    totalPages = 1,
                    page = root.optInt("page", page),
                    pageSize = root.optInt("pageSize", pageSize),
                    warming = false,
                    warmingDone = 0,
                    warmingTotal = 0,
                    retryAfterMs = root.optLong("retryAfterMs", 5000L),
                    indexUnavailable = true
                )
            }
            if (!root.optBoolean("success", false)) {
                Log.w(TAG, "fetchRecordings success=false: ${root.optString("error")}")
                return@fetchJson null
            }
            val warming = root.optBoolean("warming", false)
            val progress = root.optJSONObject("progress")
            val warmingDone = progress?.optInt("done", 0) ?: 0
            val warmingTotal = progress?.optInt("total", 0) ?: 0

            val arr = root.optJSONArray("recordings") ?: JSONArray()
            val list = ArrayList<RecordingFile>(arr.length())
            for (i in 0 until arr.length()) {
                val rec = arr.optJSONObject(i) ?: continue
                jsonToRecording(rec)?.let { list.add(it) }
            }
            Page(
                recordings = list,
                totalCount = root.optInt("totalCount", list.size),
                totalPages = root.optInt("totalPages", 1),
                page = root.optInt("page", page),
                pageSize = root.optInt("pageSize", pageSize),
                warming = warming,
                warmingDone = warmingDone,
                warmingTotal = warmingTotal,
                reconciling = root.optBoolean("reconciling", false),
                retryAfterMs = root.optLong("retryAfterMs", 1500L),
                group = root.optString("group").takeIf { it.isNotEmpty() },
                hasDashcamClips = optFlag(root, "hasDashcamClips")
            )
        }
    }

    /**
     * Page through everything matching `filter` in 200-row chunks.
     * Returns null on first failure; partial results discarded so the
     * caller knows to fall back. While `warming=true` returns an empty
     * list (caller should poll, NOT fall back during warmup).
     */
    fun fetchAllRecordings(filter: Filter): List<RecordingFile>? {
        val pageSize = 200
        val first = fetchRecordings(filter, 1, pageSize) ?: return null
        // Index down: return emptyList(), NOT null. null means "daemon
        // unreachable", and every RecordingScanner entry point answers that
        // with a full multi-dir direct-FS walk (sidecar-parsing every clip).
        // The dashboard alone would fire ~4 of those per onResume, and on
        // SD/USB volumes the walk returns nothing anyway because the app UID
        // can't read them — maximum cost, zero benefit. Same contract as the
        // warming case just below: empty now, correct after the retry.
        if (first.indexUnavailable) return emptyList()
        if (first.warming) return emptyList()
        if (first.recordings.isEmpty()) return emptyList()

        val total = first.totalCount
        val totalPages = first.totalPages
        if (totalPages <= 1) return first.recordings

        val all = ArrayList<RecordingFile>(total.coerceAtLeast(first.recordings.size))
        all.addAll(first.recordings)
        for (p in 2..totalPages) {
            val next = fetchRecordings(filter, p, pageSize) ?: return null
            // If the index began warming — or went down — mid-paging (rare),
            // bail to empty so the caller doesn't show a PARTIAL library as if
            // it were complete. Without the indexUnavailable clause an outage
            // starting on page 2 would return page 1's rows as an
            // authoritative full result (e.g. 200 of 500 clips, no error).
            if (next.warming || next.indexUnavailable) return emptyList()
            all.addAll(next.recordings)
        }
        return all
    }

    /**
     * /api/settings/storage. The daemon (shell UID) can read the SD/USB recordings and knows which
     * volume is active; this app UID can't, so sizing them here gave "0 B used" and internal free
     * space. Null on failure.
     */
    fun fetchStorageVolume(): StorageVolume? =
        fetchJson(null, { "$BASE_URL/api/settings/storage" }, ::parseStorageVolume)

    /** Used = recordings, plus sentry clips when they share the volume; free/total of that volume. */
    internal fun parseStorageVolume(root: JSONObject): StorageVolume? {
        if (!root.optBoolean("success", false)) return null
        val volume = root.optString("recordingsStorageTypeActive", "INTERNAL")
        val (free, total) = when (volume) {
            "USB" -> root.optLong("usbFreeSpace", -1L) to root.optLong("usbTotalSpace", -1L)
            "SD_CARD" -> root.optLong("sdCardFreeSpace", -1L) to root.optLong("sdCardTotalSpace", -1L)
            else -> root.optLong("internalFreeSpace", -1L) to root.optLong("internalTotalSpace", -1L)
        }
        if (free < 0L || total <= 0L) return null
        var used = root.optLong("recordingsSize", 0L).coerceAtLeast(0L)
        if (root.optString("surveillanceStorageTypeActive", "INTERNAL") == volume) {
            used += root.optLong("surveillanceSize", 0L).coerceAtLeast(0L)
        }
        return StorageVolume(used, free, total)
    }

    /** /api/recordings/stats. Null on failure. */
    fun fetchStats(): StatsPayload? {
        return fetchJson("fetchStats", { "$BASE_URL/api/recordings/stats" }) { root ->
            // Index down: report it explicitly rather than collapsing to null.
            // null means "daemon unreachable", which sends the caller down a
            // direct-FS aggregate that (on SD/USB, or when the walk finds
            // nothing) renders an authoritative "0 clips · 0 B" header — the
            // same lie this whole fix exists to remove, and it would sit
            // directly above the library's honest "index unavailable" card.
            if (root.optBoolean("indexUnavailable", false)) {
                return@fetchJson StatsPayload(
                    totalCount = 0, totalSize = 0, totalToday = 0,
                    normalCount = 0, normalSize = 0, normalToday = 0,
                    sentryCount = 0, sentrySize = 0, sentryToday = 0,
                    proximityCount = 0, proximitySize = 0, proximityToday = 0,
                    replayCount = 0, replaySize = 0, replayToday = 0,
                    warming = false, warmingDone = 0, warmingTotal = 0,
                    indexUnavailable = true
                )
            }
            if (!root.optBoolean("success", false)) return@fetchJson null
            val warmObj = root.optJSONObject("indexState")
            StatsPayload(
                totalCount = root.optLong("totalCount", 0),
                totalSize = root.optLong("totalSize", 0),
                totalToday = root.optLong("totalTodayCount", 0),
                normalCount = root.optLong("normalCount", 0),
                normalSize = root.optLong("normalSize", 0),
                normalToday = root.optLong("normalTodayCount", 0),
                sentryCount = root.optLong("sentryCount", 0),
                sentrySize = root.optLong("sentrySize", 0),
                sentryToday = root.optLong("sentryTodayCount", 0),
                proximityCount = root.optLong("proximityCount", 0),
                proximitySize = root.optLong("proximitySize", 0),
                proximityToday = root.optLong("proximityTodayCount", 0),
                replayCount = root.optLong("replayCount", 0),
                replaySize = root.optLong("replaySize", 0),
                replayToday = root.optLong("replayTodayCount", 0),
                warming = warmObj?.optBoolean("warming", false) ?: false,
                warmingDone = warmObj?.optInt("done", 0) ?: 0,
                warmingTotal = warmObj?.optInt("total", 0) ?: 0,
                hasDashcamClips = optFlag(root, "hasDashcamClips")
            )
        }
    }

    /** /api/recordings/places. Null on failure. */
    fun fetchPlaces(filter: Filter): List<PlaceBucket>? {
        return fetchJson("fetchPlaces", {
            val ctx = filter.toContextQuery()
            "$BASE_URL/api/recordings/places" + (if (ctx.isEmpty()) "" else "?$ctx")
        }) { root ->
            if (!root.optBoolean("success", false)) return@fetchJson null
            val arr = root.optJSONArray("places") ?: JSONArray()
            val out = ArrayList<PlaceBucket>(arr.length())
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                out.add(PlaceBucket(
                    key = r.optString("key", ""),
                    label = r.optString("label", ""),
                    count = r.optInt("count", 0)
                ))
            }
            out
        }
    }

    /** recordings.listGroupBy and recordings.listAdvanced, shared with the web list. */
    data class ListSettings(val group: String, val advanced: Boolean)

    /** Null when it can't be read. A config without a recordings section means Videos, advanced off. */
    fun fetchListSettings(): ListSettings? = daemonJson("/api/settings/unified")?.let(::parseListSettings)

    /** Advanced options count only outside the new interface's Simple mode, as everywhere else in the app. */
    internal fun parseListSettings(root: JSONObject): ListSettings? {
        if (!root.optBoolean("success", false)) return null
        val config = root.optJSONObject("config") ?: return null
        val rec = config.optJSONObject("recordings") ?: JSONObject()
        return ListSettings(
            group = if (rec.optString("listGroupBy") == "event") "event" else "video",
            advanced = rec.optBoolean("listAdvanced", false) &&
                !NavigationVisibilityPolicy.isSimple(config.optJSONObject("appearance"))
        )
    }

    fun saveListGroupBy(group: String): Boolean = daemonJson(
        "/api/settings/unified",
        JSONObject().put("section", "recordings").put("data", JSONObject().put("listGroupBy", group))
    )?.optBoolean("success", false) == true

    /** The clip was played: the same mark as the timeline and the web player save. */
    fun markWatched(clip: WatchedClip): Boolean = daemonJson(
        "/api/recordings/id/${enc(clip.id)}/watched",
        JSONObject().put("sizeBytes", clip.sizeBytes).put("mp4Mtime", clip.mp4Mtime)
    )?.optBoolean("success", false) == true

    /** POST /api/recordings/delete-events: each event's 360° video, then the dashcam front videos listed. */
    data class DeleteEventsResult(val deleted: Int, val failed: Int, val partial: Int, val firstStatus: String?)

    fun deleteEvents(ids: List<String>, partnerIds: List<String>): DeleteEventsResult? {
        val root = daemonJson(
            "/api/recordings/delete-events",
            JSONObject().put("ids", JSONArray(ids)).put("partnerIds", JSONArray(partnerIds))
        )?.takeIf { it.optBoolean("success", false) } ?: return null
        return DeleteEventsResult(
            deleted = root.optInt("deleted") + root.optInt("gone"),
            failed = root.optInt("failed"),
            partial = root.optInt("partial"),
            firstStatus = root.optJSONArray("results")?.optJSONObject(0)?.optString("status")
        )
    }

    /** GET [path], or POST [body] as JSON, through the daemon's authenticated client. Null on failure. */
    private fun daemonJson(path: String, body: JSONObject? = null): JSONObject? = try {
        val post = body != null
        val conn = DaemonHttpClient.open(path, if (post) "POST" else "GET", 2_000, if (post) 15_000 else 5_000)
        try {
            if (body != null) {
                val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            JSONObject(responseText(conn, conn.responseCode))
        } finally {
            conn.disconnect()
        }
    } catch (t: Throwable) {
        Log.w(TAG, "$path failed: ${t.message}")
        null
    }

    /**
     * DELETE /api/recordings/{filename}. Returns true on HTTP 200 with
     * {success:true}. Body of the DELETE response is otherwise ignored.
     */
    private fun deleteRecording(filename: String, absolutePath: String?): Boolean {
        val pathQuery = absolutePath
            ?.takeIf(String::isNotEmpty)
            ?.let { "?path=${enc(it)}" }
            .orEmpty()
        return deleteRecordingUrl(
            "$BASE_URL/api/recordings/${enc(filename)}$pathQuery",
            filename,
        )
    }

    fun deleteRecording(recording: RecordingFile): Boolean {
        val id = recording.recordingId
        if (!id.isNullOrEmpty()) {
            return deleteRecordingUrl(
                "$BASE_URL/api/recordings/id/${enc(id)}",
                recording.file.name,
            )
        }
        return deleteRecording(recording.file.name, recording.file.absolutePath)
    }

    private fun deleteRecordingUrl(url: String, label: String): Boolean {
        return try {
            if (label.isEmpty() || label.contains("..") || label.contains("/")) {
                return false
            }
            val req = Request.Builder()
                .url(url)
                .delete()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "deleteRecording HTTP ${resp.code} for $label")
                    return false
                }
                val body = resp.body?.string() ?: return false
                val obj = JSONObject(body)
                obj.optBoolean("success", false)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "deleteRecording failed: ${t.message}")
            false
        }
    }

    fun fetchThumbnail(url: String): ByteArray? {
        return try {
            val req = Request.Builder().url(absoluteUrl(url)).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val contentType = resp.header("Content-Type").orEmpty()
                if (!contentType.startsWith("image/")) return null
                resp.body?.bytes()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "fetchThumbnail failed: ${t.message}")
            null
        }
    }

    fun fetchTimelineForVideo(videoUrl: String): String? {
        val absoluteVideoUrl = absoluteUrl(videoUrl)
        if (!absoluteVideoUrl.contains("/video/")) return null
        return try {
            httpGet(absoluteVideoUrl.replaceFirst("/video/", "/api/events/"))
        } catch (t: Throwable) {
            Log.w(TAG, "fetchTimelineForVideo failed: ${t.message}")
            null
        }
    }

    /**
     * Create and download the same incident pack used by events.html.
     * The ZIP is streamed to disk because it can contain the source video.
     */
    fun createIncidentPack(
        recordingId: String,
        destinationDir: File
    ): IncidentPackDownload {
        if (!RECORDING_ID.matches(recordingId)) {
            return IncidentPackDownload(errorRes = R.string.toast_evidence_pack_unavailable)
        }

        var create: java.net.HttpURLConnection? = null
        return try {
            val connection = DaemonHttpClient.open(
                "/api/genai/incidents", "POST",
                connectTimeoutMs = 3_000,
                readTimeoutMs = 120_000
            )
            create = connection
            val payload = JSONObject()
                .put("recordingId", recordingId)
                .toString()
                .toByteArray(StandardCharsets.UTF_8)
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }

            val createCode = connection.responseCode
            val createBody = responseText(connection, createCode)
            if (createCode !in 200..299) {
                return IncidentPackDownload(
                    error = apiError(createBody),
                    errorRes = R.string.evidence_pack_error_create
                )
            }

            val packId = JSONObject(createBody).optString("id")
            if (!PACK_ID.matches(packId)) {
                return IncidentPackDownload(errorRes = R.string.evidence_pack_error_create)
            }
            downloadIncidentPack(packId, destinationDir)
        } catch (t: Throwable) {
            Log.w(TAG, "createIncidentPack failed: ${t.message}")
            IncidentPackDownload(errorRes = R.string.evidence_pack_error_create)
        } finally {
            create?.disconnect()
        }
    }

    private fun downloadIncidentPack(
        packId: String,
        destinationDir: File
    ): IncidentPackDownload {
        if ((!destinationDir.isDirectory && !destinationDir.mkdirs()) ||
            !destinationDir.canWrite()
        ) {
            return IncidentPackDownload(errorRes = R.string.evidence_pack_error_storage)
        }

        val target = File(destinationDir, "OverDrive-Incident-$packId.zip")
        val partial = File(destinationDir, "${target.name}.part")
        partial.delete()
        var download: java.net.HttpURLConnection? = null
        return try {
            val connection = DaemonHttpClient.open(
                "/api/genai/incidents/$packId/download", "GET",
                connectTimeoutMs = 3_000,
                readTimeoutMs = 300_000
            )
            download = connection
            val code = connection.responseCode
            if (code !in 200..299) {
                return IncidentPackDownload(
                    error = apiError(responseText(connection, code)),
                    errorRes = R.string.evidence_pack_error_download
                )
            }
            connection.inputStream.use { input ->
                partial.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedIOException("Evidence-pack download cancelled.")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (!isZip(partial)) {
                return IncidentPackDownload(errorRes = R.string.evidence_pack_error_invalid)
            }
            if (target.exists() && !target.delete()) {
                return IncidentPackDownload(errorRes = R.string.evidence_pack_error_storage)
            }
            if (!partial.renameTo(target)) {
                return IncidentPackDownload(errorRes = R.string.evidence_pack_error_storage)
            }
            IncidentPackDownload(file = target)
        } catch (t: Throwable) {
            Log.w(TAG, "downloadIncidentPack failed: ${t.message}")
            IncidentPackDownload(errorRes = R.string.evidence_pack_error_download)
        } finally {
            partial.delete()
            download?.disconnect()
        }
    }

    private fun responseText(
        connection: java.net.HttpURLConnection,
        responseCode: Int
    ): String {
        val stream = if (responseCode in 200..299) {
            connection.inputStream
        } else {
            connection.errorStream
        } ?: return ""
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun apiError(body: String): String? {
        return try {
            JSONObject(body).optString("error").takeIf(String::isNotBlank)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isZip(file: File): Boolean {
        if (file.length() < 4) return false
        val signature = ByteArray(4)
        file.inputStream().use {
            if (it.read(signature) != signature.size) return false
        }
        return signature.contentEquals(
            byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        )
    }

    // -------------------------------------------------------------------
    // Internals
    // -------------------------------------------------------------------

    /** Keep transport and parse failures at one boundary; callers interpret JSON status. */
    private inline fun <T> fetchJson(
        operation: String?,
        url: () -> String,
        parse: (JSONObject) -> T?
    ): T? {
        return try {
            val body = httpGet(url()) ?: return null
            parse(JSONObject(body))
        } catch (t: Throwable) {
            if (operation != null) Log.w(TAG, "$operation failed: ${t.message}")
            null
        }
    }

    private fun httpGet(url: String): String? {
        val req = Request.Builder().url(url).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "GET $url -> HTTP ${resp.code}")
                // 503 is the daemon's structured "recordings index is down"
                // reply and carries a JSON body ({indexUnavailable:true,
                // retryAfterMs}). Return it so callers can distinguish a
                // transient index outage — which should be RETRIED — from the
                // daemon being unreachable, which falls back to a direct-FS
                // scan. Dropping the body here made every index outage look
                // like an unreachable daemon: the library fragment latched
                // into no-pagination fallback mode with no retry, and on
                // SD/USB installs (unreadable from the app UID) that meant a
                // permanently empty library.
                if (resp.code == 503) return resp.body?.string()
                return null
            }
            return resp.body?.string()
        }
    }

    private fun optFlag(root: JSONObject, key: String): Boolean? =
        if (root.has(key) && !root.isNull(key)) root.optBoolean(key) else null

    private fun enc(s: String): String =
        try {
            URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        } catch (_: Throwable) {
            s
        }

    private fun absoluteUrl(url: String): String = when {
        url.startsWith("http://") || url.startsWith("https://") -> url
        url.startsWith("/") -> BASE_URL + url
        else -> "$BASE_URL/$url"
    }

    /**
     * Map one JSON row from /api/recordings to a {@link RecordingFile}.
     * Sidecar fields are optional — legacy clips emit only the base keys.
     */
    internal fun jsonToRecording(rec: JSONObject): RecordingFile? {
        val name = rec.optString("filename").takeIf { it.isNotEmpty() } ?: return null
        val absPath = rec.optString("path").takeIf { it.isNotEmpty() } ?: return null
        val typeStr = rec.optString("type", "normal")
        val type = when (typeStr) {
            "sentry" -> RecordingFile.RecordingType.SENTRY
            "proximity" -> RecordingFile.RecordingType.PROXIMITY
            "oemDashcam" -> RecordingFile.RecordingType.OEM_DASHCAM
            "replay" -> RecordingFile.RecordingType.REPLAY
            else -> RecordingFile.RecordingType.NORMAL
        }
        val cameraId = rec.optInt("cameraId", 0)
        val timestamp = rec.optLong("timestamp", 0L)
        val sizeBytes = rec.optLong("size", 0L)

        val peakSeverity = rec.optString("peakSeverity").takeIf { it.isNotEmpty() }
        val peakProximity = rec.optString("peakProximity").takeIf { it.isNotEmpty() }
        val personCount = rec.optInt("personCount", 0)
        val vehicleCount = rec.optInt("vehicleCount", 0)
        val bikeCount = rec.optInt("bikeCount", 0)
        val animalCount = rec.optInt("animalCount", 0)

        // heroThumbnailUrl is "/thumb/<heroName>" — extract the filename
        // and resolve to an actual File via the same dir-search the
        // direct-FS path uses. The hero JPEG sits next to the mp4, so we
        // first try the mp4's parent dir, then fall back to the storage
        // mirrors. If we can't find it on disk, leave heroThumbnailFile
        // null — adapters tolerate that and fall back to the daemon's
        // thumbnail endpoint anyway.
        val heroName = rec.optString("heroThumbnailName").takeIf { it.isNotEmpty() }
            ?: rec.optString("heroThumbnailUrl").takeIf { it.isNotEmpty() }
        val heroThumbnailFile = heroName?.let { resolveHeroJpeg(it, absPath) }
        val thumbnailUrl = rec.optString("heroThumbnailUrl")
            .takeIf { it.isNotEmpty() }
            ?: rec.optString("thumbnailUrl").takeIf { it.isNotEmpty() }
        val videoUrl = rec.optString("videoUrl").takeIf { it.isNotEmpty() }

        val actorsArr = rec.optJSONArray("actors")
        val actorClasses = if (actorsArr != null && actorsArr.length() > 0) {
            val list = ArrayList<String>(actorsArr.length())
            for (i in 0 until actorsArr.length()) {
                val a = actorsArr.optJSONObject(i) ?: continue
                val c = a.optString("class").takeIf { it.isNotEmpty() } ?: continue
                list.add(c)
            }
            list
        } else emptyList()

        val placeObj = rec.optJSONObject("place")
        val placeShortLabel = placeObj?.optString("short")?.takeIf { it.isNotEmpty() }
        val placeMediumLabel = placeObj?.optString("medium")?.takeIf { it.isNotEmpty() }
        val placeDisplayName = placeObj?.optString("displayName")?.takeIf { it.isNotEmpty() }
        val placeCountryCode = placeObj?.optString("countryCode")?.takeIf { it.isNotEmpty() }
        val placeSource = placeObj?.optString("source")?.takeIf { it.isNotEmpty() }

        val startLat = if (rec.has("startLat") && !rec.isNull("startLat")) rec.optDouble("startLat") else null
        val startLng = if (rec.has("startLng") && !rec.isNull("startLng")) rec.optDouble("startLng") else null

        // Server-side bucket label ("Today" / "Yesterday" / "MMM d, yyyy"),
        // emitted by RecordingsIndex.bucketLabelFor(ts). Passing it through
        // lets RecordingSectionHeaderDecoration skip its own date math.
        val bucketLabel = rec.optString("bucketLabel", "").takeIf { it.isNotEmpty() }

        // Per-clip storage tag (INTERNAL / SD_CARD / USB), classified
        // server-side from the path. Absent on legacy daemon builds → null,
        // adapter omits the badge.
        val storageType = rec.optString("storage").takeIf { it.isNotEmpty() }

        // Events mode: the dashcam front videos a 360° video owns come as full rows.
        val partnerArr = rec.optJSONArray("partners")
        val partners = if (partnerArr == null) emptyList() else (0 until partnerArr.length()).mapNotNull { i ->
            val p = partnerArr.optJSONObject(i) ?: return@mapNotNull null
            // A partner's own span is its duration (the "Dashcam front" details row).
            val span = if (p.has("start") && p.has("end")) p.optLong("end") - p.optLong("start") else 0L
            jsonToRecording(p)?.let { if (span > 0L) it.copy(durationMs = span) else it }
        }

        return RecordingFile(
            file = File(absPath),
            cameraId = cameraId,
            timestamp = timestamp,
            durationMs = 0L,
            sizeBytes = sizeBytes,
            type = type,
            peakSeverity = peakSeverity,
            peakProximity = peakProximity,
            personCount = personCount,
            vehicleCount = vehicleCount,
            bikeCount = bikeCount,
            animalCount = animalCount,
            heroThumbnailFile = heroThumbnailFile,
            actorClasses = actorClasses,
            placeShortLabel = placeShortLabel,
            placeMediumLabel = placeMediumLabel,
            placeDisplayName = placeDisplayName,
            placeCountryCode = placeCountryCode,
            placeSource = placeSource,
            startLat = startLat,
            startLng = startLng,
            bucketLabel = bucketLabel,
            storageType = storageType,
            recordingId = rec.optString("id").takeIf { it.isNotEmpty() },
            mp4Mtime = rec.optLong("mp4Mtime", 0L),
            watched = rec.optBoolean("watched", false),
            videoUrl = videoUrl?.let(::absoluteUrl),
            thumbnailUrl = thumbnailUrl?.let(::absoluteUrl),
            deleteUrl = rec.optString("deleteUrl").takeIf { it.isNotEmpty() }?.let(::absoluteUrl),
            eventUrl = rec.optString("eventUrl").takeIf { it.isNotEmpty() }?.let(::absoluteUrl),
            available = rec.optBoolean("available", true),
            partners = partners,
            eventSize = rec.optLong("eventSize", sizeBytes),
            overlapsNext = rec.optBoolean("overlapsNext", false),
            offsetMs = if (rec.has("offsetMs")) rec.optLong("offsetMs") else null,
            pairPending = rec.optBoolean("pairPending", false)
        )
    }

    /**
     * Resolve "/thumb/<heroName>" against the mp4's parent dir first
     * (where ThumbnailBuffer writes), then storage mirrors. Returns null
     * when the JPEG isn't on disk — adapters tolerate null and use the
     * daemon's /thumb/ endpoint.
     */
    private fun resolveHeroJpeg(heroUrl: String, mp4AbsPath: String): File? {
        return try {
            val heroPath = heroUrl.substringBefore('?')
            val slash = heroPath.lastIndexOf('/')
            val heroName = if (slash >= 0 && slash + 1 < heroPath.length)
                heroPath.substring(slash + 1) else heroPath
            if (heroName.isEmpty() || heroName.contains("..") || heroName.contains("/")) return null

            // Try the mp4's parent first — most heros sit right next to it.
            val mp4Parent = File(mp4AbsPath).parentFile
            if (mp4Parent != null) {
                val sibling = File(mp4Parent, heroName)
                if (sibling.exists() && sibling.length() > 0 && sibling.canRead()) return sibling
            }

            // Fallback: storage mirrors. Same dir search the daemon does.
            val sm = com.overdrive.app.storage.StorageManager.getInstance()
            val all = sm.allRecordingsDirs + sm.allSurveillanceDirs + sm.allProximityDirs
            for (dir in all) {
                val f = File(dir, heroName)
                if (f.exists() && f.length() > 0 && f.canRead()) return f
            }
            null
        } catch (_: Throwable) {
            null
        }
    }
}
