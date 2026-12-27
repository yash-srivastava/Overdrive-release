package com.overdrive.app.overlay.glass

import androidx.annotation.StringRes
import com.overdrive.glasskit.R

/**
 * The trip widget's efficiency boundaries (#1605): ratios of the car's usual Wh/km when the daemon
 * knows it, else the fixed scale. The word, the meter's bands and its colour share them, and so does
 * the home's Trip card (#2749).
 */
object GlassEffBands {
    const val EFFICIENT = 0.85f
    const val NORMAL = 1.10f
    const val HEAVY = 1.35f
    const val METER_END = 1.8f
    private val FIXED = floatArrayOf(130f, 170f, 220f, 300f)

    /** Efficient, normal and heavy upper bounds, then the meter's end, in Wh/km. */
    fun bounds(usualWhPerKm: Int?): FloatArray {
        val u = usualWhPerKm?.takeIf { it > 0 }?.toFloat() ?: return FIXED.copyOf()
        return floatArrayOf(u * EFFICIENT, u * NORMAL, u * HEAVY, u * METER_END)
    }

    /** 0 efficient, 1 normal, 2 heavy, 3 very heavy. */
    fun band(wh: Float, bounds: FloatArray): Int = when {
        wh <= bounds[0] -> 0
        wh <= bounds[1] -> 1
        wh <= bounds[2] -> 2
        else -> 3
    }

    /** The word for a [band]. */
    @StringRes
    fun word(band: Int): Int = when (band) {
        0 -> R.string.glass_eff_efficient
        1 -> R.string.glass_eff_normal
        2 -> R.string.glass_eff_heavy
        else -> R.string.glass_eff_very_heavy
    }

    /** The colour ramp's stops: flat inside a band, a short blend across each boundary. */
    fun rampStops(bounds: FloatArray): FloatArray =
        floatArrayOf(0f, bounds[0] - 3f, bounds[0] + 3f, bounds[1] - 3f, bounds[1] + 3f, bounds[2] - 3f, bounds[2] + 3f)
}
