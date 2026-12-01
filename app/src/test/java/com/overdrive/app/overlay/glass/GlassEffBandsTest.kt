package com.overdrive.app.overlay.glass

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** #1605: the trip widget's efficiency word and meter, relative to the car's usual figure. */
class GlassEffBandsTest {

    @Test
    fun withoutABaselineTheFixedScaleStays() {
        assertArrayEquals(floatArrayOf(130f, 170f, 220f, 300f), GlassEffBands.bounds(null), 0f)
        assertArrayEquals(floatArrayOf(130f, 170f, 220f, 300f), GlassEffBands.bounds(0), 0f)
        val b = GlassEffBands.bounds(null)
        assertEquals(0, GlassEffBands.band(130f, b))
        assertEquals(1, GlassEffBands.band(131f, b))
        assertEquals(2, GlassEffBands.band(220f, b))
        assertEquals(3, GlassEffBands.band(221f, b))
        // the colour ramp's stops are the old fixed ones
        assertArrayEquals(floatArrayOf(0f, 127f, 133f, 167f, 173f, 217f, 223f), GlassEffBands.rampStops(b), 0f)
    }

    @Test
    fun bandsAreRatiosOfTheBaseline() {
        val b = GlassEffBands.bounds(200)
        assertArrayEquals(floatArrayOf(170f, 220f, 270f, 360f), b, 1e-3f)
        assertEquals(0, GlassEffBands.band(169f, b))
        assertEquals(1, GlassEffBands.band(200f, b))
        assertEquals(1, GlassEffBands.band(219f, b))
        assertEquals(2, GlassEffBands.band(250f, b))
        assertEquals(3, GlassEffBands.band(271f, b))
    }

    @Test
    fun aHeavyCarsUsualTripReadsNormal() {
        // a 2.2 t SUV at its usual 19.5 kWh/100 km was "heavy" on the fixed scale
        assertEquals(2, GlassEffBands.band(195f, GlassEffBands.bounds(null)))
        assertEquals(1, GlassEffBands.band(195f, GlassEffBands.bounds(195)))
    }
}
