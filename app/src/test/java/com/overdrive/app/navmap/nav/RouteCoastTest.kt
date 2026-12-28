package com.overdrive.app.navmap.nav

import com.overdrive.app.navmap.motion.AngleSpring
import com.overdrive.app.navmap.motion.RouteTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** #2793: a drive second by second, with GPS there or not: where the map takes the car to be. */
class RouteCoastTest {

    /** A road of [km] that winds, a point every 25 m. */
    private fun road(km: Double, bend: Double = 40.0, startDeg: Double = 0.0): RouteTrack {
        val pts = ArrayList<GeoPoint>()
        var lat = 46.60
        var lng = 8.55
        var s = 0.0
        while (s <= km * 1000) {
            pts.add(GeoPoint(lat, lng))
            val h = Math.toRadians(startDeg + bend * sin(s / 900.0))
            lat += 25.0 * cos(h) / NavGeometry.METERS_PER_DEGREE
            lng += 25.0 * sin(h) / (NavGeometry.METERS_PER_DEGREE * cos(Math.toRadians(lat)))
            s += 25.0
        }
        return RouteTrack.of(NavRoute(pts, emptyList(), km * 1000, km * 60))!!
    }

    /** The car on [track]: every [second] it drives on and the map asks where it is. */
    private inner class Drive(var track: RouteTrack, val coast: RouteCoast = RouteCoast(), val speedometer: Double = 1.0) {
        var now = 5_000_000L
        var s = 100.0
        var taken = true
        var place: RouteCoast.Place? = null

        /** The point [along] the road, [side] metres to the right of it. */
        fun at(along: Double, side: Double = 0.0): DoubleArray {
            val p = DoubleArray(2)
            track.pointAt(along, p)
            val b = Math.toRadians(track.chordBearing(along, 5.0, 5.0))
            RouteTrack.offset(p[0], p[1], side * cos(b), -side * sin(b), p)
            return p
        }

        /** [gps]: what GPS says now (null: nothing); [accuracy] as it claims. */
        fun second(mps: Double, accuracy: Double = 5.0, says: Boolean = true, gps: (Drive) -> DoubleArray? = { it.at(it.s) }) {
            now += 1_000L
            s += mps
            coast.follow(track)
            coast.drive(now, if (says) mps * speedometer else Double.NaN)
            val f = gps(this)
            taken = f == null || coast.take(now - 200L, f[0], f[1], accuracy, s)
            place = coast.place(now)
        }

        fun seconds(n: Int, mps: Double, gps: (Drive) -> DoubleArray? = { it.at(it.s) }) = repeat(n) { second(mps, gps = gps) }

        fun error() = place!!.alongM - s
    }

    private val none: (Drive) -> DoubleArray? = { null }

    @Test fun whileGpsIsThereItIsTakenAsItComes() {
        val d = Drive(road(10.0))
        repeat(200) { i ->
            d.second(25.0, accuracy = 8.0) { it.at(it.s + if (i % 2 == 0) 4.0 else -4.0, if (i % 3 == 0) 9.0 else -7.0) }
            assertTrue(d.taken)
            assertNull(d.place)
        }
    }

    @Test fun inALongTunnelTheCarGoesOnAlongTheRoute() {
        // a speedometer that reads 4 % too much, as many do
        val d = Drive(road(25.0), speedometer = 1.04)
        d.seconds(160, 25.0)
        val inside = d.s
        d.seconds(2, 25.0, none)
        d.second(25.0, gps = none)
        assertNotNull("goes on by the third second", d.place)
        // 16 km at 80 km/h
        repeat(720) {
            d.second(22.2, gps = none)
            val gone = d.s - inside
            assertTrue("${d.error()} m after $gone m", abs(d.error()) <= 10.0 + gone * 0.01)
            val way = d.track.chordBearing(d.s, 10.0, 10.0)
            assertTrue("turned ${d.place!!.bearingDeg} on a road of $way", abs(AngleSpring.shortestArc(way, d.place!!.bearingDeg)) < 12.0)
        }
        assertEquals(d.place!!.alongM, d.track.run { val o = DoubleArray(2); project(d.place!!.lat, d.place!!.lng, d.place!!.alongM, 200.0, o); o[0] }, 1.0)
    }

    @Test fun theSpeedometerIsLearnedWithinAKilometreAndBetterInEachTunnel() {
        for (reads in listOf(1.06, 1.03, 0.98)) {
            val d = Drive(road(25.0), speedometer = reads)
            d.seconds(8, 0.0)
            // pulling away, then a steady kilometre
            for (v in 2..28 step 2) d.second(v.toDouble())
            d.seconds(36, 28.0)
            d.seconds(120, 28.0, none)
            val gone = 120 * 28.0
            assertTrue("reads $reads: ${d.error()} m", abs(d.error()) <= gone * 0.02)
            d.seconds(10, 28.0)
            assertNull(d.place)
            d.seconds(200, 28.0, none)
            assertTrue("reads $reads, the second: ${d.error()} m", abs(d.error()) <= 12.0 + 200 * 28.0 * 0.004)
        }
    }

    @Test fun positionsFromTheMobileNetworkAreLeftOutInATunnel() {
        val d = Drive(road(25.0))
        d.seconds(60, 25.0)
        repeat(300) { i ->
            if (i % 5 == 4) {
                d.second(25.0, accuracy = 190.0) { it.at(it.s - 200.0, 300.0) }
                assertFalse(d.taken)
            } else d.second(25.0, gps = none)
            if (i >= 2) assertTrue("${d.error()} m", abs(d.error()) < 60.0)
        }
    }

    @Test fun oneSuchPositionIsLeftOutAtOnceNotSecondsLater() {
        val d = Drive(road(5.0))
        d.seconds(60, 25.0)
        d.second(25.0, accuracy = 190.0) { it.at(it.s, 180.0) }
        assertFalse(d.taken)
        assertTrue(abs(d.error()) < 10.0)
        d.second(25.0)
        assertTrue(d.taken)
        assertNull(d.place)
    }

    @Test fun jumpsAtTheEndOfTheTunnelAreLeftOut() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        d.seconds(200, 25.0, none)
        // GPS is back, sure of itself and wrong: it jumps from side to side
        for (side in listOf(140.0, -90.0, 260.0, -170.0, 75.0, -210.0, 130.0)) {
            d.second(25.0, accuracy = 12.0) { it.at(it.s + side, side) }
            assertFalse("$side m off", d.taken)
            assertTrue(abs(d.error()) < 80.0)
        }
        // two that agree, by the road: it is there
        d.second(25.0, accuracy = 12.0) { it.at(it.s, 15.0) }
        assertFalse(d.taken)
        d.second(25.0, accuracy = 12.0) { it.at(it.s, 11.0) }
        assertTrue(d.taken)
        assertNull(d.place)
        // and one more jump soon after changes nothing
        d.seconds(8, 25.0)
        d.second(25.0, accuracy = 12.0) { it.at(it.s, 160.0) }
        assertFalse(d.taken)
        assertTrue(abs(d.error()) < 15.0)
        d.second(25.0)
        d.second(25.0)
        assertTrue(d.taken)
        assertNull(d.place)
    }

    @Test fun jumpsAreLeftOutAtAWalkBehindTheTunnelToo() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        d.seconds(100, 25.0, none)
        d.seconds(3, 20.0)
        assertNull(d.place)
        // a roundabout right behind it
        d.seconds(5, 4.0)
        d.second(4.0, accuracy = 12.0) { it.at(it.s, 160.0) }
        assertFalse(d.taken)
        assertTrue(abs(d.error()) < 15.0)
    }

    @Test fun aCarThatDidLeaveTheRouteInTheTunnelIsFoundWithinSeconds() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        d.seconds(150, 25.0, none)
        // it took the exit inside: another road, further and further away
        var gone = 0.0
        var found = -1
        for (i in 1..20) {
            gone += 25.0
            d.second(25.0, accuracy = 10.0) { it.at(it.s - gone, 200.0 + gone) }
            // (it moves √2 as fast as the speedometer says here: a hill, a wide curve)
            if (d.taken && d.place == null) { found = i; break }
        }
        assertTrue("not found", found > 0)
        assertTrue("after $found s", found in 5..12)
        // and from then on every position counts again
        repeat(10) {
            gone += 25.0
            d.second(25.0, accuracy = 10.0) { it.at(it.s - gone, 200.0 + gone) }
            assertTrue(d.taken)
            assertNull(d.place)
        }
    }

    @Test fun aShortGapEndsWithTheFirstPosition() {
        val d = Drive(road(5.0))
        d.seconds(60, 25.0)
        d.seconds(5, 25.0, none)
        assertNotNull(d.place)
        d.second(25.0)
        assertTrue(d.taken)
        assertNull(d.place)
        // off the route as well: a wrong turn under a bridge
        d.seconds(20, 25.0)
        d.seconds(4, 25.0, none)
        d.second(25.0) { it.at(it.s, 80.0) }
        assertTrue(d.taken)
        assertNull(d.place)
    }

    @Test fun aSlowCarWithoutGpsIsInACarPark() {
        val d = Drive(road(5.0))
        d.seconds(60, 14.0)
        d.seconds(6, 3.0)
        repeat(180) {
            d.second(3.5, gps = none)
            assertNull(d.place)
        }
        // back in the street
        d.second(5.0)
        assertTrue(d.taken)
    }

    @Test fun aTrafficJamInTheTunnelHoldsTheCar() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        d.seconds(40, 25.0, none)
        val s = d.place!!.alongM
        d.seconds(1, 0.0, none)
        d.seconds(300, 0.0, none)
        assertEquals(s, d.place!!.alongM, 15.0)
        d.seconds(60, 6.0, none)
        assertTrue(abs(d.error()) < 40.0)
    }

    @Test fun withoutTheCarsOwnSpeedNothingIsGuessed() {
        val d = Drive(road(5.0))
        repeat(60) { d.second(25.0, says = false) }
        repeat(20) {
            d.second(25.0, says = false, gps = none)
            assertNull(d.place)
        }
        d.second(25.0, accuracy = 190.0, says = false) { it.at(it.s, 100.0) }
        assertTrue(d.taken)
    }

    @Test fun aMomentWithoutASpeedDoesNotEndIt() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        d.seconds(60, 25.0, none)
        repeat(3) {
            d.second(25.0, says = false, gps = none)
            assertTrue(d.place != null && abs(d.error()) < 30.0)
        }
        // no question answered for a while either (the car's service starts anew)
        d.now += 7_000L
        d.s += 7 * 25.0
        d.second(25.0, gps = none)
        assertTrue("${d.error()} m", abs(d.error()) < 40.0)
        // for good: there is nothing to go by any more
        repeat(12) { d.second(25.0, says = false, gps = none) }
        assertNull(d.place)
    }

    @Test fun aPositionThatStandsStillWhileTheCarDrivesIsNone() {
        for (mps in listOf(25.0, 14.0, 9.0)) {
            val d = Drive(road(12.0))
            d.seconds(60, mps)
            val stuck = d.at(d.s)
            repeat(60) { i ->
                d.second(mps) { stuck }
                if (i >= 4) assertTrue("$mps m/s: ${d.place?.alongM} m", d.place != null && abs(d.error()) < 40.0)
            }
        }
        // standing, the same place again and again is right
        val e = Drive(road(5.0))
        e.seconds(60, 25.0)
        e.seconds(3, 8.0)
        val here = e.at(e.s)
        repeat(60) {
            e.second(0.0) { here }
            assertTrue(e.taken)
            assertNull(e.place)
        }
    }

    @Test fun theDestinationIsNeverReachedByGuessing() {
        val d = Drive(road(5.0))
        d.seconds(60, 25.0)
        repeat(300) {
            d.second(25.0, gps = none)
            if (d.place != null) assertTrue(d.place!!.alongM <= d.track.length - 50.0)
        }
        // and it doesn't begin on the last stretch: the car park under the destination
        val e = Drive(road(2.0))
        while (e.s < e.track.length - 250.0) e.second(12.0)
        repeat(30) {
            e.second(9.0, gps = none)
            assertNull(e.place)
        }
    }

    @Test fun aCarOffItsRouteIsNotPutBackOnIt() {
        val d = Drive(road(5.0))
        d.seconds(60, 25.0)
        d.seconds(6, 25.0) { it.at(it.s, 120.0) }
        assertTrue(d.taken)
        repeat(20) {
            d.second(25.0, gps = none)
            assertNull(d.place)
        }
    }

    @Test fun aPositionThatStoodStillIsNoneWhenTheCarStopsEither() {
        val d = Drive(road(5.0))
        d.seconds(60, 25.0)
        val stuck = d.at(d.s)
        d.seconds(3, 25.0) { stuck }
        repeat(20) {
            d.second(0.0) { stuck }
            assertFalse(d.taken)
            assertTrue("${d.error()} m", abs(d.error()) < 30.0)
        }
    }

    @Test fun aCarThatTurnedRoundIsNotTakenOn() {
        val d = Drive(road(5.0))
        d.seconds(100, 20.0)
        // back the way it came, on the same road
        repeat(12) {
            d.s -= 40.0
            d.second(20.0)
        }
        repeat(20) {
            d.s -= 40.0
            d.second(20.0, gps = none)
            assertNull(d.place)
        }
    }

    @Test fun aSpeedometerThatIsFarOffIsNotTrusted() {
        // miles for kilometres
        val d = Drive(road(12.0), speedometer = 0.62)
        d.seconds(120, 25.0)
        repeat(30) {
            d.second(25.0, gps = none)
            assertNull(d.place)
        }
    }

    @Test fun aNewRouteInTheTunnelGoesOnWhereTheCarIs() {
        val whole = road(20.0)
        val d = Drive(whole)
        d.seconds(60, 25.0)
        d.seconds(100, 25.0, none)
        // planned anew from about here (a stop dropped, traffic): the same road without its first 3 km
        val rest = RouteTrack.of(NavRoute(whole.route.points.drop(120), emptyList(), 0.0, 0.0))!!
        d.track = rest
        d.s -= 3_000.0
        repeat(100) {
            d.second(25.0, gps = none)
            assertTrue("${d.error()} m", abs(d.error()) < 40.0)
        }
        // one that goes elsewhere: nothing is known on it until GPS is back
        d.track = road(8.0, startDeg = 120.0)
        d.second(25.0, gps = none)
        assertNull(d.place)
    }

    @Test fun theSamePositionFromTwoSourcesCountsOnce() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        d.seconds(100, 25.0, none)
        d.second(25.0)
        assertFalse(d.taken)
        // the car's service sends it again, a little older or newer by its clock
        val p = d.at(d.s)
        assertFalse(d.coast.take(d.now - 160L, p[0], p[1], 5.0, d.s))
        assertNotNull(d.coast.place(d.now))
        // another position right behind it is one of its own
        val q = d.at(d.s + 3.0)
        assertTrue(d.coast.take(d.now - 100L, q[0], q[1], 5.0, d.s))
        assertNull(d.coast.place(d.now))
    }

    @Test fun aLongPauseForgetsWhereTheCarWas() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        d.seconds(10, 25.0, none)
        assertNotNull(d.place)
        // the head unit slept, or the map was away
        d.now += 70_000L
        d.second(25.0, gps = none)
        assertNull(d.place)
    }

    @Test fun afterALongGapItSaysHowFarOffItWas() {
        val d = Drive(road(12.0))
        d.seconds(60, 25.0)
        assertTrue(d.coast.missedM.isNaN())
        d.seconds(100, 25.0, none)
        d.s += 70.0
        d.seconds(2, 25.0)
        assertTrue(d.taken)
        assertEquals(70.0, d.coast.missedM, 8.0)
    }

    @Test fun aPositionOfUnknownAgeIsNoNews() {
        val d = Drive(road(5.0))
        d.seconds(60, 25.0)
        val p = d.at(d.s, 500.0)
        assertTrue(d.coast.take(0L, p[0], p[1], 5.0, d.s))
        d.second(25.0, gps = none)
        d.second(25.0, gps = none)
        assertTrue(d.place != null && abs(d.error()) < 20.0)
    }

    @Test fun theEndOfGuidanceForgetsAll() {
        val d = Drive(road(5.0))
        d.seconds(60, 25.0)
        d.seconds(10, 25.0, none)
        assertNotNull(d.place)
        d.coast.follow(null)
        assertNull(d.coast.place(d.now))
        assertTrue(d.coast.take(d.now, 1.0, 1.0, 400.0, Double.NaN))
        assertFalse(d.coast.coasting)
    }
}
