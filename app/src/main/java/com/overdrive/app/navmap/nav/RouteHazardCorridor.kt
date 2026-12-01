package com.overdrive.app.navmap.nav

/**
 * Coarse index for route-preview hazard counts. Shared conservative block bounds reject only
 * segments beyond the radius; surviving segments still use the guidance engine's exact test.
 * The route points must remain unchanged for the lifetime of this index.
 */
internal class RouteHazardCorridor(
    private val points: List<GeoPoint>,
    private val radiusM: Double
) {
    private val segmentCount = (points.size - 1).coerceAtLeast(0)
    private val bounds: RouteMatchBounds

    init {
        require(radiusM.isFinite() && radiusM >= 0.0)
        bounds = RouteMatchBounds(points)
    }

    fun contains(lat: Double, lng: Double, guidance: NavGuidanceEngine): Boolean {
        var start = 0
        while (start < segmentCount) {
            val end = start + minOf(RouteMatchBounds.BLOCK_SEGMENTS, segmentCount - start)
            if (bounds.skipBlock(start, lat, lng, radiusM) == start &&
                scan(lat, lng, guidance, start, end)) return true
            start = end
        }
        return false
    }

    private fun scan(lat: Double, lng: Double, guidance: NavGuidanceEngine, start: Int, end: Int): Boolean {
        for (i in start until end) {
            val a = points[i]
            val b = points[i + 1]
            if (guidance.pointToSegmentMeters(lat, lng, a.lat, a.lng, b.lat, b.lng) <= radiusM) return true
        }
        return false
    }
}
