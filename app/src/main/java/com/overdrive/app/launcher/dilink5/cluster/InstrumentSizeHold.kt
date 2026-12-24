package com.overdrive.app.launcher.dilink5.cluster

import com.overdrive.app.monitor.GearMonitor
import java.util.Locale

/**
 * A running Sealion 7 projection keeps the instrument at Full (owner, 2026-12-22). A panel read that shows another size,
 * whether the car, a button on the wheel or the settings screen chose it, is asked back at once, each time it happens: the
 * instrument answers the wheel's return button itself and closes our picture with it (log 79AY6SGA), and nothing on this
 * side can stop that. Requests that do not bring Full back follow the [CarPlayClusterArbiter.Backoff]'s pace, in any gear
 * and without an end, and so do those the instrument takes and drops again within a second, time after time. A gear change
 * starts it over: the car may take in one gear what it refused in another. While the session yielded to a phone map nothing
 * is asked.
 *
 * A Full with the instrument's own picture on it ([InstrumentPicture.HIDDEN]) is a loss like any other size.
 *
 * [straight]: the instrument hears a request directly, so it is asked at once. Elsewhere the car's own change is left alone for a
 * second first. [again]: it hears that a map is open as well. That is said once more a second later whatever the setting reads:
 * our own request writes that, and an instrument that was still closing has missed the rest. Else the setting is believed.
 * Pure; the panel watch's thread only, [status], [waiting] and [askNow] apart.
 */
internal class InstrumentSizeHold(private val straight: Boolean = true, private val again: Boolean = straight) {
    /** The dash reads [mode], no Full with our picture on it, after [asks] requests; [sent]: the last one went out (null before one). */
    data class Status(val mode: Int, val asks: Int, val sent: Boolean?)

    private val pace = CarPlayClusterArbiter.Backoff()
    /** Requests since the pace last started over. */
    private var tries = 0
    /** Losses in a row that came within [SHORT_MS] of a request. */
    private var shorts = 0
    /** The first reading at Full since the loss, after [backAsks] requests; 0 before it. */
    @Volatile private var backAt = 0L
    private var backAsks = 0
    private var gear = UNKNOWN_GEAR
    private var lostAt = 0L
    private var yielded = false

    @Volatile private var askNow = false

    /** The loss that is open: null while the dash is at Full, and that is no longer only our own word for it. */
    @Volatile var status: Status? = null
        private set

    /** [status] while the dash does not even read Full. */
    val waiting: Status? get() = status?.takeIf { backAt == 0L }

    /** When the dash last read Full; null before it did. */
    var fullAt: Long? = null
        private set

    /** When Full was last asked for; 0 before. */
    var askedAt = 0L
        private set

    /**
     * The setting alone, read between two panel looks: true when there is something to do at once. The size just left Full
     * or may be asked for now, or it is back. Null or unreadable says nothing.
     */
    fun calls(mode: Int?, now: Long): Boolean {
        if (mode == FULL) seenFull(now)
        return when {
            mode == null || mode !in OFF..FULL && mode != InstrumentPicture.HIDDEN -> false
            status == null -> mode != FULL
            mode == FULL -> !owesRepeat() || repeats(now)
            else -> !yielded && due(now)
        }
    }

    private fun seenFull(now: Long) {
        fullAt = now
        val open = status ?: return
        if (backAt != 0L) return
        backAt = now
        backAsks = open.asks
    }

    private fun owesRepeat() = again && status != null && tries == 1 && !yielded

    /**
     * Two requests did not bring our picture back at Full: the third takes the size through Off first. That is what an app's cast
     * does by itself, whose window is up before its size is. Once a loss, and never to a picture that is back: it shows.
     */
    fun steps(): Boolean = waiting?.let { it.mode == InstrumentPicture.HIDDEN && it.asks == 2 } == true

    /** The setting reads Full since our first request: the second is due all the same ([took] reports it). */
    fun repeats(now: Long): Boolean = owesRepeat() && now - askedAt >= AGAIN_MS

    /** The panel reads [mode], not Full; true when a request may go out now ([took] reports it). */
    fun lost(mode: Int, gear: Int, yielded: Boolean, now: Long): Boolean {
        val last = status
        if (last == null) {
            lostAt = now
            // Dropped right after a request, again and again: refused, so the pace it had goes on.
            shorts = if (askedAt != 0L && now - askedAt < SHORT_MS) shorts + 1 else 0
            if (shorts < REFUSED) restartPace()
        }
        backAt = 0L
        status = Status(mode, last?.asks ?: 0, last?.sent)
        if (GearMonitor.isValidGearMode(gear)) {
            if (GearMonitor.isValidGearMode(this.gear) && gear != this.gear) startOver()
            this.gear = gear
        }
        if (askNow) startOver()
        askNow = false
        this.yielded = yielded
        return !yielded && due(now)
    }

    private fun due(now: Long) = when (tries) {
        0 -> straight || now - lostAt >= SETTLE_MS
        1 -> now - askedAt >= AGAIN_MS
        else -> pace.due(now)
    }

    private fun startOver() {
        shorts = 0
        restartPace()
    }

    private fun restartPace() {
        tries = 0
        pace.reset()
    }

    /** The owner asked for the projection again: the next lost read is asked back at once. Any thread. */
    fun askNow() {
        askNow = true
    }

    /**
     * The request [lost] allowed was made, with word that a map is open when [opens]; its log line. [speed] as text, null
     * when unknown.
     */
    fun took(sent: Boolean, now: Long, speed: String? = null, opens: Boolean = false): String {
        askedAt = now
        val wait = if (tries++ == 0) AGAIN_MS else pace.took(now)
        val asked = (status ?: Status(UNKNOWN_MODE, 0, null)).let { it.copy(asks = it.asks + 1, sent = sent) }
        status = asked
        val where = "gear ${if (GearMonitor.isValidGearMode(gear)) GearMonitor.gearToString(gear) else "unknown"}" +
            speed?.let { ", $it" }.orEmpty()
        val reads = if (asked.mode == InstrumentPicture.HIDDEN) "is at Full with the instrument's own picture"
            else "reads ${asked.mode} (${name(asked.mode)}), not Full"
        return "Instrument navigation $reads: $where; asked for Full" +
            (if (opens) " with the map open" else "") + ", sent=$sent (request ${asked.asks}, next in ${wait / 1_000L} s)"
    }

    /**
     * The panel reports no problem while it reads [mode]: false when Full still has to be asked for. A measured build's
     * open leaves the setting as it was, so there only the app's answer says that it arrived.
     */
    fun settled(mode: Int?): Boolean = mode == FULL || status?.sent != false

    /** The panel has no problem and reads [mode] ([settled]); the log line when that ends a loss, else null. */
    fun full(now: Long, mode: Int?): String? {
        if (mode == FULL) seenFull(now)
        askNow = false
        val was = status ?: return null
        if (mode == FULL && owesRepeat()) return null
        val (back, asks) = if (backAt != 0L) backAt to backAsks else now to was.asks
        status = null
        backAt = 0L
        return String.format(Locale.US, "Instrument navigation is at Full again after %.1f s and %d request(s)",
            (back - lostAt) / 1_000.0, asks)
    }

    private fun name(mode: Int) = when (mode) {
        1 -> "Off"
        2 -> "Simple"
        3 -> "Small"
        4 -> "Full"
        else -> "unread"
    }

    private companion object {
        const val UNKNOWN_GEAR = 0
        const val UNKNOWN_MODE = -1
        const val OFF = 1
        const val FULL = 4
        /** From the first request to the second. */
        const val AGAIN_MS = 1_000L
        /** The car's own change is taken first where a request right behind it could pass for no change. */
        const val SETTLE_MS = 1_000L
        const val SHORT_MS = 1_000L
        const val REFUSED = 5
    }
}
