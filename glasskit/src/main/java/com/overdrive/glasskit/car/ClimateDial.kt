package com.overdrive.glasskit.car

import kotlin.math.roundToInt

/**
 * climate-parity: BYD's own temperature dial, as its climate shows a setpoint and as the car takes one. Whole degrees
 * in the car's unit, with LO past the lowest and HI past the highest: in °C LO, 18 … 32, HI; in °F LO, 65 … 90, HI.
 * The car's register holds LO and HI as the setpoint range's own ends ([LO_C], [HI_C], [LO_F], [HI_F]: the SDK's
 * AC_TEMP_IN_CELSIUS_MIN/MAX and AC_TEMP_IN_FAHRENHEIT_MIN/MAX), and the car takes those as it takes any setpoint.
 *
 * Core carries a setpoint in °C: a Celsius dial's figure as it is, a Fahrenheit one's to the nearest half °C
 * (DaemonVehicleSource.setpointC), which comes back to its own figure here. A step or a set goes notch by notch in the
 * car's unit, so a Fahrenheit dial never moves by a Celsius degree and nothing outside LO..HI is ever asked for.
 * Pure: ClimateDialTest.
 */
object ClimateDial {
    const val LO_C = 17
    const val HI_C = 33
    const val LO_F = 64
    const val HI_F = 91

    /** What the dial shows at its ends. */
    const val LO = "LO"
    const val HI = "HI"

    /** No figure (a setpoint the car doesn't say). */
    const val NONE = Int.MIN_VALUE

    fun lo(fahrenheit: Boolean): Int = if (fahrenheit) LO_F else LO_C

    fun hi(fahrenheit: Boolean): Int = if (fahrenheit) HI_F else HI_C

    /** The dial's figure for [c] °C in the car's unit ([fahrenheit]), held to LO..HI; [NONE] for NaN. */
    fun notch(c: Float, fahrenheit: Boolean): Int {
        if (c.isNaN() || c.isInfinite()) return NONE
        val n = (if (fahrenheit) c * 9f / 5f + 32f else c).roundToInt()
        return n.coerceIn(lo(fahrenheit), hi(fahrenheit))
    }

    /** The °C core carries for the dial's figure [n] (held to LO..HI). */
    fun celsius(n: Int, fahrenheit: Boolean): Float {
        val v = n.coerceIn(lo(fahrenheit), hi(fahrenheit))
        if (!fahrenheit) return v.toFloat()
        return ((v - 32) * 10f / 9f).roundToInt() / 2f
    }

    /** [c] at the dial's nearest notch, in °C; NaN stays NaN. */
    fun snap(c: Float, fahrenheit: Boolean): Float {
        val n = notch(c, fahrenheit)
        return if (n == NONE) Float.NaN else celsius(n, fahrenheit)
    }

    fun isLo(c: Float, fahrenheit: Boolean): Boolean = notch(c, fahrenheit) == lo(fahrenheit)

    fun isHi(c: Float, fahrenheit: Boolean): Boolean = notch(c, fahrenheit) == hi(fahrenheit)

    /** The setpoint one notch from [c] ([dir] > 0 warmer, < 0 cooler), °C; NaN past an end (LO cooler, HI warmer) or for NaN. */
    fun step(c: Float, dir: Int, fahrenheit: Boolean): Float {
        val n = notch(c, fahrenheit)
        if (n == NONE || dir == 0) return Float.NaN
        val next = n + if (dir > 0) 1 else -1
        if (next < lo(fahrenheit) || next > hi(fahrenheit)) return Float.NaN
        return celsius(next, fahrenheit)
    }

    /** Whether one notch [dir] from [c] is on the dial (an arrow at LO or HI, or with no setpoint, does nothing). */
    fun canStep(c: Float, dir: Int, fahrenheit: Boolean): Boolean = !step(c, dir, fahrenheit).isNaN()

    /**
     * Where [c] sits along the dial, 0 at LO to 1 at HI (the climate panel's arc), NaN for NaN.
     */
    fun fraction(c: Float, fahrenheit: Boolean): Float {
        val n = notch(c, fahrenheit)
        if (n == NONE) return Float.NaN
        return (n - lo(fahrenheit)).toFloat() / (hi(fahrenheit) - lo(fahrenheit))
    }

    /** The setpoint at [fraction] of the dial (the arc under a finger), its nearest notch, °C. */
    fun at(fraction: Float, fahrenheit: Boolean): Float {
        val f = fraction.coerceIn(0f, 1f)
        val n = lo(fahrenheit) + (f * (hi(fahrenheit) - lo(fahrenheit))).roundToInt()
        return celsius(n, fahrenheit)
    }

    /** "LO", "HI" or the whole figure ("22"); "–" with no setpoint. Allocates: for labels and descriptions. */
    fun label(c: Float, fahrenheit: Boolean): String {
        val n = notch(c, fahrenheit)
        return when (n) {
            NONE -> "–"
            lo(fahrenheit) -> LO
            hi(fahrenheit) -> HI
            else -> n.toString()
        }
    }

    /** Whether the figure for [c] is a number (so a degree sign goes after it): not LO, HI or no setpoint. */
    fun numeric(c: Float, fahrenheit: Boolean): Boolean {
        val n = notch(c, fahrenheit)
        return n != NONE && n != lo(fahrenheit) && n != hi(fahrenheit)
    }
}
