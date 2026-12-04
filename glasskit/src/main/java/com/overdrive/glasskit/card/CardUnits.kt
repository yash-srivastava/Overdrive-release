package com.overdrive.glasskit.card

import com.overdrive.app.overlay.glass.GlassUnits

// lv2-units: the cards' temperatures in the host's unit (GlassEnv.fahrenheit). The states stay °C.

/** Tenths of °C as shown: "21.5" in °C, the whole "71" in °F; a dash when unknown. */
internal fun CardTxt.tempDeci(deciC: Int, fahrenheit: Boolean): CardTxt = when {
    deciC == NONE -> add('–')
    fahrenheit -> int(GlassUnits.degrees(deciC / 10f, true))
    else -> fixed(deciC / 10f, 1)
}

/** Whole degrees as shown, from tenths of °C ([NONE] stays [NONE]). */
internal fun degreesOfDeci(deciC: Int, fahrenheit: Boolean): Int =
    if (deciC == NONE) NONE else GlassUnits.degrees(deciC / 10f, fahrenheit)

/** Whole degrees as shown, from whole °C ([NONE] stays [NONE]). */
internal fun degreesOf(c: Int, fahrenheit: Boolean): Int = if (c == NONE) NONE else GlassUnits.degrees(c.toFloat(), fahrenheit)
