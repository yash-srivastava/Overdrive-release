package com.overdrive.app.roadsense

import com.overdrive.app.roadsense.detect.EventDetector
import com.overdrive.app.roadsense.detect.VehicleCalibrator
import com.overdrive.app.roadsense.detect.VerticalSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadSenseSpeedFallbackTest {

    @Test
    fun nonFiniteVehicleSpeedFallsBackToGps() {
        assertEquals(36f, RoadSenseController.resolveSpeedKmh(Float.NaN, 10f), 1e-4f)
        assertEquals(36f, RoadSenseController.resolveSpeedKmh(Float.POSITIVE_INFINITY, 10f), 1e-4f)
        assertEquals(36f, RoadSenseController.resolveSpeedKmh(null, 10f), 1e-4f)
    }

    @Test
    fun finiteVehicleSpeedStillWins() {
        assertEquals(50f, RoadSenseController.resolveSpeedKmh(50f, 10f), 0f)
        assertEquals(0f, RoadSenseController.resolveSpeedKmh(0f, 10f), 0f)
    }

    @Test
    fun noUsableSpeedResolvesToZero() {
        assertEquals(0f, RoadSenseController.resolveSpeedKmh(Float.NaN, null), 0f)
        assertEquals(0f, RoadSenseController.resolveSpeedKmh(Float.NaN, Float.NaN), 0f)
        assertEquals(0f, RoadSenseController.resolveSpeedKmh(null, null), 0f)
    }

    @Test
    fun detectorTreatsNaNSpeedAsNearStopAndStillOpensAtFiniteSpeed() {
        val nan = EventDetector()
        nan.onSample(VerticalSample(tMs = 1_000L, aVert = 20f, speedMps = Float.NaN))
        assertFalse(nan.inEvent)
        assertFalse(nan.thresholdAt(Float.NaN).isFinite())  // why the guard has to catch it

        val moving = EventDetector()
        moving.onSample(VerticalSample(tMs = 1_000L, aVert = 20f, speedMps = 30f / 3.6f))
        assertTrue(moving.inEvent)
    }

    @Test
    fun calibratorDoesNotLearnFromNaNSpeed() {
        val nan = VehicleCalibrator()
        repeat(100) { nan.onSample(aVert = 0.1f, speedKmh = Float.NaN, inEvent = false) }
        assertEquals(0L, nan.snapshot().first)

        val moving = VehicleCalibrator()
        repeat(100) { moving.onSample(aVert = 0.1f, speedKmh = 30f, inEvent = false) }
        assertEquals(100L, moving.snapshot().first)
    }
}
