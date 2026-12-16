package com.overdrive.app.navmap.motion

import com.overdrive.app.navmap.nav.VehicleMotionEstimator
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/**
 * Synthetic drives through the whole heading-up chain as the map runs it: noisy 1 Hz GPS fixes into the estimator
 * and the travel heading, a 20 fps frame through the motion model and the camera rig. The car's true heading is
 * known, so "the way of travel points up" is measured: the camera's bearing against where the car's nose points.
 */
class HeadingUpReplayTest {

    private class Sample(val t: Long, val facing: Double, val speed: Double, val gear: String?, val camera: Double)

    private class Drive(seed: Long, var facing: Double, private val gearKnown: Boolean = true) {
        private val rnd = java.util.Random(seed)
        val heading = TravelHeading()
        private val estimator = VehicleMotionEstimator()
        private val model = NavMotionModel()
        val rig = NavCameraRig()
        var t = 50_000L
        private var lat = 52.3700
        private var lng = 4.8900
        private var speed = 0.0
        private var gear: String? = "D"
        private var lastFixAt = 0L
        private var truth = 0L
        /** No GPS (a tunnel). */
        var gps = true
        /** The next fix lands this far north of the car (a multipath jump). */
        var jumpNorthM = 0.0
        val samples = ArrayList<Sample>()

        init {
            rig.follow(t, null, 0L)
        }

        /** [seconds] of driving toward [target] m/s (negative: backing up) at up to 2 m/s², the nose turning [turn]°/s. */
        fun drive(seconds: Double, target: Double, turn: Double = 0.0, gear: String? = if (target < 0) "R" else "D") {
            this.gear = gear
            val frames = (seconds * 20).toInt()
            val out = DoubleArray(2)
            repeat(frames) {
                t += 50L
                speed += (target - speed).coerceIn(-0.1, 0.1)
                if (abs(speed) > 0.05) facing = AngleSpring.norm(facing + turn * 0.05)
                val course = if (speed >= 0) facing else AngleSpring.norm(facing + 180.0)
                RouteTrack.destination(lat, lng, course, abs(speed) * 0.05, out)
                lat = out[0]; lng = out[1]
                if (gps && t - lastFixAt >= 1_000L) fix(course)
                frame()
            }
        }

        private fun fix(course: Double) {
            lastFixAt = t
            val v = max(0.0, abs(speed) + rnd.nextGaussian() * 0.1)
            // a receiver's course: tight at speed, wild at a crawl, none standing
            val bearing = if (abs(speed) < 0.3) null
                else AngleSpring.norm(course + rnd.nextGaussian() * (1.0 + 10.0 / max(abs(speed), 0.5)))
            val out = DoubleArray(2)
            RouteTrack.offset(lat, lng, rnd.nextGaussian() * 2.0, rnd.nextGaussian() * 2.0 + jumpNorthM, out)
            jumpNorthM = 0.0
            heading.onFix(t, out[0], out[1], v, bearing, 6.0, if (gearKnown) TravelHeading.forwardOf(gear) else null)
            estimator.onTruthPoint(out[0], out[1], v, bearing, 6.0, t)
            truth = t
        }

        private fun frame() {
            val e = estimator.estimate(t, t) ?: return
            model.update(t, e.lat, e.lng, e.speedMps, e.bearingDeg, truth, null, heading.degrees, heading.isLive(t))
            val pose = rig.update(t, model.lat, model.lng, model.cameraBearing, model.speedMps,
                Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, 720, false, false) ?: return
            samples.add(Sample(t, facing, speed, gear, pose.bearing))
        }

        fun since(fromT: Long) = samples.filter { it.t > fromT }
    }

    private fun off(a: Double, b: Double) = abs(AngleSpring.shortestArc(a, b))

    /** Worst and mean camera-to-nose angle driving forward from [fromT]; printed for the report. */
    private fun report(name: String, d: Drive, fromT: Long) {
        val errs = d.since(fromT).filter { it.speed >= TravelHeading.START_MPS && it.gear != "R" }.map { off(it.camera, it.facing) }
        if (errs.isEmpty()) return
        println(String.format(java.util.Locale.ROOT, "replay %-22s worst %5.1f°  mean %4.1f°  (%d frames)",
            name, errs.max(), errs.average(), errs.size))
    }

    /** Never "down": driving forward the camera stays within 90° of the nose (here much closer). */
    private fun assertNeverDown(d: Drive, limit: Double, fromT: Long = 0L) {
        for (s in d.since(fromT)) {
            if (s.speed < TravelHeading.START_MPS || s.gear == "R") continue
            assertTrue("camera ${s.camera} vs nose ${s.facing} at ${s.t}", off(s.camera, s.facing) <= limit)
        }
    }

    private fun assertSettled(d: Drive, tol: Double, from: Long, to: Long = Long.MAX_VALUE) {
        for (s in d.samples) if (s.t in from..to) {
            assertTrue("camera ${s.camera} vs nose ${s.facing} at ${s.t}", off(s.camera, s.facing) <= tol)
        }
    }

    @Test fun aCityDriveThroughNorthKeepsTheWayOfTravelUp() {
        val d = Drive(1, facing = 330.0)
        d.drive(4.0, 9.0)
        d.drive(3.0, 9.0, turn = 20.0)    // 330 → 30 through north
        d.drive(4.0, 9.0)
        d.drive(4.5, 7.0, turn = -20.0)   // a left turn, back through north to 300
        d.drive(5.0, 12.0)
        report("city drive", d, 52_000L)
        assertNeverDown(d, 60.0, fromT = 52_000L)
        val end = d.samples.last().t
        assertSettled(d, 8.0, end - 2_000L)
        // through north the short way: never near south
        for (s in d.samples) if (s.speed > 2.0) assertTrue(off(s.camera, 180.0) > 100.0)
    }

    @Test fun aUTurnEndsWithTheWayOfTravelUp() {
        val d = Drive(2, facing = 90.0)
        d.drive(5.0, 7.0)
        d.drive(6.0, 6.0, turn = 30.0)    // 180° round in six seconds, at 22 km/h
        val turned = d.t
        d.drive(5.0, 8.0)
        report("U-turn", d, 52_000L)
        assertNeverDown(d, 70.0, fromT = 52_000L)
        assertSettled(d, 8.0, turned + 2_500L)
    }

    @Test fun aRoundaboutIsFollowedRoundWithoutSwingingTheLongWay() {
        val d = Drive(3, facing = 0.0)
        d.drive(5.0, 8.0)
        d.drive(9.0, 6.0, turn = -30.0)   // 270° round (anticlockwise), out to the east
        val out = d.t
        d.drive(5.0, 9.0)
        report("roundabout", d, 52_000L)
        assertNeverDown(d, 70.0, fromT = 52_000L)
        assertSettled(d, 8.0, out + 2_500L)
    }

    @Test fun backingOutOfASpaceNeverTurnsTheMapRound() {
        for (gearKnown in listOf(true, false)) {
            val d = Drive(4, facing = 0.0, gearKnown = gearKnown)
            d.drive(5.0, 4.0)                 // in, nose first, north
            d.drive(3.0, 0.0)                 // parked
            val parked = d.samples.last().camera
            val backFrom = d.t
            d.drive(6.0, -2.0, turn = -12.0)  // R: out at 7 km/h, the nose swinging round to the west
            d.drive(2.0, 0.0, gear = "R")
            val backTo = d.t
            for (s in d.samples) if (s.t in backFrom..backTo) {
                assertTrue("gear $gearKnown: camera ${s.camera} moved from $parked backing up", off(s.camera, parked) < 3.0)
            }
            d.drive(6.0, 5.0, turn = -5.0)    // D: away, the way the nose now points
            val away = d.t
            d.drive(4.0, 8.0)
            report(if (gearKnown) "backing out (gear)" else "backing out (no gear)", d, backTo)
            assertNeverDown(d, 60.0, fromT = backTo + 3_000L)
            assertSettled(d, 10.0, away + 2_000L)
        }
    }

    @Test fun standingStillTheMapDoesNotMove() {
        val d = Drive(5, facing = 70.0)
        d.drive(5.0, 8.0)
        d.drive(6.0, 0.0)                     // to a stop, the camera's own ease done
        val held = d.samples.last().camera
        val from = d.t
        d.drive(60.0, 0.0)                    // a minute at a light, GPS wandering
        for (s in d.since(from)) assertTrue("camera ${s.camera} moved from $held", off(s.camera, held) < 0.5)
        assertTrue(off(held, 70.0) < 8.0)
    }

    @Test fun aGpsJumpDoesNotSwingTheMap() {
        val d = Drive(6, facing = 90.0)
        d.drive(6.0, 15.0)
        d.jumpNorthM = 50.0
        val at = d.t
        d.drive(6.0, 15.0)
        report("GPS jump", d, at)
        for (s in d.since(at)) assertTrue("camera ${s.camera} after the jump", off(s.camera, 90.0) < 8.0)
    }

    @Test fun aTunnelHoldsTheMapThenItTurnsToTheNewWay() {
        val d = Drive(7, facing = 90.0)
        d.drive(6.0, 20.0)
        val inside = d.t
        d.gps = false
        d.drive(12.0, 20.0, turn = 5.0)       // 60° of curve underground
        val held = d.since(inside)
        val first = held.first().camera
        for (s in held) assertTrue("camera swung in the tunnel: ${s.camera}", off(s.camera, first) < 3.0)
        d.gps = true
        val outAt = d.t
        d.drive(6.0, 20.0)
        report("tunnel exit", d, outAt)
        assertSettled(d, 8.0, outAt + 3_000L)
    }

    @Test fun northUpStaysNorthUpWhateverTheDrive() {
        val d = Drive(8, facing = 200.0)
        d.rig.setNorthUp(d.t, null, true, 0L)
        d.drive(5.0, 8.0)
        d.drive(5.0, 8.0, turn = 25.0)
        for (s in d.samples) assertTrue(abs(s.camera) < 1e-9)
    }

    @Test fun theCameraTurnsSmoothly() {
        // No frame-to-frame jumps through a drive with turns: critically damped, nothing snaps.
        val d = Drive(9, facing = 10.0)
        d.drive(3.0, 8.0)
        d.drive(6.0, 8.0, turn = -25.0)
        d.drive(4.0, 8.0, turn = 15.0)
        d.drive(3.0, 8.0)
        var worst = 0.0
        for (i in 1 until d.samples.size) {
            val a = d.samples[i - 1]; val b = d.samples[i]
            if (a.t < 52_000L) continue
            worst = max(worst, off(a.camera, b.camera))
        }
        println(String.format(java.util.Locale.ROOT, "replay frame-to-frame turn worst %.2f° (50 ms frames)", worst))
        // 50 ms frames: under 2.5° a frame is under 50°/s, a calm turn on screen; and it did turn
        assertTrue("worst frame-to-frame turn $worst°", worst < 2.5)
        assertTrue(worst > 0.5)
    }
}
