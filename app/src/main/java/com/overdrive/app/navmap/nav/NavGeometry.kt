package com.overdrive.app.navmap.nav

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Shared spherical geometry for navigation; coordinates/bearings in degrees, distances in meters. */
internal object NavGeometry {
    const val EARTH_RADIUS_M = 6_371_000.0
    const val METERS_PER_DEGREE = EARTH_RADIUS_M * PI / 180.0
    // The guidance segment projection deliberately uses a different, fixed scale.
    const val GUIDANCE_METERS_PER_DEGREE = 111_320.0

    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2) * sin(dLng / 2)
        return EARTH_RADIUS_M * 2 * atan2(sqrt(h), sqrt(1 - h))
    }

    fun haversineMeters(a: GeoPoint, b: GeoPoint): Double =
        haversineMeters(a.lat, a.lng, b.lat, b.lng)

    /** Initial bearing (forward azimuth), normalized to [0, 360). */
    fun bearing(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLng = Math.toRadians(lng2 - lng1)
        val y = sin(dLng) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dLng)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Shortest signed angular delta for navigation headings. */
    fun shortestArc(from: Double, to: Double): Double = ((to - from + 540.0) % 360.0) - 180.0

    /** Great-circle destination; caller chooses the result representation without an extra allocation. */
    inline fun <T> destination(
        lat: Double, lng: Double, bearingDeg: Double, distM: Double,
        result: (Double, Double) -> T
    ): T {
        val d = distM / EARTH_RADIUS_M
        val br = Math.toRadians(bearingDeg)
        val p1 = Math.toRadians(lat)
        val l1 = Math.toRadians(lng)
        val p2 = asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(br))
        val l2 = l1 + atan2(sin(br) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2))
        return result(Math.toDegrees(p2), Math.toDegrees(l2))
    }
}
