package com.overdrive.app.navmap

import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONObject
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Whether a route is being navigated, for automations (#2710): the OverDrive map's trip ([NavSession]), or turns in Google
 * Maps' or Waze's notification. Only the app process sees either, so it tells the daemon (automation.condition.RouteEvent).
 * Main process only; any thread.
 */
object RouteSignal {
    const val OVERDRIVE_MAP = "roadsense"

    /** A new destination or a reroute puts the next route in place within this time. */
    const val SETTLE_MS = 5_000L

    /** The app still runs but shows no turn: it reroutes, has no GPS, or has arrived. */
    const val NO_TURN_MS = 60_000L
    private const val START_CHECK_MS = 60_000L

    private val work = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "RouteSignal").apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(5L, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val relay = RouteRelay(
        now = { System.nanoTime() / 1_000_000L },
        later = { ms, step -> work.schedule(step, ms, TimeUnit.MILLISECONDS) },
        send = ::post,
    )

    /** The app started: a route from before that nothing guides any more has ended. */
    fun start() {
        work.schedule({ relay.checkAfterStart() }, START_CHECK_MS, TimeUnit.MILLISECONDS)
    }

    /** [source] guides now; as often as it likes. */
    fun running(source: String) = work.execute { relay.running(source) }

    /** [source] shows no route any more: it ended, unless [source] guides again within [afterMs]. */
    fun ended(source: String, afterMs: Long) = work.execute { relay.ended(source, afterMs) }

    private fun post(word: String): Boolean {
        var connection: java.net.HttpURLConnection? = null
        return try {
            connection = DaemonHttpClient.open("/api/automations/event", "POST", 2000, 3000)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            val body = JSONObject().put("event", "routeGuidance").put("value", word).toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            connection.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }
}

/**
 * What [RouteSignal] tells the daemon, and when: "started" and "ended" once each, repeated only until they arrive, and
 * "running" every minute while a route runs, so that a restarted daemon knows it again. All calls on one thread.
 */
internal class RouteRelay(
    private val now: () -> Long,
    private val later: (Long, () -> Unit) -> Unit,
    private val send: (String) -> Boolean,
) {
    /** The sources that guide, each with the time it counts as ended ([RUNS] while it does). */
    private val sources = HashMap<String, Long>()
    private var runs = false
    private var owed: String? = null
    private var tries = 0
    private var turn = 0

    fun running(source: String) {
        sources[source] = RUNS
        settle()
    }

    fun ended(source: String, afterMs: Long) {
        val end = now() + afterMs
        if ((sources[source] ?: return) <= end) return
        sources[source] = end
        later(afterMs, ::settle)
    }

    fun checkAfterStart() {
        if (!runs) say("ended")
    }

    private fun settle() {
        val time = now()
        sources.values.removeAll { it <= time }
        if (sources.isNotEmpty() == runs) return
        runs = !runs
        say(if (runs) "started" else "ended")
    }

    private fun say(word: String) {
        owed = word
        tries = TRIES
        tell()
    }

    private fun tell() {
        val mine = ++turn
        val word = owed ?: if (runs) "running" else return
        if (send(word) || owed != null && --tries == 0) owed = null
        if (owed != null || runs) later(if (owed != null) RETRY_MS else BEAT_MS) { if (mine == turn) tell() }
    }

    companion object {
        private const val RUNS = Long.MAX_VALUE
        const val BEAT_MS = 60_000L
        const val RETRY_MS = 15_000L
        const val TRIES = 20
    }
}
