package com.overdrive.app.navmap.motion

import com.overdrive.app.navmap.nav.GeoPoint
import com.overdrive.app.navmap.nav.NavGeometry
import com.overdrive.app.navmap.nav.NavRoute
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NavMotionModelHeadingTest {

    private val lat0 = 52.3700
    private val lng0 = 4.8900
    private val mPerDeg = NavGeometry.METERS_PER_DEGREE

    private fun off(expected: Double, actual: Double) = abs(AngleSpring.shortestArc(expected, actual))

    /** A route due north from (lat0, lng0), [lengthM] long, one point every 50 m. */
    private fun northRoute(lengthM: Double = 2_000.0): RouteTrack {
        val pts = (0..(lengthM / 50.0).toInt()).map { GeoPoint(lat0 + it * 50.0 / mPerDeg, lng0) }
        return RouteTrack.of(NavRoute(pts, emptyList(), lengthM, 0.0))!!
    }

    private fun snapTo(track: RouteTrack): (Double, Double, NavMotionModel.Snap) -> Boolean {
        val out = DoubleArray(2)
        return { la, lo, s ->
            track.project(la, lo, track.length / 2, track.length, out)
            s.alongM = out[0]
            s.offsetM = out[1]
            true
        }
    }

    @Test fun offTheRouteTheCameraTurnsTheShortWayAcrossNorth() {
        val m = NavMotionModel()
        m.seedBearing(330.0)
        var t = 10_000L
        // standing first (the pose seeds, the heading held), then driving off at 30°: the camera follows
        m.update(t, lat0, lng0, 0.0, 0.0, 0L, null, 330.0, false)
        repeat(80) { i ->
            t += 50L
            m.update(t, lat0, lng0 + i * 1e-5, 10.0, 30.0, t / 1000L, null, 30.0, true)
            val b = m.cameraBearing
            assertTrue("camera went the long way: $b", b >= 325.0 || b <= 35.0)
        }
        assertTrue(off(30.0, m.cameraBearing) < 1.0)
        assertTrue(off(30.0, m.puckBearing) < 0.1)
    }

    @Test fun aHeldHeadingHoldsCameraAndPuckWhateverTheEstimateSays() {
        val m = NavMotionModel()
        m.seedBearing(0.0)
        var t = 10_000L
        // backing up: the estimate moves south (its course 180), the travel heading is held at 0
        repeat(60) { i ->
            t += 50L
            m.update(t, lat0 - i * 2e-6, lng0, 2.0, 180.0, t / 1000L, null, 0.0, false)
        }
        assertTrue(off(0.0, m.cameraBearing) < 1e-6)
        assertTrue(off(0.0, m.puckBearing) < 1e-6)
    }

    @Test fun aResetKeepsTheShownHeading() {
        val m = NavMotionModel()
        m.seedBearing(120.0)
        var t = 10_000L
        repeat(40) { t += 50L; m.update(t, lat0, lng0, 8.0, 120.0, t / 1000L, null, 120.0, true) }
        // back from a pause: the first estimate has no bearing (0) and the car stands
        m.reset()
        repeat(40) { t += 50L; m.update(t, lat0, lng0, 0.0, 0.0, 1L, null, 120.0, false) }
        assertTrue(off(120.0, m.cameraBearing) < 1e-6)
        // or nothing is known yet at all: still the bearing shown
        m.reset()
        repeat(10) { t += 50L; m.update(t, lat0, lng0, 0.0, 0.0, 2L, null, Double.NaN, false) }
        assertTrue(off(120.0, m.cameraBearing) < 1e-6)
        // and driving on after the pause: the heading now, at once
        m.reset()
        t += 50L
        m.update(t, lat0, lng0, 9.0, 200.0, 3L, null, 200.0, true)
        assertTrue(off(200.0, m.cameraBearing) < 1e-6)
    }

    @Test fun onTheRouteItsDirectionLeadsEvenStanding() {
        val track = northRoute()
        val m = NavMotionModel()
        m.setTrack(track)
        // the view was left facing east (free drive), the car stands at the route's start
        m.seedBearing(90.0)
        var t = 10_000L
        val snap = snapTo(track)
        val la = lat0 + 100.0 / mPerDeg
        repeat(60) { i ->
            t += 50L
            m.update(t, la, lng0, 0.0, 90.0, 1L + i / 20, snap, 90.0, false)
        }
        assertTrue(m.onRoute)
        assertTrue("camera ${m.cameraBearing}", off(0.0, m.cameraBearing) < 2.0)
        assertTrue(off(0.0, m.puckBearing) < 0.5)
    }

    @Test fun drivingAgainstTheRouteLeavesItAndTheWayItGoesLeads() {
        val track = northRoute()
        val m = NavMotionModel()
        m.setTrack(track)
        m.seedBearing(0.0)
        val snap = snapTo(track)
        var t = 10_000L
        var la = lat0 + 1_000.0 / mPerDeg
        // on the route, driving it north
        repeat(60) { i ->
            t += 50L
            la += 0.5 / mPerDeg
            m.update(t, la, lng0, 10.0, 0.0, 1L + i / 20, snap, 0.0, true)
        }
        assertTrue(m.onRoute)
        // turned round (the U-turn the route didn't ask for): driving south along it
        var stamp = 100L
        var left = -1
        repeat(100) { i ->
            t += 50L
            la -= 0.5 / mPerDeg
            if (i % 20 == 0) stamp++
            m.update(t, la, lng0, 10.0, 180.0, stamp, snap, 180.0, true)
            if (left < 0 && !m.onRoute) left = i
        }
        assertFalse(m.onRoute)
        assertTrue("left the route after ${left * 50} ms", left in 0..45)
        assertTrue("camera ${m.cameraBearing}", off(180.0, m.cameraBearing) < 5.0)
    }

    @Test fun aWrongWayStartNeverEntersTheRoute() {
        val track = northRoute()
        val m = NavMotionModel()
        m.setTrack(track)
        m.seedBearing(180.0)
        val snap = snapTo(track)
        var t = 10_000L
        var la = lat0 + 1_500.0 / mPerDeg
        repeat(100) { i ->
            t += 50L
            la -= 0.5 / mPerDeg
            m.update(t, la, lng0, 10.0, 180.0, 1L + i / 20, snap, 180.0, true)
            assertFalse(m.onRoute)
        }
        assertTrue(off(180.0, m.cameraBearing) < 1.0)
    }

    @Test fun aHairpinOnTheRouteIsNotAWrongWay() {
        // north 500 m, then a tight hairpin back south on a parallel lane 20 m east
        val pts = ArrayList<GeoPoint>()
        for (i in 0..10) pts.add(GeoPoint(lat0 + i * 50.0 / mPerDeg, lng0))
        val east = 20.0 / (mPerDeg * Math.cos(Math.toRadians(lat0)))
        for (i in 10 downTo 0) pts.add(GeoPoint(lat0 + i * 50.0 / mPerDeg, lng0 + east))
        val track = RouteTrack.of(NavRoute(pts, emptyList(), 1_020.0, 0.0))!!
        val m = NavMotionModel()
        m.setTrack(track)
        m.seedBearing(0.0)
        val out = DoubleArray(2)
        var hint = 0.0
        val snap: (Double, Double, NavMotionModel.Snap) -> Boolean = { la, lo, s ->
            track.project(la, lo, hint, 60.0, out)
            hint = out[0]
            s.alongM = out[0]; s.offsetM = out[1]
            true
        }
        // drive the route itself, 8 m/s, the travel heading the course along it one fix (1 s) late
        val p = DoubleArray(2)
        var t = 10_000L
        var s = 0.0
        var stamp = 0L
        var heading = 0.0
        while (s < track.length - 5.0) {
            t += 50L
            s += 0.4
            track.pointAt(s, p)
            if (t % 1_000L == 0L) {
                stamp++
                heading = track.chordBearing((s - 8.0).coerceAtLeast(0.0), 4.0, 4.0)
            }
            m.update(t, p[0], p[1], 8.0, heading, stamp, snap, heading, true)
            if (s > 30.0) assertTrue("left the route at $s m", m.onRoute)
        }
        assertTrue(off(180.0, m.cameraBearing) < 5.0)
    }
}
