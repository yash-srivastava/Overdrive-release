package com.overdrive.app.overlay.glass

import android.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Colour tokens for the glass widgets. Text colours come from the app theme; the glow colours are
 * saturated versions used only for light-emitting parts (liquid, sign glow, flow), because the
 * pale night text reds look weak as light.
 *
 * [NIGHT] and [DAY] are the reference looks. A host with a theme of its own (the launcher's look, accent and glass,
 * [GlassThemeSpec]) gets one through [of]: its accent made to read on this glass ([GlassThemeTone]), Glass Day's
 * tokens for Glass Day, Clear's flat cards for Clear, and its transparency as the glass's alpha ([fill]) above a floor
 * that keeps the ink reading over anything behind it. Everything else stays the reference look's. Immutable; the same
 * theme asked again is the same instance, so a view keeps what it built for it.
 */
class GlassTheme private constructor(val night: Boolean, val spec: GlassThemeSpec? = null) {
    // the host's theme, worked out once (null for the reference looks)
    private val themed: Themed? = spec?.let { Themed(night, it) }

    val accent = themed?.accent ?: if (night) N_ACCENT else D_ACCENT
    val good = if (night) 0xFF5BD382.toInt() else 0xFF1F7A3F.toInt()
    val warn = if (night) 0xFFFFB870.toInt() else 0xFFA6601C.toInt()
    val danger = if (night) 0xFFFFB4AB.toInt() else 0xFFBA1A1A.toInt()
    val glowAccent = themed?.glow ?: if (night) N_GLOW else D_GLOW
    val glowGood = if (night) 0xFF3BE07A.toInt() else 0xFF1FA650.toInt()
    val glowWarn = if (night) 0xFFFFA23A.toInt() else 0xFFE08A12.toInt()
    val glowDanger = if (night) 0xFFFF5A4F.toInt() else 0xFFE5342B.toInt()
    val fuel = if (night) 0xFFF6C343.toInt() else 0xFFCF9410.toInt()
    val regen = if (night) 0xFF58B9FF.toInt() else 0xFF1C6FD6.toInt()
    val regenText = if (night) 0xFF8CCBFF.toInt() else 0xFF1759B3.toInt()
    val text = themed?.text ?: if (night) N_TEXT else D_TEXT
    val text2 = themed?.text2 ?: if (night) N_TEXT2 else D_TEXT2
    val text3 = themed?.text3 ?: if (night) 0x66E7F2ED else 0x6B0B1A15
    val ink = themed?.ink ?: if (night) Color.WHITE else 0xFF0B281E.toInt()
    val shadow = themed?.shadow ?: if (night) Color.BLACK else 0xFF12291F.toInt()
    val shadowA = themed?.shadowA ?: if (night) 0.55f else 0.26f
    val etch = themed?.etch ?: if (night) 0x38FFFFFF else 0x3D0B281E

    // glass shell
    val glassTop = themed?.glassTop ?: if (night) N_TOP else D_TOP
    val glassBot = themed?.glassBot ?: if (night) N_BOT else D_BOT
    val edgeDark = if (night) Color.BLACK else D_EDGE
    val litA = themed?.litA ?: if (night) 0.30f else 1f
    val thickA = themed?.thickA ?: if (night) N_THICK else D_THICK
    val outlineHi = themed?.outlineHi ?: if (night) 0.42f else 0.95f
    val outlineLo = if (night) 0.60f else 0.20f
    val fog = if (night) 0xFFB2C2BC.toInt() else Color.WHITE
    val fogA = if (night) 0.32f else 0.55f
    val fogPlate = if (night) 0xFF08100D.toInt() else Color.WHITE
    val sheenA = themed?.sheenA ?: if (night) 0.24f else 0.9f

    /** Clear's flat cards: one flat fill under a hairline edge ([outline]), no gradient, highlights or sheen. */
    val flat = themed?.flat ?: false
    /** How strong the glass's white highlights (its lit top) are: 1 in the reference looks, less as the glass clears. */
    val hiA = themed?.hiA ?: 1f
    /** A flat card's edge along its outline, top to bottom: four ARGB stops; null for glass. */
    val outline: IntArray? = themed?.outline
    /** The host's glass blur in px, for the widgets' windows where the head unit blurs behind them; 0 for none. */
    val blur = themed?.blur ?: 0

    /**
     * The glass body's alpha for the host's tint ([GlassEnv.tint]): the tint itself in the reference looks; with a host's
     * theme, its transparency (today's at [GlassThemeSpec.TRANSPARENCY]) above the floor that keeps the ink reading over
     * any backdrop ([legibleFloor]), and Clear's own for its flat cards.
     */
    fun fill(tint: Float): Float = themed?.fill(tint) ?: tint

    /** The least glass alpha at which the ink reads over the worst backdrop; 0 for the reference looks (no floor). */
    val legibleFloor: Float get() = themed?.floor ?: 0f

    /** The colours accent text and glyphs sit on in this look, for [GlassThemeTone.legible] (and its tests). */
    internal val surfaces: IntArray get() = themed?.surfaces ?: surfacesOf(night, flat = false)

    override fun toString() = if (spec == null) (if (night) "GlassTheme.NIGHT" else "GlassTheme.DAY")
    else "GlassTheme(${if (night) "night" else "day"}, $spec)"

    /** A host's theme worked out for [night]: pure colour maths, done once per theme. */
    private class Themed(night: Boolean, spec: GlassThemeSpec) {
        val flat = spec.look == GlassThemeSpec.Look.CLEAR
        private val lens = !flat && spec.style == GlassThemeSpec.Style.LENS
        private val t = spec.transparency / 100f
        // how far past today's transparency: the glass flattens to its legible end and its highlights fade as it clears
        private val clearing = ((t - 0.5f) / 0.5f).coerceIn(0f, 1f)
        private val flatten = if (lens) max(clearing, LENS_FLAT) else clearing
        // how far toward the floor the alpha goes (Lens starts clearer)
        private val thinning = if (lens) max(clearing, LENS_CLEAR) else clearing

        val glassTop: Int
        val glassBot: Int
        val text: Int
        val text2: Int
        val text3: Int
        val ink: Int
        val shadow: Int
        val shadowA: Float
        val etch: Int
        val litA: Float
        val thickA: Float
        val outlineHi: Float
        val sheenA: Float
        val hiA: Float
        val outline: IntArray?
        val blur: Int
        val surfaces: IntArray
        val accent: Int
        val glow: Int
        val floor: Float
        private val clearAlpha: Float

        init {
            if (flat) {
                val fill = if (night) C_NIGHT_FILL else Color.WHITE
                glassTop = fill; glassBot = fill
                text = if (night) C_NIGHT_INK else C_INK
                text2 = GlassThemeTone.alpha(text, if (night) 0.70f else 0.62f)
                text3 = GlassThemeTone.alpha(text, if (night) 0.56f else 0.40f)
                ink = text
                shadow = Color.BLACK
                shadowA = if (night) 0.50f else 0.20f
                etch = GlassThemeTone.alpha(if (night) Color.WHITE else Color.BLACK, 0.05f)
                litA = 0f; thickA = 0f; sheenA = 0f; hiA = 0f
                outlineHi = if (night) 0.42f else 0.95f
                outline = if (night) intArrayOf(GlassThemeTone.alpha(Color.WHITE, 0.10f), GlassThemeTone.alpha(Color.WHITE, 0.06f),
                    GlassThemeTone.alpha(Color.WHITE, 0.06f), GlassThemeTone.alpha(Color.BLACK, 0.34f))
                else intArrayOf(GlassThemeTone.alpha(Color.BLACK, 0.10f), GlassThemeTone.alpha(Color.BLACK, 0.08f),
                    GlassThemeTone.alpha(Color.BLACK, 0.08f), GlassThemeTone.alpha(Color.BLACK, 0.14f))
                blur = 0
                clearAlpha = if (night) C_NIGHT_A else C_DAY_A
                floor = clearAlpha
            } else {
                glassTop = if (night) GlassThemeTone.mix(N_TOP, N_BOT, flatten) else D_TOP
                glassBot = if (night) N_BOT else GlassThemeTone.mix(D_BOT, D_TOP, flatten)
                text = if (night) N_TEXT else D_TEXT
                text2 = if (night) N_TEXT2 else D_TEXT2
                text3 = if (night) 0x66E7F2ED else 0x6B0B1A15
                ink = if (night) Color.WHITE else 0xFF0B281E.toInt()
                shadow = if (night) Color.BLACK else 0xFF12291F.toInt()
                shadowA = if (night) 0.55f else 0.26f
                etch = if (night) 0x38FFFFFF else 0x3D0B281E
                litA = if (lens) (if (night) 0.55f else 1f) else if (night) 0.30f else 1f
                thickA = if (night) N_THICK else D_THICK
                outlineHi = if (lens) (if (night) 0.62f else 1f) else if (night) 0.42f else 0.95f
                sheenA = if (night) 0.24f else 0.9f
                hiA = if (lens) 0.5f * (1f - flatten) else 1f - clearing
                outline = null
                blur = spec.blur
                clearAlpha = 0f
                // at worst white behind the light night ink, black behind the dark day ink: the least glass that reads
                floor = if (night) GlassThemeTone.floor(glassTop, Color.WHITE, GlassThemeTone.alpha(Color.WHITE, HI_A * hiA), text, text2)
                else GlassThemeTone.floor(glassBot, Color.BLACK, GlassThemeTone.alpha(D_EDGE, thickA * 0.45f), text, text2)
            }
            surfaces = surfacesOf(night, flat)
            val ref = reference(night, flat)
            accent = GlassThemeTone.legible(spec.accent, surfaces, GlassThemeTone.TEXT, light = night)
            // the reference accent keeps its own glow (made to read where it must); another gets one of its own
            val glowSeed = if (spec.accent == ref[0]) ref[1] else GlassThemeTone.glowOf(spec.accent, night)
            glow = GlassThemeTone.legible(glowSeed, surfaces, GlassThemeTone.GLYPH, light = night)
        }

        fun fill(tint: Float): Float {
            if (flat) return clearAlpha
            // the solid half of the slider: today's tint at its middle, nearly solid at 0
            val base = if (t >= 0.5f || tint >= SOLID) tint else SOLID + (tint - SOLID) * (t / 0.5f)
            // the clear half: toward the floor, never below it (nor more solid than the tint, should that be below it)
            val least = min(base, floor)
            return base - (base - least) * thinning
        }
    }

    companion object {
        val NIGHT = GlassTheme(true)
        val DAY = GlassTheme(false)
        fun of(night: Boolean) = if (night) NIGHT else DAY

        /**
         * The look for [night] in a host's theme [spec]: the reference [NIGHT] or [DAY] when there is none (exactly
         * today's), else the host's look, made once per theme and kept while it is in use. Glass Day is day whatever
         * [night] says, as the launcher shows it.
         */
        fun of(night: Boolean, spec: GlassThemeSpec?): GlassTheme {
            if (spec == null) return of(night)
            val n = night && spec.look != GlassThemeSpec.Look.GLASS_DAY
            synchronized(made) {
                for (t in made) if (t.night == n && t.spec == spec) return t
                val t = GlassTheme(n, spec)
                if (made.size >= MADE_MAX) made.removeAt(0)
                made.add(t)
                return t
            }
        }

        // the last few hosts' themes: Auto's day and night, Pace's bands, a look switched back and forth
        private val made = ArrayList<GlassTheme>(MADE_MAX)
        private const val MADE_MAX = 8

        /** A look's own accent when a host names none: its reference tone (Clear's by day). */
        fun referenceAccent(look: GlassThemeSpec.Look): Int = when (look) {
            GlassThemeSpec.Look.GLASS -> N_ACCENT
            GlassThemeSpec.Look.GLASS_DAY -> D_ACCENT
            GlassThemeSpec.Look.CLEAR -> C_ACCENT
        }

        // the reference looks' colours a host's theme starts from
        private const val N_ACCENT = 0xFF5DDBB6.toInt()
        private const val N_GLOW = 0xFF2FF0BD.toInt()
        private const val D_ACCENT = 0xFF007A62.toInt()
        private const val D_GLOW = 0xFF00A884.toInt()
        private const val N_TEXT = 0xFFE7F2ED.toInt()
        private const val N_TEXT2 = 0xA8E7F2ED.toInt()
        private const val D_TEXT = 0xFF0B1A15.toInt()
        private const val D_TEXT2 = 0xA80B1A15.toInt()
        private const val N_TOP = 0xFF24302B.toInt()
        private const val N_BOT = 0xFF010A07.toInt()
        private const val D_TOP = Color.WHITE
        private const val D_BOT = 0xFFE9F0EB.toInt()
        private const val D_EDGE = 0xFF183026.toInt()
        private const val N_THICK = 0.34f
        private const val D_THICK = 0.10f
        /** The glass's lit top: white at this alpha where it is strongest (GlassWidgetView's highlight). */
        private const val HI_A = 0.075f
        // Clear's: its accent and glow by day and at night, its inks, its card fill and its card alpha
        private const val C_ACCENT = 0xFF1F9D63.toInt()
        private const val C_GLOW = 0xFF22B573.toInt()
        private const val C_NIGHT_ACCENT = 0xFF36B87B.toInt()
        private const val C_NIGHT_GLOW = 0xFF4CCB8F.toInt()
        private const val C_INK = 0xFF15191C.toInt()
        private const val C_NIGHT_INK = 0xFFE9ECEE.toInt()
        private const val C_NIGHT_FILL = 0xFF1D2226.toInt()
        // a touch more solid than the launcher's own cards, which sit on Clear's flat ground, not over any app
        private const val C_DAY_A = 0.96f
        private const val C_NIGHT_A = 0.96f
        /** How solid the glass gets at transparency 0. */
        private const val SOLID = 0.96f
        /** Lens: how flat its tint is, and how far toward the floor its alpha is, at today's transparency. */
        private const val LENS_FLAT = 0.6f
        private const val LENS_CLEAR = 0.35f

        private fun reference(night: Boolean, flat: Boolean): IntArray = when {
            flat && night -> intArrayOf(C_NIGHT_ACCENT, C_NIGHT_GLOW)
            flat -> intArrayOf(C_ACCENT, C_GLOW)
            night -> intArrayOf(N_ACCENT, N_GLOW)
            else -> intArrayOf(D_ACCENT, D_GLOW)
        }

        /**
         * What accent text and glyphs sit on: the glass's colours as they are at their most solid (clearer glass over the
         * look's own ground only reads better), with its lit top at night; Clear's card over white and over black.
         */
        private fun surfacesOf(night: Boolean, flat: Boolean): IntArray = when {
            flat && night -> intArrayOf(GlassThemeTone.surface(C_NIGHT_FILL, C_NIGHT_A, Color.WHITE, 0),
                GlassThemeTone.surface(C_NIGHT_FILL, C_NIGHT_A, Color.BLACK, 0))
            flat -> intArrayOf(GlassThemeTone.surface(Color.WHITE, C_DAY_A, Color.WHITE, 0), GlassThemeTone.surface(Color.WHITE, C_DAY_A, Color.BLACK, 0))
            night -> intArrayOf(GlassThemeTone.over(GlassThemeTone.alpha(Color.WHITE, HI_A), N_TOP), N_TOP, N_BOT)
            else -> intArrayOf(D_TOP, D_BOT)
        }
    }
}

/** Colour maths shared by the widgets. All inputs and outputs are ARGB ints. */
object GlassColor {
    fun alpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255f).roundToInt() shl 24)

    /** [c] fully transparent. Gradients fade to this, never to 0: Android interpolates unpremultiplied, so 0 greys the fade. */
    fun clear(c: Int): Int = c and 0x00FFFFFF

    fun mix(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        return Color.argb(
            (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * k).roundToInt(),
            (Color.red(a) + (Color.red(b) - Color.red(a)) * k).roundToInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * k).roundToInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).roundToInt(),
        )
    }

    fun lighten(c: Int, t: Float) = mix(c, alpha(Color.WHITE, Color.alpha(c) / 255f), t)
    fun darken(c: Int, t: Float) = mix(c, alpha(Color.BLACK, Color.alpha(c) / 255f), t)

    private val hslA = FloatArray(3)
    private val hslB = FloatArray(3)

    /** Hue-path blend: amber to mint passes through vivid lime, never muddy olive. */
    fun mixHue(a: Int, b: Int, t: Float): Int {
        toHsl(a, hslA); toHsl(b, hslB)
        var dh = hslB[0] - hslA[0]
        if (dh > 180f) dh -= 360f
        if (dh < -180f) dh += 360f
        val k = t.coerceIn(0f, 1f)
        return fromHsl((hslA[0] + dh * k + 360f) % 360f, hslA[1] + (hslB[1] - hslA[1]) * k, hslA[2] + (hslB[2] - hslA[2]) * k)
    }

    /** Piecewise hue ramp over (x, colour) stops sorted by x. */
    fun rampHue(xs: FloatArray, cs: IntArray, x: Float): Int {
        if (x <= xs[0]) return cs[0]
        for (i in 1 until xs.size) {
            if (x <= xs[i]) return mixHue(cs[i - 1], cs[i], (x - xs[i - 1]) / max(1e-6f, xs[i] - xs[i - 1]))
        }
        return cs[cs.size - 1]
    }

    fun hue(c: Int): Float { toHsl(c, hslA); return hslA[0] }

    private fun toHsl(c: Int, out: FloatArray) {
        val r = Color.red(c) / 255f; val g = Color.green(c) / 255f; val b = Color.blue(c) / 255f
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val l = (mx + mn) / 2f
        if (mx == mn) { out[0] = 0f; out[1] = 0f; out[2] = l; return }
        val d = mx - mn
        val s = if (l > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
        val h = when (mx) {
            r -> (g - b) / d + (if (g < b) 6f else 0f)
            g -> (b - r) / d + 2f
            else -> (r - g) / d + 4f
        }
        out[0] = h * 60f; out[1] = s; out[2] = l
    }

    private fun fromHsl(h: Float, s: Float, l: Float): Int {
        val a = s * min(l, 1f - l)
        fun f(n: Float): Float { val k = (n + h / 30f) % 12f; return l - a * max(-1f, min(k - 3f, min(9f - k, 1f))) }
        return Color.rgb((f(0f) * 255f).roundToInt(), (f(8f) * 255f).roundToInt(), (f(4f) * 255f).roundToInt())
    }
}
