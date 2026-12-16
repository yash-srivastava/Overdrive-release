package com.overdrive.app.navmap.motion

import com.overdrive.app.navmap.nav.NavGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TravelHeadingTest {

    /** A car on a flat patch of a city: one fix a second unless told otherwise; positions follow the course driven. */
    private class Car {
        val h = TravelHeading()
        var t = 100_000L
        var lat = 52.3700
        var lng = 4.8900

        /** Drives [seconds] at [speed] m/s moving along [course], fixing every [everyMs]; the fix reports [bearing]. */
        fun fix(
            speed: Double, course: Double, bearing: Double? = course, forward: Boolean? = true,
            acc: Double? = 5.0, everyMs: Long = 1_000L
        ) {
            t += everyMs
            val out = DoubleArray(2)
            RouteTrack.destination(lat, lng, course, speed * everyMs / 1000.0, out)
            lat = out[0]; lng = out[1]
            h.onFix(t, lat, lng, speed, bearing, acc, forward)
        }

        fun live() = h.isLive(t)
    }

    private fun near(expected: Double, actual: Double, tol: Double) =
        assertTrue("$actual not within $tol of $expected", abs(AngleSpring.shortestArc(expected, actual)) <= tol)

    @Test fun crossesNorthTheShortWay() {
        val c = Car()
        for (course in listOf(330.0, 340.0, 350.0, 0.0, 10.0, 20.0, 30.0)) {
            c.fix(12.0, course)
            near(course, c.h.degrees, 1e-6)
        }
        assertTrue(c.live())
    }

    @Test fun aUTurnIsFollowedThroughAndEndsTheWayTheCarGoes() {
        val c = Car()
        repeat(3) { c.fix(6.0, 90.0) }
        // 30° a second round to the west, at 22 km/h
        for (course in listOf(120.0, 150.0, 180.0, 210.0, 240.0, 270.0)) {
            c.fix(6.0, course)
            near(course, c.h.degrees, 1e-6)
        }
        repeat(2) { c.fix(6.0, 270.0) }
        near(270.0, c.h.degrees, 1e-6)
        // A slow U-turn (11 km/h): eased, still all the way round within two fixes of its end.
        val s = Car()
        repeat(3) { s.fix(3.0, 0.0) }
        for (course in listOf(36.0, 72.0, 108.0, 144.0, 180.0)) s.fix(3.0, course)
        repeat(2) { s.fix(3.0, 180.0) }
        near(180.0, s.h.degrees, 2.0)
    }

    @Test fun aRoundaboutIsFollowedAllTheWayRound() {
        val c = Car()
        c.fix(7.0, 0.0)
        var course = 0.0
        // clockwise, 40° a second, once and a third round
        repeat(12) {
            course = AngleSpring.norm(course + 40.0)
            c.fix(7.0, course)
            near(course, c.h.degrees, 1e-6)
        }
        assertTrue(c.live())
    }

    @Test fun reversingOutOfASpaceNeverTurnsItAround() {
        val c = Car()
        // in, nose first, heading north, then parked
        repeat(4) { c.fix(3.0, 0.0) }
        c.fix(0.0, 0.0, bearing = null)
        assertFalse(c.live())
        // R: backing out south, swinging round to the south-east, at up to 9 km/h
        for (course in listOf(180.0, 170.0, 160.0, 150.0, 140.0, 135.0)) {
            c.fix(2.5, course, forward = false)
            near(0.0, c.h.degrees, 1e-6)
            assertFalse(c.live())
        }
        // D: away east, the way the car now faces
        c.fix(0.5, 135.0, bearing = null)
        c.fix(2.2, 90.0)
        near(90.0, c.h.degrees, 1e-6)
        assertTrue(c.live())
    }

    @Test fun reversingWithNoGearKnownCountsOnlyWhenItKeepsOn() {
        val c = Car()
        repeat(3) { c.fix(5.0, 0.0, forward = null) }
        c.fix(0.0, 0.0, bearing = null, forward = null)
        // two fixes backing out at 9 km/h: too sudden for driving forward, held
        c.fix(2.5, 180.0, forward = null)
        c.fix(2.5, 175.0, forward = null)
        near(0.0, c.h.degrees, 1e-6)
        // and forward again the old way
        c.fix(3.0, 5.0, forward = null)
        near(5.0, c.h.degrees, 1e-6)
        // A course that keeps on (three fixes agreeing) is the way the car goes, whatever it was.
        val k = Car()
        repeat(3) { k.fix(8.0, 90.0, forward = null) }
        k.fix(8.0, 270.0, forward = null)
        k.fix(8.0, 268.0, forward = null)
        near(90.0, k.h.degrees, 1e-6)
        k.fix(8.0, 266.0, forward = null)
        near(266.0, k.h.degrees, 1e-6)
    }

    @Test fun aSingleBadBearingAtSpeedIsIgnored() {
        val c = Car()
        repeat(3) { c.fix(15.0, 90.0) }
        c.fix(15.0, 90.0, bearing = 272.0)   // multipath flips the receiver's course for one fix
        near(90.0, c.h.degrees, 1e-6)
        assertTrue(c.live())
        c.fix(15.0, 91.0)
        near(91.0, c.h.degrees, 1e-6)
    }

    @Test fun standstillJitterChangesNothing() {
        val c = Car()
        repeat(3) { c.fix(6.0, 45.0) }
        val r = java.util.Random(7)
        repeat(60) {
            // creeping and parked: speeds under walking pace, the receiver's course anywhere
            c.fix(r.nextDouble() * 1.3, r.nextDouble() * 360.0, bearing = r.nextDouble() * 360.0)
            near(45.0, c.h.degrees, 1e-9)
            assertFalse(c.live())
        }
    }

    @Test fun aCrawlNeedsToPickUpBeforeItsCourseCounts() {
        val c = Car()
        repeat(3) { c.fix(6.0, 45.0) }
        c.fix(0.0, 45.0, bearing = null)
        // 6.5 km/h the other way round a corner: not yet clearly driving
        repeat(3) { c.fix(1.8, 200.0) }
        near(45.0, c.h.degrees, 1e-9)
        c.fix(2.2, 200.0)
        near(200.0, c.h.degrees, 1e-9)
        // once driving, a slowdown to a walking pace still turns it, eased
        c.fix(1.6, 220.0)
        near(210.0, c.h.degrees, 1e-6)
        c.fix(1.2, 300.0)
        near(210.0, c.h.degrees, 1e-6)
        assertFalse(c.live())
    }

    @Test fun aGpsJumpIsNoCourse() {
        // with the receiver's own course: the jump doesn't move it
        val c = Car()
        repeat(3) { c.fix(10.0, 90.0) }
        c.lat += 40.0 / NavGeometry.METERS_PER_DEGREE
        c.fix(10.0, 90.0)
        near(90.0, c.h.degrees, 1e-9)
        // from positions alone: a 40 m leap in a second at 36 km/h is a jump, not a drive
        val p = Car()
        repeat(6) { p.fix(10.0, 90.0, bearing = null) }
        near(90.0, p.h.degrees, 0.5)
        p.lat += 40.0 / NavGeometry.METERS_PER_DEGREE
        p.fix(10.0, 90.0, bearing = null)
        near(90.0, p.h.degrees, 0.5)
        repeat(3) { p.fix(10.0, 90.0, bearing = null) }
        near(90.0, p.h.degrees, 0.5)
    }

    @Test fun nearlyIdenticalFixesGiveNoCourse() {
        val c = Car()
        repeat(3) { c.fix(6.0, 45.0) }
        c.fix(0.0, 45.0, bearing = null)
        // No bearing in the fixes, 10 m accuracy, 2.5 m apart: a course needs 15 m of baseline first.
        repeat(5) {
            c.fix(2.5, 300.0, bearing = null, acc = 10.0)
            near(45.0, c.h.degrees, 1e-9)
        }
        c.fix(2.5, 300.0, bearing = null, acc = 10.0)
        near(300.0, c.h.degrees, 0.5)
    }

    @Test fun aTunnelHoldsItThenItStartsAfresh() {
        val c = Car()
        repeat(3) { c.fix(20.0, 90.0) }
        assertTrue(c.live())
        // no fixes underground: held, and stale
        assertTrue(c.h.isLive(c.t + 2_000L))
        assertFalse(c.h.isLive(c.t + 3_000L))
        // out the far end on a road that curved round: taken at once in a forward gear
        c.fix(20.0, 230.0, everyMs = 20_000L)
        near(230.0, c.h.degrees, 1e-9)
        assertTrue(c.live())
        // with no gear known, a flip after the gap has to be confirmed
        val u = Car()
        repeat(3) { u.fix(20.0, 90.0, forward = null) }
        u.fix(20.0, 260.0, forward = null, everyMs = 20_000L)
        near(90.0, u.h.degrees, 1e-9)
        u.fix(20.0, 262.0, forward = null)
        u.fix(20.0, 264.0, forward = null)
        near(264.0, u.h.degrees, 1e-9)
    }

    @Test fun repeatsOldFixesAndPoorFixesChangeNothing() {
        val c = Car()
        repeat(3) { c.fix(10.0, 90.0) }
        c.h.onFix(c.t, c.lat, c.lng, 10.0, 180.0, 5.0, true)          // the same fix again
        c.h.onFix(c.t - 500L, c.lat, c.lng, 10.0, 180.0, 5.0, true)   // an older one
        near(90.0, c.h.degrees, 1e-9)
        c.fix(10.0, 120.0, acc = 60.0)                                // a 60 m fix: no course
        near(90.0, c.h.degrees, 1e-9)
        c.fix(10.0, 100.0)
        near(100.0, c.h.degrees, 1e-9)
    }

    @Test fun nothingIsKnownUntilTheCarDrivesAndClearForgetsIt() {
        val c = Car()
        assertTrue(c.h.degrees.isNaN())
        c.fix(0.0, 0.0, bearing = 123.0)
        assertTrue(c.h.degrees.isNaN())
        assertFalse(c.live())
        c.fix(5.0, 200.0)
        assertEquals(200.0, c.h.degrees, 1e-9)
        c.h.clear()
        assertTrue(c.h.degrees.isNaN())
        assertFalse(c.h.isLive(c.t))
    }
}
