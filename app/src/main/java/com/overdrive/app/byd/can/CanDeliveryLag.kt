package com.overdrive.app.byd.can

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * How much later than sent the CAN reports reach this process, from one periodic report's own frame counter. Every
 * report comes through the SDK's one event queue, so one report's lag is all of theirs. On the Seal the blind-spot
 * report (0x418) is subscribed whenever the reports are on and is sent every 50 ms with a 4-bit counter in bits 52-55
 * that steps once per frame (bits 56-57 change on their own, so they are not part of it).
 *
 * The counter is trusted only once [TRUST_FRAMES] frames in a row stepped by exactly one over about [TRUST_FRAMES]
 * periods of arrival time, so a car whose report has no such counter, sends it at another rate or only on change never
 * reads as late. From then on the lag is the time since an anchor frame arrived minus 50 ms for each counted step: it
 * grows while frames queue (they still arrive in order, one step apart) and falls while a queue drains. The anchor moves
 * to any frame that arrives earlier than the counter predicts, so the lag is measured from the freshest frame seen, and
 * a step counts the fewest frames the counter allows: a run of 16 or more lost frames would read as 0.8 s of lag. So
 * that a wrong estimate cannot stick, two things start over: a gap of [GAP_MS] between frames, and [STEADY_MS] of frames
 * at the full rate with the lag neither growing nor shrinking, since a queue that keeps its length has to deliver
 * exactly as fast as the car sends. On the Seal on 2026-12-05 the lag read 18 s a minute after the queue fell behind and
 * 510 s at 11:35; the 12-03 drives, delivered normally, stay at 0-0.1 s.
 */
internal class CanDeliveryLag(private val periodMs: Double = PERIOD_MS) {
    private var trusted = false
    // The trust check: frames in the current run of single steps, and when the run began.
    private var runFrames = 0
    private var runStartMs = -1L
    private var anchorMs = -1L
    private var steps = 0L
    private var lastCounter = -1
    private var lastMs = -1L
    // The steady check's window: when it started, its frames, and the lag then.
    private var windowStartMs = -1L
    private var windowFrames = 0
    private var windowStartLagMs = 0L

    /** The latest estimate; 0 until the counter is trusted, and right after a restart. */
    var lagMs = 0L
        private set

    /** Whether the counter has shown it steps once per period on this car. */
    val counterTrusted: Boolean get() = trusted

    /** One frame of the counted report, with its 4-bit counter, arriving at [nowMs]. */
    fun note(counter: Int, nowMs: Long) {
        if (lastMs < 0 || nowMs < lastMs || nowMs - lastMs >= GAP_MS) return restartAt(counter, nowMs)
        val step = (counter - lastCounter) and COUNTER_MASK
        lastCounter = counter and COUNTER_MASK
        lastMs = nowMs
        // The same frame twice moves nothing.
        if (step == 0) return
        if (!trusted) return checkTrust(step, nowMs)
        steps += step
        val lag = ((nowMs - anchorMs) - steps * periodMs).roundToLong()
        if (lag < 0) return restartAt(counter, nowMs)
        lagMs = lag
        windowFrames++
        val spanMs = nowMs - windowStartMs
        if (spanMs >= STEADY_MS) {
            val hz = windowFrames * 1000.0 / spanMs
            if (lag > 0 && hz in STEADY_MIN_HZ..STEADY_MAX_HZ && abs(lag - windowStartLagMs) <= STEADY_DRIFT_MS) {
                return restartAt(counter, nowMs)
            }
            windowStartMs = nowMs
            windowFrames = 0
            windowStartLagMs = lag
        }
    }

    /** Forgets the anchor, keeping the counter's trust: the next frame starts over at 0, as after a resubscribe. */
    fun reset() {
        runFrames = 0
        runStartMs = -1L
        anchorMs = -1L
        steps = 0L
        lastCounter = -1
        lastMs = -1L
        windowStartMs = -1L
        windowFrames = 0
        windowStartLagMs = 0L
        lagMs = 0L
    }

    private fun checkTrust(step: Int, nowMs: Long) {
        if (step != 1) {
            runFrames = 0
            runStartMs = nowMs
            return
        }
        runFrames++
        if (runFrames < TRUST_FRAMES) return
        val spanMs = nowMs - runStartMs
        if (spanMs >= TRUST_FRAMES * periodMs * TRUST_MIN_SPAN && spanMs <= TRUST_FRAMES * periodMs * TRUST_MAX_SPAN) {
            trusted = true
            restartAt(lastCounter, nowMs)
        } else {
            runFrames = 0
            runStartMs = nowMs
        }
    }

    private fun restartAt(counter: Int, nowMs: Long) {
        runFrames = 0
        runStartMs = nowMs
        anchorMs = nowMs
        steps = 0L
        lastCounter = counter and COUNTER_MASK
        lastMs = nowMs
        windowStartMs = nowMs
        windowFrames = 0
        windowStartLagMs = 0L
        lagMs = 0L
    }

    companion object {
        /** The blind-spot report's send period. */
        const val PERIOD_MS = 50.0
        private const val COUNTER_MASK = 0xF
        /** Single steps in a row, over 0.75-1.25 of their periods of arrival time, that make the counter trusted. */
        const val TRUST_FRAMES = 40
        private const val TRUST_MIN_SPAN = 0.75
        private const val TRUST_MAX_SPAN = 1.25
        /** Arrivals this far apart start over: the ignition, the listener or the queue paused, and steps are unknown. */
        const val GAP_MS = 2_000L
        const val STEADY_MS = 5_000L
        private const val STEADY_MIN_HZ = 18.0
        private const val STEADY_MAX_HZ = 22.0
        private const val STEADY_DRIFT_MS = 100L

        /** The counter of a whole 0x418 frame (the six-byte header, then the payload), or -1. */
        fun counterOf(frame: ByteArray): Int {
            val data = CanKey.dataOffset(frame)
            return if (frame.size < data + 8) -1 else (frame[data + 6].toInt() shr 4) and COUNTER_MASK
        }
    }
}
