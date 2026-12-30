package com.overdrive.app.navmap.motion

import com.overdrive.app.navmap.nav.NavGeometry
import kotlin.math.abs
import kotlin.math.max

/**
 * The way the car drives, for the heading-up camera and the puck: its GPS course over ground, taken only while that
 * is the way the car faces. A course is where the car goes, not where it points, and at walking pace it is noise, so
 * the last good heading is held below walking speed, while backing up (the gear in R; with no gear known, a sudden
 * flip at a reversing pace, or one the next fixes don't confirm), through a gap in fixes and over a GPS jump. A
 * course worked out from positions (a fix without a bearing) needs a baseline well beyond their accuracy. The held
 * heading outlives a pause, a reset of the motion estimate and the end of a trip, so a view coming back never swings
 * to north for want of one.
 *
 * Pure Kotlin; one thread (the map's main thread), fed once per real fix, read every frame.
 */
class TravelHeading {

    /** The last good heading (0..360), NaN until the first. */
    var degrees = Double.NaN
        private set

    private var live = false
    private var lastFixMs = Long.MIN_VALUE
    // The start of the baseline a course from positions is measured over, and when.
    private var baseLat = Double.NaN
    private var baseLng = Double.NaN
    private var baseMs = 0L
    // A flip waiting for the next fixes to agree: the course they last pointed at, and how many did.
    private var flipDeg = Double.NaN
    private var flipFixes = 0

    /** Driving forward on a current course at [nowMs]: [degrees] is the heading now, not one held from before. */
    fun isLive(nowMs: Long): Boolean = live && nowMs - lastFixMs <= STALE_MS

    /**
     * One real fix measured at [nowMs] (elapsedRealtime): [courseDeg] the fix's own bearing when it has one,
     * [accuracyM] its horizontal accuracy, [forward] true in a forward gear, false in R, null when not known.
     * A fix no newer than the last one is a repeat and changes nothing.
     */
    fun onFix(
        nowMs: Long, lat: Double, lng: Double, speedMps: Double,
        courseDeg: Double?, accuracyM: Double?, forward: Boolean?
    ) {
        if (nowMs <= lastFixMs && lastFixMs != Long.MIN_VALUE) return
        // (the first fix, or the first after a gap: a tunnel, a pause, a hidden pane)
        val resumed = lastFixMs == Long.MIN_VALUE || nowMs - lastFixMs > STALE_MS
        lastFixMs = nowMs
        if (resumed) {
            live = false
            clearFlip()
            setBase(lat, lng, nowMs)
        }
        if (forward == false || !(speedMps >= WALK_MPS)) {
            // Backing up (the course points out of the rear) or about standing (the course is noise): hold.
            live = false
            clearFlip()
            setBase(lat, lng, nowMs)
            return
        }
        // Not yet clearly driving: the baseline keeps its start, where the car set off from.
        if (!live && speedMps < START_MPS) return
        val acc = accuracyM?.takeIf { it.isFinite() && it > 0.0 } ?: DEFAULT_ACCURACY_M
        if (acc > MAX_ACCURACY_M) return
        val doppler = courseDeg?.takeIf { it.isFinite() }
        val course = if (doppler != null) {
            setBase(lat, lng, nowMs)
            AngleSpring.norm(doppler)
        } else {
            courseFromPositions(lat, lng, nowMs, speedMps, acc) ?: return
        }
        take(course, speedMps, forward)
    }

    /** Forgets everything, the held heading too (a new map). */
    fun clear() {
        degrees = Double.NaN
        live = false
        lastFixMs = Long.MIN_VALUE
        baseLat = Double.NaN
        baseLng = Double.NaN
        clearFlip()
    }

    private fun take(course: Double, speedMps: Double, forward: Boolean?) {
        val held = degrees
        if (held.isNaN() || (!live && forward == true)) {
            // The first heading, or driving off in a forward gear after a stop or a gap: the course is the heading,
            // however the car turned meanwhile (backing out of a space, a three-point turn).
            accept(course)
            return
        }
        // How far round from the held heading a course can still be the way the car faces: driving, a turn between
        // fixes; off a stop at a reversing pace with no gear known, no further than a car turns before it picks up
        // speed (a course further round is backing out of a space, the nose swinging).
        val limit = if (live || speedMps >= FLIP_MIN_MPS) FLIP_DEG else RESTART_DEG
        if (abs(AngleSpring.shortestArc(held, course)) > limit) {
            // Too sudden for a car driving forward: backing up with no gear known, or a bad bearing. It counts
            // once the next fixes agree with it, each with the one before (a turn going on through them still does),
            // and only at a pace few reverse at: under it, it is backing out of a space until the gear says otherwise.
            if (speedMps < FLIP_MIN_MPS) {
                clearFlip()
                return
            }
            flipFixes = if (!flipDeg.isNaN() && abs(AngleSpring.shortestArc(flipDeg, course)) <= FLIP_AGREE_DEG) flipFixes + 1 else 1
            flipDeg = course
            if (flipFixes >= FLIP_CONFIRM_FIXES) accept(course)
            return
        }
        clearFlip()
        // Off a stop with no gear known, the course is taken whole; once driving, eased at a crawl where it is noisier.
        val w = if (live) weight(speedMps) else 1.0
        degrees = AngleSpring.norm(held + AngleSpring.shortestArc(held, course) * w)
        live = true
    }

    private fun accept(course: Double) {
        degrees = course
        live = true
        clearFlip()
    }

    // A course from positions: from the baseline's start once the car is far enough from it to beat the fixes' error.
    private fun courseFromPositions(lat: Double, lng: Double, nowMs: Long, speedMps: Double, acc: Double): Double? {
        if (baseLat.isNaN()) {
            setBase(lat, lng, nowMs)
            return null
        }
        val d = NavGeometry.haversineMeters(baseLat, baseLng, lat, lng)
        val dt = (nowMs - baseMs) / 1000.0
        // Further than the car can have gone (a jump), or over so long a while that the line cuts across bends.
        if (dt <= 0.0 || dt > MAX_BASE_S || d / dt > speedMps * JUMP_SPEED_RATIO + JUMP_SPEED_SLACK_MPS) {
            setBase(lat, lng, nowMs)
            return null
        }
        if (d < max(MIN_BASE_M, BASE_PER_ACCURACY * acc)) return null
        val c = NavGeometry.bearing(baseLat, baseLng, lat, lng)
        setBase(lat, lng, nowMs)
        return c
    }

    private fun setBase(lat: Double, lng: Double, nowMs: Long) {
        baseLat = lat
        baseLng = lng
        baseMs = nowMs
    }

    private fun clearFlip() {
        flipDeg = Double.NaN
        flipFixes = 0
    }

    companion object {
        /** Walking pace (5 km/h): below it the heading is held. */
        const val WALK_MPS = 1.4
        /** From a stop the course counts from here (7 km/h); once driving, down to [WALK_MPS]. */
        const val START_MPS = 2.0
        // The course is taken whole from 14 km/h, half of it at START_MPS.
        private const val FULL_MPS = 4.0
        /** No fix for this long: the heading is held, and the next fix starts it afresh. */
        const val STALE_MS = 2_500L
        /** A change this big between fixes is a flip, not a turn (a car turns well under 120° a second). */
        const val FLIP_DEG = 120.0
        /** Off a stop, slow, with no gear known: a course this far from the held heading may be a reverse. */
        const val RESTART_DEG = 90.0
        private const val FLIP_AGREE_DEG = 45.0
        /** Fixes in a row a flip takes to count. */
        const val FLIP_CONFIRM_FIXES = 3
        /** A flip counts only from here (11 km/h). */
        const val FLIP_MIN_MPS = 3.0
        private const val DEFAULT_ACCURACY_M = 10.0
        private const val MAX_ACCURACY_M = 40.0
        private const val MIN_BASE_M = 8.0
        private const val BASE_PER_ACCURACY = 1.5
        private const val MAX_BASE_S = 8.0
        private const val JUMP_SPEED_RATIO = 1.5
        private const val JUMP_SPEED_SLACK_MPS = 4.0

        /** Whether a fix's course is the way the car faces, from the daemon's gear: D, S, M yes, R no, else not known. */
        @JvmStatic
        fun forwardOf(gear: String?): Boolean? = when (gear) {
            "R" -> false
            "D", "S", "M" -> true
            else -> null
        }

        private fun weight(speedMps: Double): Double =
            (0.5 + 0.5 * (speedMps - START_MPS) / (FULL_MPS - START_MPS)).coerceIn(0.5, 1.0)
    }
}
