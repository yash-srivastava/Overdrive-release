package com.overdrive.app.navmap.cluster

import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import com.overdrive.app.R
import com.overdrive.app.navmap.NavSession
import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONObject

/**
 * A Trip Briefing's map on the instrument cluster, as the app sees it: where it would go (the daemon's `place`), what to
 * ask the driver for it, and the word to the daemon that the trip goes on and ends, so a layout whose place the map took
 * comes back. The requests run on the caller's worker thread.
 */
object ClusterTripMap {
    /** The whole cluster: no layout of the driver's is on it. */
    const val FREE = "free"
    /** OverDrive Map is in the driver's layout already. */
    const val SHOWN = "shown"
    /** The driver's layout has a place for it. */
    const val LAYOUT = "layout"
    /** The driver's layout has none: the map would take the whole cluster from it. */
    const val TAKEOVER = "takeover"
    /** The trip's map has the whole cluster, or is about to; the driver's layout comes back after the trip. */
    const val LENT = "lent"
    /** Layouts has the cluster and lets no other map in. */
    const val BLOCKED = "blocked"

    private const val STATUS = "/api/navmap/cluster/status"

    /** How often the daemon hears that the trip goes on. */
    const val BEAT_MS = 60_000L

    enum class Question(@StringRes val line: Int, @StringRes val yes: Int, val clip: String, val showMs: Long, val takesCluster: Boolean) {
        SHOW(R.string.roadsense_map_cluster_offer, R.string.roadsense_map_cluster_show, "brief_cluster_offer", 15_000L, false),
        TAKE_OVER(R.string.roadsense_map_cluster_takeover, R.string.roadsense_map_cluster_takeover_show,
            "brief_cluster_takeover", 20_000L, true),
    }

    enum class Shown { YES, NEEDS_TAKEOVER, FAILED }

    /** What to ask before the map goes to the cluster now; null when it is there already or can't come. */
    fun question(): Question? = question(request(STATUS))

    internal fun question(status: JSONObject?): Question? = when (status?.optString("place")) {
        SHOWN, BLOCKED -> null
        TAKEOVER -> Question.TAKE_OVER
        else -> if (status?.optBoolean("projecting") == true) null else Question.SHOW
    }

    /** The driver's yes: the map goes into the layout, or ([takeOver]) in its place until the trip is over. */
    fun show(takeOver: Boolean): Shown {
        val answer = request("/api/navmap/cluster/start", JSONObject().put("trip", true).put("takeOver", takeOver))
        if (follows(answer)) main.post { watch.start() }
        return shown(answer, takeOver) { request(STATUS) }
    }

    /** A layout can take longer to let go of the cluster than the yes waits for its [answer]: then the daemon's [status] says. */
    internal fun shown(answer: JSONObject?, takeOver: Boolean, status: () -> JSONObject?): Shown = result(answer ?: status(), takeOver)

    internal fun result(reply: JSONObject?, takeOver: Boolean): Shown = when {
        reply == null -> Shown.FAILED
        // [LENT] and not up yet: on its way. A map that could not start has given the cluster back already.
        reply.optBoolean("projecting") || hasMap(reply) -> Shown.YES
        reply.optString("place") == TAKEOVER && !takeOver -> Shown.NEEDS_TAKEOVER
        else -> Shown.FAILED
    }

    /** The map the yes brought goes when the trip ends; with no answer it may be up all the same. */
    internal fun follows(reply: JSONObject?): Boolean = reply == null || hasMap(reply)

    /** A trip restored after the app's restart: the map it still has on the cluster is followed to the trip's end again. */
    fun goesOn() {
        if (goesOn(request(STATUS))) main.post { watch.start() }
    }

    internal fun goesOn(status: JSONObject?): Boolean = status != null && hasMap(status)

    private fun hasMap(status: JSONObject) = status.optString("place").let { it == SHOWN || it == LENT }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val watch by lazy {
        TripWatch({ ms, r -> main.postDelayed(r, ms) }, { r -> main.removeCallbacks(r) }, { on, heard ->
            Thread({
                val ok = request("/api/navmap/cluster/trip", JSONObject().put("on", on)) != null
                main.post { heard(ok) }
            }, "ClusterTripMap").apply { isDaemon = true }.start()
        })
    }

    private fun request(path: String, body: JSONObject? = null): JSONObject? = try {
        val conn = DaemonHttpClient.open(path, if (body == null) "GET" else "POST", 1_500, if (body == null) 2_000 else 8_000)
        try {
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            if (conn.responseCode !in 200..299) null
            else JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        } finally {
            conn.disconnect()
        }
    } catch (_: Throwable) {
        null
    }
}

/**
 * Follows the trip whose map went to the cluster: the daemon hears each minute that it goes on, and that it is over. A
 * new destination right after the old one, and a map that comes back with its trip, are no end. Main thread, where
 * [tell] answers too.
 */
internal class TripWatch(
    private val later: (Long, Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val tell: (on: Boolean, heard: (Boolean) -> Unit) -> Unit,
) : NavSession.Listener {
    private var on = false
    private var ends = 0

    private val beat = object : Runnable {
        override fun run() {
            tell(true) {}
            later(ClusterTripMap.BEAT_MS, this)
        }
    }

    private val sayEnd = object : Runnable {
        override fun run() {
            ends++
            tell(false) { heard -> if (!heard && !on && ends < END_TRIES) later(END_RETRY_MS, this) }
        }
    }

    private val over = Runnable {
        on = false
        NavSession.removeListener(this)
        cancel(beat)
        ends = 0
        sayEnd.run()
    }

    fun start() {
        cancel(sayEnd)
        if (on) return
        on = true
        later(ClusterTripMap.BEAT_MS, beat)
        // (hears the trip as it is now, so one already over ends)
        NavSession.addListener(this)
    }

    override fun onNavStateChanged(state: NavSession.State) {
        cancel(over)
        if (state.route == null) later(if (NavSession.tripEnded) ENDED_MS else AWAY_MS, over)
    }

    private companion object {
        const val ENDED_MS = 5_000L
        /** The map closed with its trip still on: opened again by then, it goes on. */
        const val AWAY_MS = 30_000L
        const val END_TRIES = 3
        const val END_RETRY_MS = 5_000L
    }
}
