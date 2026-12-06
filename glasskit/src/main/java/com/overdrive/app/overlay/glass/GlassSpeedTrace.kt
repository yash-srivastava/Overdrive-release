package com.overdrive.app.overlay.glass

import kotlin.math.max

/**
 * The drive chart's speed trace as runs of known readings (#1869). A short run of unknown speed
 * between two known readings, while the samples kept coming (no step over the chart's gap), is
 * bridged by a dashed straight segment from the last known reading to the next one: the speed is
 * not held flat across it, since it often changes a lot inside a source stall. A longer unknown run,
 * or a real gap in the samples, still breaks the line.
 */
object GlassSpeedTrace {
    /** The longest unknown stretch, last known to next known reading, that is bridged. */
    const val BRIDGE_MS = 15_000L

    interface Sink {
        /** A known reading (never below 0) joins the current run. */
        fun point(t: Long, kmh: Float)
        /** The current run ends; [bridged] when a dashed bridge joins it on either side. */
        fun endRun(bridged: Boolean)
        /** A dashed straight segment across a short unknown stretch. */
        fun bridge(t0: Long, kmh0: Float, t1: Long, kmh1: Float)
    }

    /**
     * Walks [n] samples of the ring ([t] uptime ms, [kmh] NaN = unknown), oldest first from slot
     * [first] of [cap], skipping those before [from]. A step over [gapMs] between samples is a gap.
     */
    fun plan(t: LongArray, kmh: FloatArray, first: Int, n: Int, cap: Int, from: Long, gapMs: Long, sink: Sink) {
        var inRun = 0
        var bridgedIn = false
        var lastT = Long.MIN_VALUE
        var knownT = 0L
        var knownV = 0f
        var unknownSince = false // unknown samples since the run's last known reading
        var steady = true // and no gap among them
        for (i in 0 until n) {
            val j = (first + i) % cap
            val tt = t[j]
            if (tt < from) continue
            val gap = lastT != Long.MIN_VALUE && tt - lastT > gapMs
            lastT = tt
            val v = kmh[j]
            if (v.isNaN()) {
                if (inRun > 0) { unknownSince = true; if (gap) steady = false }
                continue
            }
            val kv = max(0f, v)
            if (inRun > 0) {
                if (unknownSince && steady && !gap && tt - knownT <= BRIDGE_MS) {
                    sink.endRun(true)
                    sink.bridge(knownT, knownV, tt, kv)
                    bridgedIn = true
                    inRun = 0
                } else if (unknownSince || gap) {
                    sink.endRun(bridgedIn)
                    bridgedIn = false
                    inRun = 0
                }
            }
            sink.point(tt, kv)
            inRun++
            knownT = tt; knownV = kv
            unknownSince = false; steady = true
        }
        if (inRun > 0) sink.endRun(bridgedIn)
    }
}
