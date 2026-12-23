package com.overdrive.app.launcher.dilink5.cluster

import com.overdrive.app.monitor.GearMonitor

/**
 * A running Sealion 7 projection keeps the instrument at Full (owner, 2026-12-22). A panel read that shows another size,
 * whether the car, the wheel's view button or the settings screen chose it, is asked back a second later, each time it
 * happens (log 63HHHVX5: a car that took every request left Full again 2 to 57 s later). Only requests that do not bring
 * Full back follow the [CarPlayClusterArbiter.Backoff]'s pace, in any gear and without an end. A gear change starts it over:
 * the car may take in one gear what it refused in another. While the session yielded to a phone map nothing is asked. Pure;
 * the panel watch's thread only, [status] and [askNow] apart.
 */
internal class InstrumentSizeHold {
    /** The dash reads [mode], not Full, after [asks] requests; whether the last one went out ([sent], null before one). */
    data class Status(val mode: Int, val asks: Int, val sent: Boolean?)

    private val pace = CarPlayClusterArbiter.Backoff()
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

    /**
     * The setting alone, read between two panel looks: true when the next look has something to do at once. The size just
     * left Full, is back, or may be asked for now. Null or unreadable says nothing.
     */
    fun calls(mode: Int?, now: Long): Boolean {
        if (mode == FULL) fullAt = now
        return when {
            mode == null || mode !in OFF..FULL -> false
            status == null || mode == FULL -> (status == null) != (mode == FULL)
            else -> !yielded && now - lostAt >= SETTLE_MS && pace.due(now)
        }
    }

    /** The panel reads [mode], not Full; true when a request may go out now ([took] reports it). */
    fun lost(mode: Int, gear: Int, yielded: Boolean, now: Long): Boolean {
        val last = status
        if (last == null) lostAt = now
        status = Status(mode, last?.asks ?: 0, last?.sent)
        if (GearMonitor.isValidGearMode(gear)) {
            if (GearMonitor.isValidGearMode(this.gear) && gear != this.gear) pace.reset()
            this.gear = gear
        }
        if (askNow) pace.reset()
        askNow = false
        this.yielded = yielded
        if (yielded) return false
        return now - lostAt >= SETTLE_MS && pace.due(now)
    }

    /** The owner asked for the projection again: the next lost read is asked back at once. Any thread. */
    fun askNow() {
        askNow = true
    }

    /** The request [lost] allowed was made, with the map focus when [claimed]; its log line. [speed] as text, null when unknown. */
    fun took(sent: Boolean, now: Long, speed: String? = null, claimed: Boolean = false): String {
        val wait = pace.took(now)
        val asked = (status ?: Status(UNKNOWN_MODE, 0, null)).let { it.copy(asks = it.asks + 1, sent = sent) }
        status = asked
        val where = "gear ${if (GearMonitor.isValidGearMode(gear)) GearMonitor.gearToString(gear) else "unknown"}" +
            speed?.let { ", $it" }.orEmpty()
        return "Instrument navigation reads ${asked.mode} (${name(asked.mode)}), not Full: $where; asked for Full" +
            (if (claimed) " and the map focus" else "") + ", sent=$sent (request ${asked.asks}, next in ${wait / 1_000L} s)"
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
        pace.reset()
        return "Instrument navigation is at Full again after ${(now - lostAt) / 1_000L} s and ${was.asks} request(s)"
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
        /** The instrument takes the car's own change first: a request right behind it could be missed, and never repeated. */
        const val SETTLE_MS = 1_000L
    }
}
