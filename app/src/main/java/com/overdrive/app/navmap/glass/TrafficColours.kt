package com.overdrive.app.navmap.glass

import com.overdrive.app.overlay.glass.GlassTheme
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The congestion colours of one map, stepped out of the route's way (owner, 2026-12-21: the route always takes the
 * launcher's accent; slow and jam move instead, keeping their meaning). Slow comes from the warm ramp (orange as today,
 * then amber, then yellow; red only when the accent sits on all three), jam from the red ramp (red as today, then dark
 * red, maroon and wine), always further down the ramp than slow, so jam stays the darker, more severe of the two.
 *
 * Distances are OKLab's ([distance]). Against the route ([apart]) lightness counts only where the traffic colour is the
 * darker one: the route ribbon's own core is its accent lit lighter, so a lighter shade of the accent reads as the
 * route (Amber by day, a deep gold, against orange), while a darker one stands apart (Coral against dark red). Slow and
 * jam each stand [APART] from the route and from each other, the first pair in that order that does; an accent no pair
 * clears (none the launcher sends) gets the pair that stands furthest apart. Pure, so it is unit tested.
 */
class TrafficColours private constructor(val night: Boolean, val slow: Step, val jam: Step) {

    /** Slow's light-emitting colour: its ribbon's body and glow. */
    val slowGlow: Int get() = slow.glow(night)
    /** Slow's text colour, which reads on the map's glass; its ribbon's core at night and its rim by day. */
    val slowTone: Int get() = slow.tone(night)
    val jamGlow: Int get() = jam.glow(night)
    val jamTone: Int get() = jam.tone(night)

    override fun toString() = "TrafficColours(${if (night) "night" else "day"}, slow $slow, jam $jam)"

    /**
     * One step of the ramps, mildest first: its glow and its tone by night and by day. Orange and red are the reference
     * looks' warn and danger, today's slow and jam; the others are tuned to read on the map's glass as text (tone) and on
     * its basemap as a ribbon (glow).
     */
    enum class Step(private val nightGlow: Int, private val nightTone: Int, private val dayGlow: Int, private val dayTone: Int) {
        YELLOW(0xFFF5F03C.toInt(), 0xFFF8F29A.toInt(), 0xFFD8C600.toInt(), 0xFF6B6200.toInt()),
        AMBER(0xFFFFC233.toInt(), 0xFFFFD98A.toInt(), 0xFFF0A800.toInt(), 0xFF865A00.toInt()),
        ORANGE(GlassTheme.NIGHT.glowWarn, GlassTheme.NIGHT.warn, GlassTheme.DAY.glowWarn, GlassTheme.DAY.warn),
        RED(GlassTheme.NIGHT.glowDanger, GlassTheme.NIGHT.danger, GlassTheme.DAY.glowDanger, GlassTheme.DAY.danger),
        DARK_RED(0xFFD42A3A.toInt(), 0xFFFFA3A6.toInt(), 0xFFB01A26.toInt(), 0xFF931722.toInt()),
        MAROON(0xFFA81E3C.toInt(), 0xFFF5A8BC.toInt(), 0xFF7E1430.toInt(), 0xFF7A1129.toInt()),
        WINE(0xFF7E1A36.toInt(), 0xFFE9A9C4.toInt(), 0xFF450715.toInt(), 0xFF450715.toInt());

        private val nightLab = OkLab.of(nightGlow)
        private val dayLab = OkLab.of(dayGlow)

        fun glow(night: Boolean) = if (night) nightGlow else dayGlow
        fun tone(night: Boolean) = if (night) nightTone else dayTone
        internal fun lab(night: Boolean) = if (night) nightLab else dayLab
    }

    companion object {
        /** How far apart slow, jam and the route stand at least (OKLab ΔE; [apart] against the route). */
        const val APART = 0.12f

        // in the order each is tried: today's first, then away from the accent
        private val SLOW = arrayOf(Step.ORANGE, Step.AMBER, Step.YELLOW, Step.RED)
        private val JAM = arrayOf(Step.RED, Step.DARK_RED, Step.MAROON, Step.WINE)

        /** The reference looks' (today's): orange and red, by [night] or by day. */
        @JvmStatic
        fun reference(night: Boolean) = TrafficColours(night, Step.ORANGE, Step.RED)

        /** Slow and jam for a route drawn in [accent] (its ribbon's body: the accent as the route shows it) by [night] or by day. */
        @JvmStatic
        fun of(accent: Int, night: Boolean): TrafficColours {
            val route = OkLab.of(accent)
            var best = reference(night)
            var bestApart = -1f
            for (s in SLOW) {
                val slowApart = apart(route, s.lab(night))
                for (j in JAM) {
                    if (j.ordinal <= s.ordinal) continue
                    val least = min(slowApart, min(apart(route, j.lab(night)), distance(s.lab(night), j.lab(night))))
                    if (least >= APART) return if (s == Step.ORANGE && j == Step.RED) reference(night) else TrafficColours(night, s, j)
                    if (least > bestApart) {
                        bestApart = least
                        best = TrafficColours(night, s, j)
                    }
                }
            }
            return best
        }

        /** OKLab ΔE between [a] and [b] (alpha ignored). */
        @JvmStatic
        fun distance(a: Int, b: Int): Float = distance(OkLab.of(a), OkLab.of(b))

        /** How far traffic colour [c] stands from the route's [route]: OKLab ΔE, its lightness counted only where [c] is the darker. */
        @JvmStatic
        fun apart(route: Int, c: Int): Float = apart(OkLab.of(route), OkLab.of(c))

        private fun distance(a: FloatArray, b: FloatArray): Float {
            val dl = a[0] - b[0]
            val da = a[1] - b[1]
            val db = a[2] - b[2]
            return sqrt(dl * dl + da * da + db * db)
        }

        private fun apart(route: FloatArray, c: FloatArray): Float {
            val deeper = max(0f, route[0] - c[0])
            val da = route[1] - c[1]
            val db = route[2] - c[2]
            return sqrt(deeper * deeper + da * da + db * db)
        }
    }
}

/** sRGB to OKLab (Björn Ottosson's), on packed ARGB: lightness 0 (black) to 1 (white), then a and b. */
internal object OkLab {
    fun of(c: Int): FloatArray {
        val r = linear(c shr 16 and 0xFF)
        val g = linear(c shr 8 and 0xFF)
        val b = linear(c and 0xFF)
        val l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return floatArrayOf(
            (0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s).toFloat(),
            (1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s).toFloat(),
            (0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s).toFloat(),
        )
    }

    private fun linear(v: Int): Double {
        val s = v / 255.0
        return if (s <= 0.04045) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
    }
}
