package com.overdrive.glasskit.card

import com.overdrive.app.overlay.glass.GlassUnits

// lv2-units: the cards' temperatures in the host's unit (GlassEnv.fahrenheit). The states stay °C.

/** Tenths of °C as shown: "21.5" in °C, the whole "71" in °F; a dash when unknown. */
internal fun CardTxt.tempDeci(deciC: Int, fahrenheit: Boolean): CardTxt = when {
    deciC == NONE -> add('–')
    fahrenheit -> int(GlassUnits.degrees(deciC / 10f, true))
    else -> fixed(deciC / 10f, 1)
}

/**
 * climate-parity: a climate setpoint in tenths of °C as the car's own dial shows it ([ClimateDial]): the whole figure,
 * or LO or HI; a dash when unknown.
 */
internal fun CardTxt.setpointDeci(deciC: Int, fahrenheit: Boolean): CardTxt {
    if (deciC == NONE) return add('–')
    val c = deciC / 10f
    val n = com.overdrive.glasskit.car.ClimateDial.notch(c, fahrenheit)
    return when (n) {
        com.overdrive.glasskit.car.ClimateDial.lo(fahrenheit) -> add(com.overdrive.glasskit.car.ClimateDial.LO)
        com.overdrive.glasskit.car.ClimateDial.hi(fahrenheit) -> add(com.overdrive.glasskit.car.ClimateDial.HI)
        else -> int(n)
    }
}

/** climate-parity: whether [setpointDeci] is a figure (a degree sign goes after it), not LO, HI or the dash. */
internal fun setpointNumeric(deciC: Int, fahrenheit: Boolean): Boolean =
    deciC != NONE && com.overdrive.glasskit.car.ClimateDial.numeric(deciC / 10f, fahrenheit)

/** Whole degrees as shown, from tenths of °C ([NONE] stays [NONE]). */
internal fun degreesOfDeci(deciC: Int, fahrenheit: Boolean): Int =
    if (deciC == NONE) NONE else GlassUnits.degrees(deciC / 10f, fahrenheit)

/** Whole degrees as shown, from whole °C ([NONE] stays [NONE]). */
internal fun degreesOf(c: Int, fahrenheit: Boolean): Int = if (c == NONE) NONE else GlassUnits.degrees(c.toFloat(), fahrenheit)
