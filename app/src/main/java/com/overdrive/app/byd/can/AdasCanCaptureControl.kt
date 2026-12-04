package com.overdrive.app.byd.can

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.function.LongSupplier

/** The capture's flag file: read whole (it is tiny), replaced through a rename, never followed into a directory. */
internal object CaptureFlag {
    private const val MAX_BYTES = 4096L

    /** The flag's text, or null when it is absent, too large or unreadable. */
    fun read(flag: File): String? = try {
        if (!flag.isFile || flag.length() > MAX_BYTES) null else flag.readText()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    fun write(flag: File, text: String): Boolean = try {
        val tmp = File(flag.path + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(flag) || run {
            tmp.delete()
            false
        }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun delete(flag: File): Boolean = flag.delete() || !flag.exists()
}

/**
 * Turns the raw capture on while a flag file exists, so `adb shell touch` starts it and `rm` stops it; the debug route
 * writes the same file. The flag holds the request and the recording time spent, so a daemon restart or a new ignition
 * resumes it until its budget is used, and then the flag goes. While no flag exists the cost is one stat every 2 s on
 * the monitor's tick and nothing on the frame path.
 *
 * By default a request records only while the gear is out of P: it waits, armed, until the gear leaves P, pauses (its
 * time saved) once the gear has been back in P for [PARK_PAUSE_MS], and resumes as a new session the next time the gear
 * leaves P, so a parked test session with the ignition on spends nothing. An unknown gear never starts a session and
 * never pauses one. `start=now` records from ignition instead.
 *
 * Extra research slots (debug builds only) are first only routed, for 3 s: one that already delivers frames belongs to
 * another app and is recorded but never added or removed. The rest are added as owned, marked entries, and removed
 * before their routes go, when the capture stops or the reports go off; a crash leaves markers that the table reclaims.
 *
 * [tick] and [end] run on the monitor's worker under its io lock; [status], [request] and [cancel] on any thread.
 */
internal class AdasCanCaptureControl(
    val flag: File,
    val dir: File,
    private val debugBuild: Boolean,
    private val ego: CaptureEgo?,
    private val nanos: LongSupplier,
    private val wallMs: LongSupplier,
    private val pump: CapturePump,
    private val log: (String) -> Unit,
    private val host: Host,
) {
    internal interface Host {
        /** Points the frame path at [session], or at nothing. */
        fun record(session: CaptureSession?)

        /** Demands [groups] for the capture, or releases its demand for null. */
        fun demand(groups: Set<AdasCanGroup>?)

        /** Routes [keys]' frames to the monitor as well; closing removes the routes. */
        @Throws(Exception::class)
        fun route(keys: Collection<CanKey>): AutoCloseable

        /** Frames heard for [key] this ignition, owned or not. */
        fun heard(key: CanKey): Long

        /** Makes the table entries match the demands and [ownedExtras] now. */
        fun reconcile()
    }

    /** Whether a capture may register the extra research slots: debug builds only. */
    val extraSlotsAllowed: Boolean get() = debugBuild

    @Volatile private var nextCheckMs = 0L
    @Volatile private var live = false
    @Volatile private var session: CaptureSession? = null
    @Volatile private var last: CaptureSession? = null
    @Volatile private var probing = false
    /** The extra slots this capture added to the table; the monitor owns them with its own entries. */
    @Volatile var ownedExtras: Set<CanKey> = emptySet()
        private set
    @Volatile private var foreignExtras: Set<CanKey> = emptySet()
    /** The request that is armed but waiting for the gear to leave P. */
    @Volatile private var waitingFor: CaptureRequest? = null

    // Worker thread only.
    private var current: CaptureRequest? = null
    private var ignoredText: String? = null
    private var startedAtMs = 0L
    private var spentAtStart = 0L
    private var savedAtMs = 0L
    // Whether this session wrote its spent time into the flag: a flag of the same request without one is new.
    private var saved = false
    private var route: AutoCloseable? = null
    private var probeUntilMs = 0L
    private var heardAtProbe: Map<CanKey, Long> = emptyMap()
    // When the running session last saw the gear out of P (or unknown).
    private var outOfPAtMs = 0L

    /** One monitor tick while the reports are on. */
    fun tick(now: Long) {
        live = true
        val checking = now >= nextCheckMs
        if (checking) {
            nextCheckMs = now + CHECK_MS
            check(now)
        }
        val s = session ?: return
        val request = current ?: return
        s.failure?.let { return stop(now, "write failed ($it)", removeFlag = true) }
        val used = spentAtStart + (now - startedAtMs)
        if (used >= request.budgetMs) return stop(now, "its ${request.minutes} min are recorded", removeFlag = true)
        if (checking && request.startOnDrive && parkedLongEnough(now)) {
            save(request, used, now)
            return stop(now, "the gear is in P; it resumes when the gear leaves P", removeFlag = false)
        }
        if (now - savedAtMs >= SAVE_MS) save(request, used, now)
        if (probing && now >= probeUntilMs) settleExtras()
    }

    /** The reports went off: the session ends and resumes with the next ignition. The table already removed every entry. */
    fun end(now: Long) {
        live = false
        probing = false
        waitingFor = null
        ownedExtras = emptySet()
        closeRoute()
        val s = session ?: return
        val request = current
        session = null
        current = null
        nextCheckMs = 0L
        host.record(null)
        host.demand(null)
        pump.stop(s)
        last = s
        val used = spentAtStart + (now - startedAtMs)
        if (request != null) save(request, used, now)
        log("Capture paused with the reports after ${CaptureSession.duration((now - startedAtMs) * 1_000_000L)}; it resumes with the ignition")
    }

    /** Writes the flag for [request] with nothing spent; the next tick starts it. */
    fun request(request: CaptureRequest): Boolean = CaptureFlag.write(flag, request.withSpent(0L).format()).also { nextCheckMs = 0L }

    /** Removes the flag; the next tick stops the capture. */
    fun cancel(): Boolean = CaptureFlag.delete(flag).also { nextCheckMs = 0L }

    private fun check(now: Long) {
        val text = CaptureFlag.read(flag)
        val problems = ArrayList<String>()
        val wanted = text?.let { CaptureRequest.parse(it, problems) }
        if (problems.isNotEmpty() && text != ignoredText) {
            ignoredText = text
            log("Capture flag: ignored ${problems.joinToString("; ")}")
        }
        if (wanted == null && waitingFor != null) {
            waitingFor = null
            log("Capture disarmed: the flag was removed before the gear left P")
        }
        if (wanted == current && (wanted == null || wanted.spentMs > 0 || !saved)) return
        if (current != null) stop(now, if (wanted == null) "the flag was removed" else "the request changed", removeFlag = false)
        if (wanted != null) start(wanted, now)
    }

    private fun start(request: CaptureRequest, now: Long) {
        // The last session's thread may still be writing its tail; its files must not race the new ones.
        if (pump.busy()) {
            nextCheckMs = now + RETRY_MS
            return
        }
        val left = request.budgetMs - request.spentMs
        if (left <= 0) {
            log("Capture budget of ${request.minutes} min already recorded; removing the flag")
            CaptureFlag.delete(flag)
            return
        }
        if (request.startOnDrive && gearOutOfP() != true) {
            // Retried on every check, so it starts within CHECK_MS of the gear leaving P.
            if (waitingFor != request) {
                waitingFor = request
                log("Capture armed: $request, ${left / 1_000L} s left; waiting for the gear to leave P")
            }
            return
        }
        waitingFor = null
        outOfPAtMs = now
        if (request.extra && !debugBuild) log("Capture extra slots need a debug build; recording without them")
        val extras = request.extra && debugBuild
        val files = CaptureFiles(dir, request.capBytes)
        val s = CaptureSession(files.nextSession(), request, extras, files, ego, nanos, wallMs, debugBuild, log)
        current = request
        session = s
        startedAtMs = now
        spentAtStart = request.spentMs
        savedAtMs = now
        saved = false
        foreignExtras = emptySet()
        // Recording before the demand, so the first frames its entries bring are kept.
        pump.start(s)
        host.record(s)
        host.demand(request.groups())
        log("Capture on: $request, ${left / 1_000L} s left; writing ${dir.path}/${CaptureFormat.name(s.number, 0).replace("-000.", "-*.")}")
        if (extras) startProbe(now)
    }

    /** True out of P, false in P, null while the gear is unknown. */
    private fun gearOutOfP(): Boolean? {
        val gear = try {
            ego?.gear() ?: -1
        } catch (_: Exception) {
            -1
        }
        return if (gear < 0) null else gear != GEAR_P
    }

    // A session pauses only on a gear read as P for PARK_PAUSE_MS; a brief P or an unknown gear keeps it recording.
    private fun parkedLongEnough(now: Long): Boolean {
        if (gearOutOfP() != false) {
            outOfPAtMs = now
            return false
        }
        return now - outOfPAtMs >= PARK_PAUSE_MS
    }

    private fun startProbe(now: Long) {
        // Counted before the routes exist, so the first frame another app's entry sends after them is seen.
        heardAtProbe = CaptureRequest.EXTRA_KEYS.associateWith { host.heard(it) }
        route = try {
            host.route(CaptureRequest.EXTRA_KEYS)
        } catch (e: Exception) {
            log("Capture extra slots unavailable (${e.javaClass.simpleName})")
            return
        }
        probeUntilMs = now + PROBE_MS
        probing = true
    }

    private fun settleExtras() {
        probing = false
        val foreign = CaptureRequest.EXTRA_KEYS.filterTo(LinkedHashSet()) { host.heard(it) > (heardAtProbe[it] ?: 0L) }
        foreignExtras = foreign
        ownedExtras = CaptureRequest.EXTRA_KEYS.filterTo(LinkedHashSet()) { it !in foreign }
        host.reconcile()
        log("Capture extra slots: adding ${ownedExtras.joinToString(",").ifEmpty { "none" }}; " +
            if (foreign.isEmpty()) "none was in the table" else "already in the table, left alone: ${foreign.joinToString(",")}")
    }

    // Entries before their routes, as the monitor removes its own before its listener. A flag that was removed or
    // rewritten is left as it is; one whose budget is spent, or whose files cannot be written, goes.
    private fun stop(now: Long, reason: String, removeFlag: Boolean) {
        val s = session ?: return
        session = null
        current = null
        probing = false
        host.record(null)
        if (ownedExtras.isNotEmpty()) {
            ownedExtras = emptySet()
            host.reconcile()
        }
        closeRoute()
        host.demand(null)
        pump.stop(s)
        last = s
        if (removeFlag) CaptureFlag.delete(flag)
        log("Capture off: $reason, after ${CaptureSession.duration((now - startedAtMs) * 1_000_000L)}")
    }

    private fun closeRoute() {
        val r = route ?: return
        route = null
        try {
            r.close()
        } catch (_: Exception) {
            // The bus forgets the routes even when it cannot remove its SDK listener.
        }
    }

    // Only while the flag still holds this request: a new request or a removal is never overwritten.
    private fun save(request: CaptureRequest, used: Long, now: Long) {
        savedAtMs = now
        val text = CaptureFlag.read(flag) ?: return
        if (CaptureRequest.parse(text) != request) return
        if (CaptureFlag.write(flag, request.withSpent(used).format())) saved = true
    }

    /** The flag, the running and the last session, the extra slots and the files, for the debug route. */
    fun status(): JSONObject {
        val json = JSONObject()
        json.put("flag", flag.path).put("dir", dir.path).put("extraSlotsAllowed", debugBuild).put("reportsOn", live)
        val text = CaptureFlag.read(flag)
        json.put("requested", text != null)
        if (text != null) json.put("request", requestJson(CaptureRequest.parse(text)))
        val s = session
        json.put("active", s != null)
        if (s != null) json.put("session", sessionJson(s))
        last?.let { json.put("last", sessionJson(it).put("summary", JSONArray(it.summary))) }
        json.put("extraSlots", JSONObject()
            .put("probing", probing)
            .put("owned", JSONArray(ownedExtras.map { it.toString() }))
            .put("alreadyPresent", JSONArray(foreignExtras.map { it.toString() })))
        val files = CaptureFiles(dir, Long.MAX_VALUE).list()
        json.put("files", JSONArray(files.map { JSONObject().put("name", it.name).put("bytes", it.length()) }))
        json.put("totalBytes", files.sumOf { it.length() })
        val waiting = waitingFor
        json.put("waitingForDrive", s == null && waiting != null)
        if (text != null && s == null && !live) json.put("note", "starts once the ADAS reports are on (ignition on, DiLink 3/4)")
        else if (s == null && waiting != null) json.put("note", "armed; starts when the gear leaves P")
        return json
    }

    private fun sessionJson(s: CaptureSession) = JSONObject()
        .put("number", s.number)
        .put("request", requestJson(s.request))
        .put("extraSlots", s.extras)
        .put("frames", s.written)
        .put("bytes", s.bytes)
        .put("dropped", s.ring.dropped())
        .put("segments", JSONArray(s.segments))
        .put("failure", s.failure ?: JSONObject.NULL)

    companion object {
        const val FLAG_NAME = "overdrive_adas_capture.flag"
        const val DIR_NAME = "overdrive_adas_capture"
        const val CHECK_MS = 2_000L
        const val RETRY_MS = 500L
        const val SAVE_MS = 30_000L
        const val PROBE_MS = 3_000L
        /** How long the gear must stay in P before a drive-only session pauses. */
        const val PARK_PAUSE_MS = 15_000L
        /** The raw SDK gear for P (GearMonitor.GEAR_P). */
        const val GEAR_P = 1

        fun requestJson(r: CaptureRequest): JSONObject = JSONObject()
            .put("minutes", r.minutes)
            .put("mb", r.capBytes / CaptureRequest.MB)
            .put("ids", r.idsText())
            .put("extraSlots", r.extra)
            .put("start", if (r.startOnDrive) "drive" else "now")
            .put("spentMs", r.spentMs)
    }
}

/**
 * `GET /api/debug/adas/can-capture` returns the status. `POST` with `{"action":"start","minutes":20,"mb":20,
 * "ids":"295,291,418","extraSlots":true,"start":"drive"}` writes the flag (fields optional; `"start":"now"` records
 * from ignition instead of only out of P), `{"action":"stop"}` removes it. The server
 * puts the POST behind a real session and a same-site origin; nothing here takes a path from the caller.
 */
object AdasCanCaptureApi {
    class Response(@JvmField val status: Int, @JvmField val json: String)

    @JvmStatic
    fun respond(method: String, body: String?, monitor: AdasCanMonitor?): Response {
        val control = monitor?.captureControl
            ?: return error(409, "ADAS CAN reports are not available on this unit")
        return when (method) {
            "GET" -> Response(200, control.status().toString())
            "POST" -> try {
                post(body, control)
            } catch (refused: IllegalArgumentException) {
                error(400, refused.message ?: "bad request")
            }
            else -> error(405, "use GET or POST")
        }
    }

    private fun post(body: String?, control: AdasCanCaptureControl): Response {
        val json = try {
            JSONObject(body?.takeIf { it.isNotBlank() } ?: "{}")
        } catch (_: JSONException) {
            throw IllegalArgumentException("the body must be a JSON object")
        }
        when (json.opt("action")) {
            "start" -> if (!control.request(startRequest(json, control))) return error(500, "cannot write ${control.flag.path}")
            "stop" -> if (!control.cancel()) return error(500, "cannot remove ${control.flag.path}")
            else -> throw IllegalArgumentException("action must be start or stop")
        }
        return Response(200, control.status().toString())
    }

    private fun startRequest(json: JSONObject, control: AdasCanCaptureControl): CaptureRequest {
        val minutes = whole(json, "minutes", CaptureRequest.DEFAULT_MINUTES.toLong())
        require(minutes in 1..CaptureRequest.MAX_MINUTES) { "minutes must be 1..${CaptureRequest.MAX_MINUTES}" }
        val mb = whole(json, "mb", CaptureRequest.DEFAULT_MB)
        require(mb in 1..CaptureRequest.MAX_MB) { "mb must be 1..${CaptureRequest.MAX_MB}" }
        val idsText = json.opt("ids")
        require(idsText == null || idsText is String) { "ids must be a string" }
        val ids = (idsText as String?)?.takeIf { it.isNotBlank() }?.let {
            requireNotNull(CaptureRequest.parseIds(it)) { "ids must be hex IDs or id/mux keys, comma separated, or all" }
        }
        val extra = json.opt("extraSlots") ?: false
        require(extra is Boolean) { "extraSlots must be true or false" }
        require(!extra || control.extraSlotsAllowed) { "extra slots need a debug build" }
        val start = json.opt("start") ?: "drive"
        require(start == "drive" || start == "now") { "start must be drive or now" }
        return CaptureRequest(minutes.toInt(), mb * CaptureRequest.MB, ids?.first ?: CaptureRequest.DEFAULT_IDS,
            ids?.second ?: emptySet(), ids?.third ?: false, extra, startOnDrive = start == "drive")
    }

    private fun whole(json: JSONObject, name: String, default: Long): Long {
        val v = json.opt(name) ?: return default
        require(v is Number && v.toDouble() == Math.floor(v.toDouble()) && !v.toDouble().isInfinite()) { "$name must be a whole number" }
        return v.toLong()
    }

    private fun error(status: Int, message: String) = Response(status, JSONObject().put("error", message).toString())
}
