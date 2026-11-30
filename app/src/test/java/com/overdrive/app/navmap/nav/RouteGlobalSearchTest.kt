package com.overdrive.app.navmap.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

class RouteGlobalSearchTest {
    private val engine = NavGuidanceEngine { }

    private fun start(points: List<GeoPoint>) = engine.start(NavRoute(points, emptyList(), 0.0, 0.0))

    private data class Projection(val lat: Double, val lng: Double, val t: Double, val distance: Double)

    // Unpruned reference: the original local-meter projection, independent of block bounds.
    private fun project(q: GeoPoint, a: GeoPoint, b: GeoPoint): Projection {
        val scale = 111_320.0 * cos(Math.toRadians(a.lat))
        val dx = (b.lng - a.lng) * scale
        val dy = (b.lat - a.lat) * 111_320.0
        val px = (q.lng - a.lng) * scale
        val py = (q.lat - a.lat) * 111_320.0
        val length = dx * dx + dy * dy
        val t = if (length <= 1e-9) 0.0 else ((px * dx + py * dy) / length).coerceIn(0.0, 1.0)
        val x = t * dx; val y = t * dy
        return Projection(a.lat + y / 111_320.0, if (abs(scale) < 1e-9) a.lng else a.lng + x / scale,
            t, sqrt((px - x) * (px - x) + (py - y) * (py - y)))
    }

    private fun checkGlobal(points: List<GeoPoint>, q: GeoPoint, from: Double) {
        val arc = DoubleArray(points.size)
        for (i in 1 until points.size) {
            val a = points[i - 1]; val b = points[i]
            arc[i] = arc[i - 1] + engine.haversineMeters(a.lat, a.lng, b.lat, b.lng)
        }
        val projections = (0 until points.size - 1).map { project(q, points[it], points[it + 1]) }
        fun along(i: Int) = arc[i] + projections[i].t * (arc[i + 1] - arc[i])
        val eligible = projections.indices.filter { !(arc[it + 1] < from) && along(it) >= from }
        val best = eligible.map { projections[it].distance }.filter { it < Double.MAX_VALUE }.minOrNull()
        val earliest = if (best == null) null else eligible.firstOrNull { projections[it].distance <= best + 5.0 }
        val actual = engine.approachAfter(q.lat, q.lng, from)
        if (earliest == null) assertNull(actual) else {
            val p = projections[earliest]
            assertEquals(along(earliest), actual!!.alongM, 1e-8)
            assertEquals(p.lat, actual.lat, 1e-12)
            assertEquals(p.lng, actual.lng, 1e-12)
        }
        val snap = engine.snapToRoute(q.lat, q.lng)
        if (points.size < 2) {
            assertNull(snap)
            return
        }
        val winner = projections.indices.filter { projections[it].distance < Double.MAX_VALUE }
            .minByOrNull { projections[it].distance }
        val p = if (winner == null) Projection(points[0].lat, points[0].lng, 0.0, Double.MAX_VALUE)
            else projections[winner]
        val a = points[winner ?: 0]
        assertEquals(p.distance, snap!!.offsetM, 1e-8)
        assertEquals(p.lat, snap.lat, 1e-12)
        assertEquals(p.lng, snap.lng, 1e-12)
        assertEquals(arc[winner ?: 0] + engine.haversineMeters(a.lat, a.lng, p.lat, p.lng), snap.alongRouteM, 1e-8)
    }

    @Test fun globalSearchMatchesExhaustiveReference() {
        val random = Random(43)
        for (count in listOf(0, 1, 2, 32, 33, 34, 64, 65, 66, 97, 257)) {
            for (base in listOf(-89.99, 0.0, 45.0, 89.99)) {
                val points = List(count) { i ->
                    val step = min(i, count - i) / 3 // duplicate vertices and returning legs
                    GeoPoint(base + step * 0.00001, if (base == -89.99) {
                        if (i < count / 2) 179.999 else -179.999
                    } else 8.0 + step * 0.0002)
                }
                start(points)
                repeat(20) {
                    val p = points.randomOrNull(random) ?: GeoPoint(0.0, 0.0)
                    val q = GeoPoint(p.lat + random.nextDouble(-0.001, 0.001), p.lng)
                    val length = engine.routeArcLengthMeters()
                    val from = listOf(0.0, length * random.nextDouble(), length, length + 1.0,
                        Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY).random(random)
                    checkGlobal(points, q, from)
                }
            }
        }
    }

    @Test fun malformedGeometryAndQueriesRetainFallback() {
        val points = List(130) { i -> when (i) {
            32 -> GeoPoint(Double.NaN, 0.0)
            80 -> GeoPoint(91.0, 0.0)
            else -> GeoPoint(0.0, i * 0.001)
        } }
        start(points)
        for (q in listOf(GeoPoint(0.0, 0.12), GeoPoint(Double.NaN, 0.0), GeoPoint(91.0, 0.0))) {
            checkGlobal(points, q, 0.0)
        }
        engine.stop()
        assertNull(engine.approachAfter(0.0, 0.0, 0.0))
        assertNull(engine.snapToRoute(0.0, 0.0))
    }

    @Test fun firstGpsMatchKeepsEarlyPassAndRenderWindow() {
        val outbound = List(129) { GeoPoint(0.0, it * 0.001) }
        start(outbound + outbound.asReversed())
        val first = engine.update(0.0, 0.032)
        assertEquals(0.032, first.snappedLng, 1e-12)
        assertTrue(engine.progressM < engine.routeArcLengthMeters() / 2)
        // The render query must not jump to a distant, globally closer segment.
        val snap = engine.snapToRoute(0.0, 0.12)!!
        assertTrue(snap.lng < 0.06)
        assertTrue(snap.offsetM > 1000.0)
        start(outbound)
        assertEquals(0.12, engine.snapToRoute(0.0, 0.12)!!.lng, 1e-12)
    }
}
