package com.overdrive.app.navmap.nav

import com.overdrive.app.navmap.motion.RouteTrack
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * #2793: keeps the car going along its route while GPS doesn't tell where it is: in a tunnel, and for a while behind it,
 * when positions still jump about. The car's own speed takes it on from the last good position, so the turns in a tunnel
 * are announced in time, and neither a rough position from the mobile network in it nor a jump at its end makes a new
 * route.
 *
 * With GPS there, every position is taken as it comes ([take]). It is not one when it is rougher than [USABLE_M], or
 * stands still while the car drives. After [GAP_MS] without one, [place] says where the car is. The first position ends a
 * short gap. After [LONG_GAP_MS] it takes [BACK] in a row by the route, near where the car should be, or [ELSEWHERE] that
 * move as the car does: then it did leave the route.
 *
 * Only for a car that drives: a slow one that loses GPS is in a car park, whose ways aren't the route's. And never up to the
 * destination: only a real position arrives.
 *
 * Pure; one thread (the map's main thread). Times are elapsedRealtime ms.
 */
class RouteCoast {

    /** Where the car is taken to be: a point of the route, [alongM] metres from its start, and the way the road goes there. */
    class Place(val lat: Double, val lng: Double, val bearingDeg: Double, val alongM: Double)

    private var track: RouteTrack? = null

    // The car's own speed, and how far it drove by it.
    private var speed = Double.NaN
    private var speedBefore = Double.NaN
    private var odoM = 0.0
    private var droveAt = 0L
    private var saidAt = 0L
    private var fastAt = 0L
    /** Metres of route for a metre by the speedometer, which reads a little too much on most cars. */
    private var scale = 1.0
    private var scaleFromS = Double.NaN
    private var scaleFromOdo = 0.0
    private var scaleBefore = 1.0
    /** Times in a row it was far off (miles taken for kilometres, say): then it isn't gone by. */
    private var scaleOdd = 0

    // The last good position on the route: metres along it, when, and the odometer there. NaN: the car isn't on the route.
    private var anchorS = Double.NaN
    private var anchorAt = 0L
    private var anchorOdo = 0.0
    private var offRoute = 0
    /** Good positions in a row that went forward along the route. */
    private var ahead = 0

    /** When the last position that counted was measured. */
    private var goodAt = 0L

    // The newest one, what became of it, and the odometer where the car was first said to be there.
    private var seenAt = 0L
    private var seenTaken = true
    private var seenLat = Double.NaN
    private var seenLng = Double.NaN
    private var seenOdo = 0.0

    /** The car goes along the route by its speed now. */
    var coasting = false
        private set
    /** How far ahead of where it was taken to be the car really was (behind: less than 0) as the last long gap ended. */
    var missedM = Double.NaN
        private set
    /** Behind a long gap positions are looked at hard until then. */
    private var settleUntil = 0L

    // Positions that agree with each other: by the route, or away from it.
    private var near = 0
    private var nearS = 0.0
    private var nearOdo = 0.0
    private var far = 0
    private var farLat = 0.0
    private var farLng = 0.0
    private var farOdo = 0.0

    private val out = DoubleArray(2)

    /** The route the car follows; null: none, all is forgotten. A new one goes on where the car is, if it leads there. */
    fun follow(t: RouteTrack?) {
        if (t === track) return
        val was = track
        track = t
        if (t == null) {
            clear()
            return
        }
        if (was == null || anchorS.isNaN()) return
        was.pointAt(along(droveAt), out)
        t.project(out[0], out[1], 0.0, t.length, out)
        if (abs(out[1]) <= BY_ROUTE_M) {
            anchorS = out[0]
            anchorOdo = odoM
            scaleFromS = Double.NaN
        } else {
            leave()
        }
    }

    /** The car's own speed at [nowMs] in m/s, NaN when it doesn't say (for a moment: as it was). About once a second. */
    fun drive(nowMs: Long, speedMps: Double) {
        // (asleep, or the map away: the car may be anywhere by now)
        if (droveAt != 0L && nowMs - droveAt > AWAY_MS) leave()
        val said = if (speedMps.isNaN() && nowMs - saidAt <= MAX_STEP_MS) speed else speedMps
        if (droveAt != 0L && !speed.isNaN()) {
            val dt = (nowMs - droveAt).coerceIn(0L, MAX_STEP_MS) / 1000.0
            odoM += (if (said.isNaN()) speed else (speed + said) / 2) * dt
        }
        droveAt = nowMs
        speedBefore = speed
        speed = said
        if (!speedMps.isNaN()) saidAt = nowMs
        if (said >= FAST_MPS) fastAt = nowMs
    }

    /**
     * A position measured at [atMs] (0: not known, so it is no news). [accuracyM] null or 0: it doesn't say. [hintM]: metres along the route
     * where guidance has the car, NaN if it hasn't. True: it counts, as every one does without this. False: it doesn't, and
     * [place] says where the car is.
     */
    fun take(atMs: Long, lat: Double, lng: Double, accuracyM: Double?, hintM: Double): Boolean {
        val t = track ?: return true
        // (NaN before the first one: not there)
        val there = NavGeometry.haversineMeters(seenLat, seenLng, lat, lng) < THERE_M
        // (the car's service sends on what the map heard itself)
        if (atMs <= seenAt || (there && atMs <= seenAt + SAME_MS)) return seenTaken
        seenAt = atMs
        if (!there) {
            seenLat = lat
            seenLng = lng
            seenOdo = odoAt(atMs)
        }
        seenTaken = judge(t, atMs, lat, lng, accuracyM?.takeIf { it > 0.0 } ?: 0.0, hintM)
        return seenTaken
    }

    /** Where the car is at [nowMs] by its own speed; null while positions tell. */
    fun place(nowMs: Long): Place? {
        val t = track ?: return null
        if (!coasting && (nowMs - goodAt < GAP_MS || !begin())) return null
        if (speed.isNaN()) {
            // It stopped saying how fast it is: nothing to go by.
            leave()
            return null
        }
        val s = along(nowMs)
        t.pointAt(s, out)
        return Place(out[0], out[1], t.chordBearing(s, CHORD_BACK_M, CHORD_FWD_M), s)
    }

    private fun judge(t: RouteTrack, at: Long, lat: Double, lng: Double, acc: Double, hintM: Double): Boolean {
        val odo = odoAt(at)
        // too rough, or it stands still while the car drives
        if (acc > USABLE_M || odo - seenOdo >= STANDS_M) return !(coasting || begin())
        // (not yet for sure: it says nothing new, unless the car stopped there)
        if (odo - seenOdo >= MOVES_M && speed >= STANDING_MPS) return !coasting

        // Where by the route it lies, near where the car should be.
        val from = if (anchorS.isNaN()) hintM else along(at)
        if (from.isNaN()) return taken(at, odo, Double.NaN)
        t.project(lat, lng, from, WINDOW_M + WINDOW_PART * (if (anchorS.isNaN()) 0.0 else odo - anchorOdo), out)
        val s = out[0]
        val off = abs(out[1])
        val by = off <= BY_ROUTE_M
        val hard = (coasting && at - goodAt >= LONG_GAP_MS) || at < settleUntil
        if (!hard || (by && !coasting)) return taken(at, odo, if (by) s else Double.NaN)

        if (by) {
            far = 0
            val step = odo - nearOdo
            near = if (near > 0 && abs(s - nearS - step * scale) <= AGREE_M + AGREE_PART * step) near + 1 else 1
            nearS = s
            nearOdo = odo
            if (near < BACK) return false
            settleUntil = at + SETTLE_MS
            missedM = s - along(at)
            // (the best measure there is)
            learn(s - anchorS, odo - anchorOdo, scale)
            return taken(at, odo, s)
        }
        // Away from the route by more than it may be wrong, and moving as the car does.
        if (off > BY_ROUTE_M + acc / 2) {
            val step = odo - farOdo
            if (far == 0 || step >= MOVES_M) {
                val moved = NavGeometry.haversineMeters(farLat, farLng, lat, lng)
                far = if (far > 0 && abs(moved - step) <= max(AGREE_M, AGREE_PART * step)) far + 1 else 1
                farLat = lat
                farLng = lng
                farOdo = odo
                near = 0
            }
            if (far >= ELSEWHERE) {
                settleUntil = 0L
                leave()
                return taken(at, odo, Double.NaN)
            }
        }
        return !(coasting || begin())
    }

    /** A position that counts: [s] metres along the route, NaN when it isn't by it. */
    private fun taken(at: Long, odo: Double, s: Double): Boolean {
        goodAt = at
        coasting = false
        near = 0
        far = 0
        if (!s.isNaN()) {
            offRoute = 0
            val step = odo - anchorOdo
            // (standing says nothing)
            if (!anchorS.isNaN() && step >= MOVES_M && odo - seenOdo < MOVES_M) ahead = if (s - anchorS >= step * AHEAD_PART) ahead + 1 else 0
            measure(s, odo)
            anchorS = s
            anchorAt = at
            anchorOdo = odo
        } else if (++offRoute >= OFF_ROUTE) {
            leave()
        }
        return true
    }

    /** From the last good position on along the route; false where that would be a guess too many. */
    private fun begin(): Boolean {
        val t = track ?: return false
        if (anchorS.isNaN() || speed.isNaN() || ahead < AHEAD || scaleOdd >= ODD) return false
        // (behind a tunnel, or a slow stretch in it, the car is still the one that drove through it)
        if (fastAt < anchorAt - 1_000L && anchorAt >= settleUntil) return false
        if (t.length - anchorS < LAST_STRETCH_M) return false
        coasting = true
        near = 0
        far = 0
        scaleFromS = Double.NaN
        return true
    }

    /** The car isn't on the route, as far as is known. */
    private fun leave() {
        anchorS = Double.NaN
        coasting = false
        offRoute = 0
        ahead = 0
        near = 0
        far = 0
        scaleFromS = Double.NaN
    }

    private fun clear() {
        leave()
        goodAt = 0L
        seenAt = 0L
        seenTaken = true
        seenLat = Double.NaN
        seenLng = Double.NaN
        settleUntil = 0L
    }

    /** Learns the speedometer at a steady pace: the route between two good positions against what it said. */
    private fun measure(s: Double, odo: Double) {
        if (scaleFromS.isNaN()) {
            if (speed < FAST_MPS || !(speedBefore >= FAST_MPS)) return
            scaleFromS = s
            scaleFromOdo = odo
            scaleBefore = scale
            return
        }
        val d = odo - scaleFromOdo
        if (d < SCALE_M) return
        if (!learn(s - scaleFromS, d, scaleBefore) || d >= 2 * SCALE_SURE_M) scaleFromS = Double.NaN
    }

    /** The further, the surer. False: far off. */
    private fun learn(routeM: Double, saidM: Double, before: Double): Boolean {
        if (saidM < SCALE_M) return true
        val r = routeM / saidM
        if (abs(r - 1.0) > SCALE_MOST) {
            scaleOdd++
            return false
        }
        scale = before + (r - before) * min(1.0, saidM / SCALE_SURE_M)
        scaleOdd = 0
        return true
    }

    private fun odoAt(ms: Long): Double =
        odoM + (if (speed.isNaN()) 0.0 else speed * (ms - droveAt).coerceIn(-MAX_STEP_MS, MAX_STEP_MS) / 1000.0)

    private fun along(ms: Long): Double {
        val t = track ?: return Double.NaN
        val s = anchorS + min((odoAt(ms) - anchorOdo) * scale, FURTHEST_M)
        return s.coerceIn(0.0, max(anchorS, t.length - SHORT_OF_END_M))
    }

    companion object {
        /** What the motion estimate takes too. */
        const val USABLE_M = 55.0
        const val GAP_MS = 2_000L
        const val LONG_GAP_MS = 8_000L
        const val SETTLE_MS = 30_000L
        /** Beside the route by no more than this: on it, as guidance has it. */
        const val BY_ROUTE_M = 40.0
        const val BACK = 2
        const val ELSEWHERE = 6
        private const val OFF_ROUTE = 2
        /** 29 km/h. */
        private const val FAST_MPS = 8.0
        private const val STANDING_MPS = 1.0
        private const val THERE_M = 1.0
        private const val STANDS_M = 20.0
        private const val MOVES_M = 3.0
        private const val AHEAD = 2
        private const val AHEAD_PART = 0.3
        /** Two positions agree when they lie as far apart as the car drove, give or take. */
        private const val AGREE_M = 25.0
        private const val AGREE_PART = 0.45
        private const val WINDOW_M = 150.0
        private const val WINDOW_PART = 0.08
        private const val LAST_STRETCH_M = 300.0
        private const val SHORT_OF_END_M = 60.0
        private const val FURTHEST_M = 60_000.0
        private const val SAME_MS = 400L
        private const val MAX_STEP_MS = 10_000L
        private const val AWAY_MS = 60_000L
        private const val SCALE_M = 300.0
        private const val SCALE_SURE_M = 1_000.0
        private const val SCALE_MOST = 0.15
        private const val ODD = 2
        private const val CHORD_BACK_M = 6.0
        private const val CHORD_FWD_M = 12.0
    }
}
