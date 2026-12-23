package com.overdrive.app.launcher.dilink5.cluster

import com.overdrive.app.monitor.GearMonitor
import java.util.Locale

/**
 * A running Sealion 7 projection keeps the instrument at Full (owner, 2026-12-22). A panel read that shows another size,
 * whether the car, a button on the wheel or the settings screen chose it, is asked back at once, each time it happens: the
 * instrument answers the wheel's return button itself and closes our picture with it (log 79AY6SGA), and nothing on this
 * side can stop that. Once more a second later, then only requests that do not bring Full back follow the
 * [CarPlayClusterArbiter.Backoff]'s pace, in any gear and without an end. A gear change starts it over: the car may take in
 * one gear what it refused in another. While the session yielded to a phone map nothing is asked.
 *
 * [settleMs]: how long the car's own change is left alone first. A measured build's request is its whole open, and keeps it.
 * Pure; the panel watch's thread only, [status] and [askNow] apart.
 */
internal class InstrumentSizeHold(private val settleMs: Long = 0L) {
    /** The dash reads [mode], not Full, after [asks] requests; whether the last one went out ([sent], null before one). */
    data class Status(val mode: Int, val asks: Int, val sent: Boolean?)

    private val pace = CarPlayClusterArbiter.Backoff()
    /** Requests since the pace last started over. */
    private var tries = 0
    private var gear = UNKNOWN_GEAR
    private var lostAt = 0L
    private var yielded = false

    @Volatile private var askNow = false

    /** Null while the dash reads Full. */
    @Volatile var status: Status? = null
        private set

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
        if (mode == FULL) fullAt = now
        return when {
            mode == null || mode !in OFF..FULL -> false
            status == null || mode == FULL -> (status == null) != (mode == FULL)
            else -> !yielded && due(now)
        }
    }

    /** The panel reads [mode], not Full; true when a request may go out now ([took] reports it). */
    fun lost(mode: Int, gear: Int, yielded: Boolean, now: Long): Boolean {
        val last = status
        if (last == null) lostAt = now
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
        0 -> now - lostAt >= settleMs
        1 -> now - askedAt >= AGAIN_MS
        else -> pace.due(now)
    }

    private fun startOver() {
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
        // The first may have come right behind the car's own change: once more before the pace.
        val wait = if (tries++ == 0) AGAIN_MS else pace.took(now)
        val asked = (status ?: Status(UNKNOWN_MODE, 0, null)).let { it.copy(asks = it.asks + 1, sent = sent) }
        status = asked
        val where = "gear ${if (GearMonitor.isValidGearMode(gear)) GearMonitor.gearToString(gear) else "unknown"}" +
            speed?.let { ", $it" }.orEmpty()
        return "Instrument navigation reads ${asked.mode} (${name(asked.mode)}), not Full: $where; asked for Full" +
            (if (opens) " with the map open" else "") + ", sent=$sent (request ${asked.asks}, next in ${wait / 1_000L} s)"
    }

    /**
     * The panel reports no problem while it reads [mode]: false when Full still has to be asked for. A measured build's
     * open leaves the setting as it was, so there only the app's answer says that it arrived.
     */
    fun settled(mode: Int?): Boolean = mode == FULL || status?.sent != false

    /**
     * The panel has no problem and reads [mode] ([settled]); the log line when the size had been lost, else null. The next
     * loss is asked back at once again.
     */
    fun full(now: Long, mode: Int?): String? {
        if (mode == FULL) fullAt = now
        askNow = false
        val was = status ?: return null
        status = null
        startOver()
        return String.format(Locale.US, "Instrument navigation is at Full again after %.1f s and %d request(s)",
            (now - lostAt) / 1_000.0, was.asks)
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
    }
}
