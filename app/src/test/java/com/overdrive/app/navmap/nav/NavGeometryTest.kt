package com.overdrive.app.navmap.nav

import com.overdrive.app.navmap.motion.RouteTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class NavGeometryTest {
    private val guidance = NavGuidanceEngine()
    private val degreeM = 6_371_000.0 * PI / 180.0

    @Test fun sphericalDistancesAgreeAcrossCallers() {
        val cases = listOf(
            GeoPoint(0.0, 0.0) to GeoPoint(0.0, 1.0),
            GeoPoint(0.0, 179.9) to GeoPoint(0.0, -179.9),
            GeoPoint(89.0, 15.0) to GeoPoint(89.1, 16.0),
            GeoPoint(-32.5, 15.0) to GeoPoint(-32.5, 15.0)
        )
        for ((a, b) in cases) {
            val d = NavGeometry.haversineMeters(a, b)
            assertEquals(d, guidance.haversineMeters(a.lat, a.lng, b.lat, b.lng), 0.0)
            assertEquals(d, RouteTrack.haversine(a.lat, a.lng, b.lat, b.lng), 0.0)
            assertEquals(d, NavGeometry.haversineMeters(b, a), 1e-8)
        }
        assertEquals(degreeM, NavGeometry.haversineMeters(0.0, 0.0, 0.0, 1.0), 1e-6)
        assertEquals(0.2 * degreeM, NavGeometry.haversineMeters(0.0, 179.9, 0.0, -179.9), 1e-6)
        assertEquals(0.0, NavGeometry.haversineMeters(45.0, 90.0, 45.0, 90.0), 0.0)
        assertTrue(NavGeometry.haversineMeters(Double.NaN, 0.0, 0.0, 0.0).isNaN())
    }

    @Test fun bearingsAndDestinationKeepTheirConventions() {
        assertEquals(0.0, NavGeometry.bearing(0.0, 0.0, 1.0, 0.0), 1e-9)
        assertEquals(90.0, NavGeometry.bearing(0.0, 0.0, 0.0, 1.0), 1e-9)
        assertEquals(180.0, NavGeometry.bearing(0.0, 0.0, -1.0, 0.0), 1e-9)
        assertEquals(270.0, RouteTrack.bearing(0.0, 0.0, 0.0, -1.0), 1e-9)
        assertEquals(2.0, NavGeometry.shortestArc(359.0, 1.0), 0.0)
        assertEquals(-2.0, NavGeometry.shortestArc(1.0, 359.0), 0.0)
        assertEquals(-180.0, NavGeometry.shortestArc(0.0, 180.0), 0.0)

        val out = DoubleArray(2)
        RouteTrack.destination(0.0, 179.5, 90.0, degreeM, out)
        val point = NavGeometry.destination(0.0, 179.5, 90.0, degreeM, ::GeoPoint)
        assertEquals(0.0, out[0], 1e-9)
        // The existing destination math deliberately leaves longitude unwrapped.
        assertEquals(180.5, out[1], 1e-9)
        assertEquals(point.lat, out[0], 0.0)
        assertEquals(point.lng, out[1], 0.0)
    }
}
