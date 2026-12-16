package com.overdrive.app.surveillance.impact

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImpactDetectorRateTest {

    // Resting DiLink 5 reading with ACC off (m/s²).
    private val gx = 0.00f
    private val gy = 1.43f
    private val gz = 9.67f

    /** Feeds [seconds] of rest at [periodMs] and returns the next timestamp. */
    private fun ImpactDetector.rest(startMs: Long, periodMs: Long, seconds: Int): Long {
        var t = startMs
        val end = startMs + seconds * 1000L
        while (t < end) {
            assertTrue(onSample(gx, gy, gz, t).isNaN())
            t += periodMs
        }
        return t
    }

    @Test
    fun tenHertzFiresOnSustainedShove() {
        val d = ImpactDetector(ImpactDetector.thresholdFor("medium"), samplePeriodMs = 100f)
        var t = d.rest(0L, 100L, 5)
        val first = d.onSample(gx + 2.5f, gy, gz, t)
        t += 100L
        val second = d.onSample(gx + 2.0f, gy, gz, t)
        val fired = if (!first.isNaN()) first else second
        assertFalse(fired.isNaN())
        assertTrue(fired >= ImpactDetector.thresholdFor("medium"))
    }

    @Test
    fun tenHertzIgnoresSingleSmallSample() {
        val d = ImpactDetector(ImpactDetector.thresholdFor("medium"), samplePeriodMs = 100f)
        var t = d.rest(0L, 100L, 5)
        assertTrue(d.onSample(gx + 1.0f, gy, gz, t).isNaN())
        t += 100L
        d.rest(t, 100L, 2)
    }

    @Test
    fun tenHertzStaysQuietDuringSettle() {
        val d = ImpactDetector(ImpactDetector.thresholdFor("high"), samplePeriodMs = 100f)
        d.onSample(gx, gy, gz, 0L)
        assertTrue(d.onSample(gx + 5f, gy, gz, 100L).isNaN())
        assertTrue(d.onSample(gx + 5f, gy, gz, 200L).isNaN())
    }

    @Test
    fun fiftyHertzBehaviourUnchanged() {
        assertEquals(ImpactDetector.GRAVITY_ALPHA, ImpactDetector.gravityAlphaFor(20f), 0f)
        assertEquals(ImpactDetector.CONFIRM_SAMPLES, ImpactDetector.confirmSamplesFor(20f))
        val d = ImpactDetector(ImpactDetector.thresholdFor("medium"))
        var t = d.rest(0L, 20L, 4)
        // One sample over the threshold is still a glitch at 50 Hz.
        assertTrue(d.onSample(gx + 3f, gy, gz, t).isNaN())
        t += 20L
        assertTrue(d.onSample(gx, gy, gz, t).isNaN())
        t += 20L
        assertTrue(d.onSample(gx + 3f, gy, gz, t).isNaN())
        t += 20L
        assertFalse(d.onSample(gx + 3f, gy, gz, t).isNaN())
    }

    @Test
    fun slowRateKeepsGravityTimeConstant() {
        assertEquals(0.1f, ImpactDetector.gravityAlphaFor(100f), 1e-6f)
        assertEquals(1, ImpactDetector.confirmSamplesFor(100f))
        assertEquals(ImpactDetector.GRAVITY_ALPHA, ImpactDetector.gravityAlphaFor(0f), 0f)
        assertEquals(ImpactDetector.GRAVITY_ALPHA, ImpactDetector.gravityAlphaFor(Float.NaN), 0f)
    }

    @Test
    fun effectivePeriodFollowsSensorMinDelay() {
        assertEquals(100f, ImpactDetector.effectivePeriodMs(20_000, 100_000), 0f)
        assertEquals(20f, ImpactDetector.effectivePeriodMs(20_000, 5_000), 0f)
        assertEquals(20f, ImpactDetector.effectivePeriodMs(20_000, 0), 0f)
    }

    @Test
    fun sensorPathFallsBackToDiLink5OnlyWhenRequested() {
        assertEquals(ImpactSensorPath.INERTIAL, ImpactSensorPath.select(true, true, true))
        assertEquals(ImpactSensorPath.INERTIAL, ImpactSensorPath.select(true, false, false))
        assertEquals(ImpactSensorPath.DILINK5_SINGLE, ImpactSensorPath.select(false, true, true))
        assertNull(ImpactSensorPath.select(false, false, true))
        assertNull(ImpactSensorPath.select(false, true, false))
    }
}
