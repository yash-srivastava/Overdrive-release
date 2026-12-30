package com.overdrive.glasskit.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * climate-parity: "in car default there are no decimals on the temperature … goes up to 32 then HI and minimum is 18
 * then LO; we should match the exact same behavior". The dial's figures, its ends, its steps both ways, the car's °F,
 * and the °C core carries coming back to the car's own figure.
 */
class ClimateDialTest {
    private fun eq(expected: Float, actual: Float) = assertEquals(expected, actual, 0f)

    /** DaemonVehicleSource.setpointC: a raw Fahrenheit setpoint as core carries it, °C to the nearest half. */
    private fun coreC(rawF: Int): Float = Math.round((rawF - 32) * 5.0 / 9.0 * 2f) / 2f

    @Test
    fun celsiusRunsLoThenEighteenToThirtyTwoThenHi() {
        assertEquals("LO", ClimateDial.label(17f, false))
        for (t in 18..32) assertEquals(t.toString(), ClimateDial.label(t.toFloat(), false))
        assertEquals("HI", ClimateDial.label(33f, false))
        assertEquals("–", ClimateDial.label(Float.NaN, false))
        // a figure is whole: never "22.0"
        assertEquals("22", ClimateDial.label(22f, false))
        assertTrue(ClimateDial.numeric(22f, false))
        assertFalse(ClimateDial.numeric(17f, false))
        assertFalse(ClimateDial.numeric(33f, false))
        assertFalse(ClimateDial.numeric(Float.NaN, false))
    }

    @Test
    fun stepsWalkTheDialAndStopAtItsEnds() {
        // 18 ‹ → LO; 32 › → HI; LO › → 18; HI ‹ → 32
        eq(17f, ClimateDial.step(18f, -1, false))
        eq(33f, ClimateDial.step(32f, 1, false))
        eq(18f, ClimateDial.step(17f, 1, false))
        eq(32f, ClimateDial.step(33f, -1, false))
        // past LO and HI nothing is asked for
        assertTrue(ClimateDial.step(17f, -1, false).isNaN())
        assertTrue(ClimateDial.step(33f, 1, false).isNaN())
        assertFalse(ClimateDial.canStep(17f, -1, false))
        assertFalse(ClimateDial.canStep(33f, 1, false))
        assertTrue(ClimateDial.canStep(17f, 1, false))
        assertFalse(ClimateDial.canStep(Float.NaN, 1, false))
        // the whole dial, one notch at a time, every step whole and in range
        var t = 17f
        var n = 0
        while (true) {
            val next = ClimateDial.step(t, 1, false)
            if (next.isNaN()) break
            eq(t + 1f, next)
            t = next
            n++
        }
        assertEquals(16, n)
        eq(33f, t)
    }

    @Test
    fun fahrenheitRunsLoThenSixtyFiveToNinetyThenHi() {
        assertEquals("LO", ClimateDial.label(coreC(64), true))
        for (f in 65..90) assertEquals(f.toString(), ClimateDial.label(coreC(f), true))
        assertEquals("HI", ClimateDial.label(coreC(91), true))
        // every figure core can carry comes back to itself, and a step lands on its neighbour
        for (f in 64..91) {
            assertEquals(f, ClimateDial.notch(coreC(f), true))
            eq(coreC(f), ClimateDial.celsius(f, true))
            if (f < 91) eq(coreC(f + 1), ClimateDial.step(coreC(f), 1, true))
            if (f > 64) eq(coreC(f - 1), ClimateDial.step(coreC(f), -1, true))
        }
        assertTrue(ClimateDial.step(coreC(64), -1, true).isNaN())
        assertTrue(ClimateDial.step(coreC(91), 1, true).isNaN())
    }

    @Test
    fun whatIsSentReachesTheCarAsItsOwnFigure() {
        // core writes a °C setpoint to a Fahrenheit dial as Math.round(c × 9/5 + 32) (BydDataCollector.setAcTemperature)
        for (f in 64..91) {
            val c = ClimateDial.celsius(f, true)
            assertEquals(f, Math.round(c * 9.0 / 5.0 + 32.0).toInt())
            // and inside core's own check of the °C it takes (17..33)
            assertTrue(c in 17f..33f)
        }
        for (t in 17..33) eq(t.toFloat(), ClimateDial.celsius(t, false))
    }

    @Test
    fun aFigureOffTheDialIsHeldToItsEnds() {
        assertEquals(17, ClimateDial.notch(15f, false))
        assertEquals(33, ClimateDial.notch(40f, false))
        assertEquals(ClimateDial.NONE, ClimateDial.notch(Float.NaN, false))
        eq(22f, ClimateDial.snap(21.6f, false))
        eq(22f, ClimateDial.snap(22.4f, false))
        assertTrue(ClimateDial.snap(Float.NaN, false).isNaN())
        eq(coreC(72), ClimateDial.snap(22.3f, true))
    }

    @Test
    fun theArcRunsFromLoToHi() {
        eq(0f, ClimateDial.fraction(17f, false))
        eq(1f, ClimateDial.fraction(33f, false))
        eq(.5f, ClimateDial.fraction(25f, false))
        eq(17f, ClimateDial.at(0f, false))
        eq(33f, ClimateDial.at(1f, false))
        eq(25f, ClimateDial.at(.5f, false))
        eq(17f, ClimateDial.at(-1f, false))
        for (f in 64..91) {
            val c = ClimateDial.celsius(f, true)
            eq(c, ClimateDial.at(ClimateDial.fraction(c, true), true))
        }
        // every notch of the arc is reachable
        val seen = HashSet<Int>()
        for (i in 0..1000) seen.add(ClimateDial.notch(ClimateDial.at(i / 1000f, false), false))
        assertEquals((17..33).toSet(), seen)
        assertEquals(5, (ClimateDial.fraction(22f, false) * 16).roundToInt())
    }
}
