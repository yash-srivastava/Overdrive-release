package com.overdrive.app.navmap.nav

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VehicleMotionEstimatorCourseTest {

    private fun off(a: Double, b: Double) = abs(NavGeometry.shortestArc(a, b))

    /** Fixes a second apart along [courses] at [speed] m/s, each reporting its own course as the bearing. */
    private fun drive(e: VehicleMotionEstimator, start: Long, speed: Double, courses: List<Double>, from: DoubleArray): Long {
        var t = start
        for (c in courses) {
            t += 1_000L
            NavGeometry.destination(from[0], from[1], c, speed) { la, lo -> from[0] = la; from[1] = lo }
            e.onTruthPoint(from[0], from[1], speed, c, 5.0, t)
        }
        return t
    }

    @Test fun theDeadReckonedCourseTurnsWithTheCar() {
        val e = VehicleMotionEstimator()
        val p = doubleArrayOf(52.37, 4.89)
        var t = drive(e, 10_000L, 10.0, listOf(90.0, 90.0, 90.0, 90.0), p)
        // a right turn, 30° a second, onto a road south
        t = drive(e, t, 10.0, listOf(120.0, 150.0, 180.0), p)
        val m = e.estimate(t, t)!!
        // one fix behind at most (it was 0.22 of each change, ~60° short here)
        assertTrue("course ${m.bearingDeg}", off(m.bearingDeg, 180.0) < 15.0)
        t = drive(e, t, 10.0, listOf(180.0), p)
        assertTrue(off(e.estimate(t, t)!!.bearingDeg, 180.0) < 4.0)
    }

    @Test fun aSingleReversedBearingAtSpeedOnlyNudgesIt() {
        val e = VehicleMotionEstimator()
        val p = doubleArrayOf(52.37, 4.89)
        var t = drive(e, 10_000L, 15.0, listOf(0.0, 0.0, 0.0, 0.0), p)
        // multipath: one fix reports the course backwards
        t += 1_000L
        NavGeometry.destination(p[0], p[1], 0.0, 15.0) { la, lo -> p[0] = la; p[1] = lo }
        e.onTruthPoint(p[0], p[1], 15.0, 180.0, 5.0, t)
        assertTrue(off(e.estimate(t, t)!!.bearingDeg, 0.0) <= 36.0 + 1e-9)
        // and the next good fixes take it straight back
        t = drive(e, t, 15.0, listOf(0.0, 0.0), p)
        assertTrue(off(e.estimate(t, t)!!.bearingDeg, 0.0) < 3.0)
    }
}
