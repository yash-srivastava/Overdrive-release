package com.overdrive.app.navmap.cluster

/**
 * Builds outside the measured list: the instrument's navigation size through BYD's own request, as the car's Instrument
 * settings send it (sendCommand(16, msgType 3, subtype 3, DataType 30, mode 1 Off / 2 Simple / 3 Small / 4 Full), one way
 * and read back from the setting. A projection that is on takes the cluster in any gear (owner, 2026-12-22), so no gear
 * is read here. One job at a time ([take] aside, whose session is live, so neither of the others runs).
 */
internal class InstrumentNaviSize(private val io: Io, private val log: (String) -> Unit) {
    internal interface Io {
        /** The setting, or anything outside [OFF]..[FULL] when it could not be read. */
        fun readMode(): Int
        /**
         * The word that a map is open goes out by itself, once the size is there: BYD's request reaches the instrument by way of
         * its setting, later than that word would. Else both go out together, the size past the setting as well.
         */
        val opensAfterSize: Boolean get() = false
        /** BYD's request for [mode], and with [opens] word that a map is open in full; true when it went out within [waitMs]. */
        fun send(mode: Int, opens: Boolean, waitMs: Long): Boolean
        /** The size to put back, kept across a restart; null without one. */
        fun readSaved(): Kept?
        fun writeSaved(kept: Kept?): Boolean
        /** The ignition is known to be off (not merely unknown). */
        fun accOff(): Boolean
        fun now(): Long
        /** False once interrupted. */
        fun sleep(ms: Long): Boolean
    }

    /**
     * The owner's size from before the projection, and what the dash was left at. While it still reads that, or Full,
     * nobody picked a size since and [own] goes back. [opened]: the instrument was told that our map is open.
     */
    data class Kept(val own: Int, val left: Int = FULL, val opened: Boolean = false) {
        fun encode(): String = if (opened) "$own:$left:1" else if (left == FULL) "$own" else "$own:$left"

        companion object {
            fun decode(raw: String?): Kept? {
                val sizes = raw.orEmpty().split(':').map { it.toIntOrNull() ?: return null }
                return Kept(sizes[0], sizes.getOrElse(1) { FULL }, opened = sizes.getOrNull(2) == 1)
                    .takeIf { it.own in OFF..FULL && it.left in OFF..FULL }
            }
        }
    }

    /** A start: Full was read back, it was asked for but does not read back yet, or no request went out. */
    enum class Raised { FULL, ASKED, FAILED }

    private class Outcome(val mode: Int, val sends: Int, val stopped: Boolean)

    /** When the size was last seen to change; the next request leaves the instrument [STEP_GAP_MS] for it. */
    private var changedAt = -STEP_GAP_MS
    /** The last request that went out, which may still be on its way for [ON_ITS_WAY_MS]. */
    @Volatile private var asked = FULL
    @Volatile private var askedAt = -ON_ITS_WAY_MS
    /** Raised and not put back since: what the dash reads is the projection's doing, not a size picked since. */
    private var ours = false
    /** The instrument was told that our map is open ([take]), and no size that changed has ended that since. */
    private var opened = false
    /** Nobody has told the instrument yet that the running projection's map is open ([open]). */
    @Volatile var openOwed = false
        private set

    /**
     * Full for a start. The owner's size is kept first, so a start stopped anywhere on the way still gives it back.
     * [Raised.ASKED] is no failure: the running projection's hold goes on asking ([take]).
     */
    fun raise(active: () -> Boolean): Raised {
        val before = firstReading(active) ?: return Raised.FAILED
        // Still owed from an earlier projection (a hand-over, an ACC-off, a restart), unless another was picked since. Under a
        // running one ([ours]) the dash reads the car's doing or the wheel button's, no choice.
        val earlier = io.readSaved()
        val own = earlier?.takeIf { ours || before == FULL || before == it.left }?.own ?: before
        opened = before == FULL && (opened || earlier?.opened == true)
        if (!io.writeSaved(Kept(own, left = if (before == FULL) OFF else before, opened))) return Raised.FAILED
        ours = true
        if (before == FULL) {
            // The car passes a size on to the instrument only when it changes, and this projection's window is new to it.
            log("Instrument navigation already reads Full; stepping it through Off so the instrument gets it")
            val step = settle(OFF, STEP_WAIT_MS, active) { it != FULL }
            if (step.stopped) return Raised.FAILED
            if (step.mode != FULL) opened = false
        }
        val raised = settle(FULL, START_WAIT_MS, active) { it == FULL }
        if (raised.mode == FULL) io.writeSaved(Kept(own, opened = opened))
        return when {
            raised.stopped -> Raised.FAILED
            raised.mode == FULL -> Raised.FULL
            raised.sends > 0 -> Raised.ASKED
            else -> Raised.FAILED
        }
    }

    /**
     * A running projection's size is not Full: one request for it, at the caller's pace. The size kept for later stays:
     * what the dash reads now is the car's or the wheel button's, not the one from before the projection.
     */
    fun take(opens: Boolean = false): Boolean {
        if (io.accOff()) return false
        if (!opens || !io.opensAfterSize) return send(FULL, opens, TAKE_MS).also { if (it && opens) told() }
        if (!send(FULL, waitMs = TAKE_MS)) return false
        openOwed = true
        if (followed() && send(FULL, opens = true, waitMs = TAKE_MS)) told()
        return true
    }

    /** Full is there, and has had the moment it takes from the setting to the instrument. */
    private fun followed(): Boolean {
        val until = io.now() + FOLLOW_MS
        while (io.readMode() != FULL) if (io.now() >= until || !io.sleep(FOLLOW_LOOK_MS)) return false
        return io.sleep(FOLLOW_LOOK_MS)
    }

    /**
     * The projection's window is up. The instrument hears that its map is open, [now] or (a phone's map has the cluster, or
     * the word did not go out) with a later [take]; true once it did.
     */
    fun open(now: Boolean): Boolean {
        openOwed = true
        if (now) take(opens = true)
        return !openOwed
    }

    /** The link to the instrument was cut meanwhile, so what became of our map is unknown: the running projection says it again. */
    fun oweAgain() {
        openOwed = true
    }

    /** Kept with the size: after a restart in between, the put-back still has a map to end. */
    private fun told() {
        openOwed = false
        if (opened) return
        opened = true
        io.readSaved()?.let { io.writeSaved(it.copy(opened = true)) }
    }

    /**
     * No projection any more: the owner's size goes back; one picked since then stays. [lost] is what the dash last read
     * when that was not Full: an ACC-off reads nothing (the next ACC-on puts it back), nor does a start right behind.
     * [phoneMap]: a phone's map has the cluster now.
     */
    fun putBack(lost: Int? = null, phoneMap: Boolean = false, active: () -> Boolean) {
        var kept = io.readSaved() ?: return
        fun leftAt(mode: Int) {
            if (mode != kept.left) kept = kept.copy(left = mode).also { io.writeSaved(it) }
        }
        val justEnded = ours
        ours = false
        lost?.let(::leftAt)
        if (!active() || io.accOff()) return
        // The last request may still be on its way (a take right before the stop); judged now, the dash would end there.
        var mode = io.readMode()
        while (mode != asked && io.now() - askedAt < ON_ITS_WAY_MS) {
            if (!active() || !io.sleep(LOOK_MS)) return
            mode = io.readMode()
        }
        if (mode !in OFF..FULL) return
        if (io.now() - askedAt < ON_ITS_WAY_MS) changedAt = io.now()
        if (justEnded) leftAt(mode)
        if (mode != kept.own && (mode == FULL || mode == kept.left)) {
            val back = settle(kept.own, PUT_BACK_WAIT_MS, active) { it != mode }
            if (back.stopped || back.mode == mode) return
        } else if (mode == FULL && kept.own == FULL && (opened || kept.opened) && !phoneMap) {
            // The instrument still takes our map for open and would go on showing its picture, empty now. A size that changes
            // ends that, and the car's own navigation says again what it shows.
            leftAt(OFF)
            if (settle(OFF, STEP_WAIT_MS, active) { it != FULL }.stopped) return
            val back = settle(FULL, PUT_BACK_WAIT_MS, active) { it == FULL }
            // Refused for now (in D): the next ACC-on puts it back.
            if (back.stopped || back.mode != FULL) return
        }
        opened = false
        io.writeSaved(null)
    }

    private fun send(mode: Int, opens: Boolean = false, waitMs: Long = SEND_MS): Boolean = io.send(mode, opens, waitMs).also {
        if (it) {
            asked = mode
            askedAt = io.now()
        }
    }

    /** The start's own reading: an unreadable setting (a busy ACC-on) is read again for [START_WAIT_MS]. */
    private fun firstReading(active: () -> Boolean): Int? {
        val until = io.now() + START_WAIT_MS
        while (active() && !io.accOff()) {
            io.readMode().takeIf { it in OFF..FULL }?.let { return it }
            if (io.now() >= until || !io.sleep(RESEND_MS)) return null
        }
        return null
    }

    /**
     * Asks for [target], [SENDS] times at most, until a reading is [done]. Until a request went out (at ACC-on the app that
     * sends it can take seconds to come up) it tries for [APP_WAIT_MS], then it waits [answerMs] from the first one.
     */
    private fun settle(target: Int, answerMs: Long, active: () -> Boolean, done: (Int) -> Boolean): Outcome {
        val startedAt = io.now()
        var firstSentAt = -1L
        var triedAt = startedAt - RESEND_MS
        var sends = 0
        while (true) {
            val mode = io.readMode()
            if (mode in OFF..FULL && done(mode)) {
                changedAt = io.now()
                if (sends > 0) log("Instrument navigation size reads $mode after $sends request(s) for $target")
                return Outcome(mode, sends, stopped = false)
            }
            if (!active() || io.accOff()) return Outcome(mode, sends, stopped = true)
            val now = io.now()
            if (now >= if (sends > 0) firstSentAt + answerMs else startedAt + APP_WAIT_MS) {
                log("Instrument navigation size reads $mode after $sends request(s) for $target" +
                    if (ours && target == FULL && sends > 0) "; the projection goes on and asks again" else "")
                return Outcome(mode, sends, stopped = false)
            }
            if (sends < SENDS && now - triedAt >= RESEND_MS && now - changedAt >= STEP_GAP_MS) {
                triedAt = now
                if (send(target)) {
                    if (sends++ == 0) firstSentAt = io.now()
                }
            }
            // The car follows within half a second or so; a slow one is not read three times a second for long.
            if (!io.sleep(if (sends > 0 && io.now() - triedAt < QUICK_LOOKS_MS) LOOK_MS else SLOW_LOOK_MS)) {
                return Outcome(mode, sends, stopped = true)
            }
        }
    }

    companion object {
        const val OFF = 1
        const val FULL = 4
        private const val SENDS = 3
        /** How long a request waits for the app to pass it on; a running projection's holds up a stop meanwhile. */
        private const val SEND_MS = 4_000L
        private const val TAKE_MS = 1_500L
        private const val FOLLOW_MS = 600L
        private const val FOLLOW_LOOK_MS = 100L
        private const val LOOK_MS = 300L
        private const val SLOW_LOOK_MS = 500L
        private const val QUICK_LOOKS_MS = 1_500L
        private const val RESEND_MS = 1_500L
        /** Between a size read back and the next request, so the instrument gets both (the measured builds' own pause). */
        private const val STEP_GAP_MS = 1_000L
        private const val STEP_WAIT_MS = 3_000L
        private const val START_WAIT_MS = 5_000L
        private const val APP_WAIT_MS = 30_000L
        private const val PUT_BACK_WAIT_MS = 30_000L
        private const val ON_ITS_WAY_MS = 2_000L
    }
}
