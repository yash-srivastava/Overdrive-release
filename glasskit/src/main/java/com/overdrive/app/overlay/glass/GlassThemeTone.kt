package com.overdrive.app.overlay.glass

import com.overdrive.glasskit.card.CardColor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Colour maths for a host's theme ([GlassTheme.of] with a [GlassThemeSpec]), on packed ARGB so it is unit tested:
 *
 * - **Accent.** A host's accent made to read on the widgets' glass ([legible]): text at [TEXT] (WCAG AA), glyphs at
 *   [GLYPH], on every colour the glass shows ([GlassTheme.surfaces]). Its hue and saturation stay; its lightness moves,
 *   lighter on dark glass and deeper on light glass, only as far as that takes, as the launcher's accent tones do on its
 *   own grounds. [glowOf] gives the accent's glow, the colour of its light (a liquid, a flow, a lit key).
 * - **Floor.** Over another app the glass may have anything behind it; at worst white behind the night look's light ink
 *   and black behind the day look's dark ink. [floor] is the least glass over that which keeps the ink at [TEXT] and the
 *   secondary ink at [TEXT2].
 */
internal object GlassThemeTone {
    /** WCAG AA for small text. */
    const val TEXT = 4.5f
    /** WCAG's 3:1 for graphics: icons, strokes, a glyph's lit parts. */
    const val GLYPH = 3f
    /** Secondary text over the worst a backdrop can be. */
    const val TEXT2 = 3f
    /** Asked over each floor, for 8-bit rounding (as the launcher's accent tones ask). */
    const val SPARE = 0.05f

    private const val OPAQUE = 0xFF shl 24
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BLACK = 0xFF000000.toInt()

    /** WCAG 2's contrast ratio of two colours (their alpha ignored), 1 to 21. */
    fun contrast(a: Int, b: Int): Float {
        val la = CardColor.luminance(a)
        val lb = CardColor.luminance(b)
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }

    /** [top] (possibly translucent) over the opaque [bottom]: opaque. */
    fun over(top: Int, bottom: Int): Int = CardColor.over(top, bottom or OPAQUE) or OPAQUE

    fun alpha(c: Int, a: Float): Int = CardColor.alpha(c, a)

    /** The lowest contrast [c] (opaque) makes with any of [surfaces]. */
    fun least(c: Int, surfaces: IntArray): Float {
        var k = Float.MAX_VALUE
        for (s in surfaces) k = min(k, contrast(c, s))
        return k
    }

    /**
     * [seed] (opaque) as it keeps [min] on every one of [surfaces], with [SPARE]: itself when it does already; else its
     * hue and saturation at a lightness moved toward [light] (lighter) or darker only as far as that takes; and, if no
     * lightness of its hue does, mixed toward white or black.
     */
    fun legible(seed: Int, surfaces: IntArray, min: Float, light: Boolean): Int {
        val c = seed or OPAQUE
        val want = min + SPARE
        if (least(c, surfaces) >= want) return c
        val hsl = FloatArray(3)
        toHsl(c, hsl)
        var l = hsl[2]
        while (true) {
            l = if (light) l + 0.005f else l - 0.005f
            if (l < 0f || l > 1f) break
            val next = fromHsl(hsl[0], hsl[1], l)
            if (least(next, surfaces) >= want) return next
        }
        // no lightness of this hue reads (a mid tone between two grounds): as little white or black as reads
        val toward = if (light) WHITE else BLACK
        var lo = 0f
        var hi = 1f
        repeat(18) {
            val mid = (lo + hi) / 2f
            if (least(mix(c, toward, mid), surfaces) >= want) hi = mid else lo = mid
        }
        return mix(c, toward, hi)
    }

    /**
     * The glow partnering [accent]: the colour its light takes (a liquid, a flow, a lit key), as the reference looks pair
     * theirs. Its hue, more saturated; a step deeper at night (a light accent glows richer), a step lighter by day.
     */
    fun glowOf(accent: Int, night: Boolean): Int {
        val hsl = FloatArray(3)
        toHsl(accent or OPAQUE, hsl)
        if (hsl[1] < 0.08f) return accent or OPAQUE // a grey glows as itself
        val s = min(1f, hsl[1] * 1.25f + 0.05f)
        val l = if (night) max(0f, hsl[2] - 0.04f) else min(1f, hsl[2] + 0.09f)
        return fromHsl(hsl[0], s, l)
    }

    /**
     * The least alpha (0..1) of [tint] over the opaque [behind], with [veil] (ARGB, a highlight the glass lays over itself;
     * 0 for none) on top, at which [ink] keeps [TEXT] and [ink2] (ARGB, drawn at its own alpha) keeps [TEXT2], each with
     * [SPARE]: 1 when even solid glass can't.
     */
    fun floor(tint: Int, behind: Int, veil: Int, ink: Int, ink2: Int): Float {
        fun reads(a: Float): Boolean {
            val glass = surface(tint, a, behind, veil)
            return contrast(ink, glass) >= TEXT + SPARE && contrast(over(ink2, glass), glass) >= TEXT2 + SPARE
        }
        if (reads(0f)) return 0f
        if (!reads(1f)) return 1f
        var lo = 0f
        var hi = 1f
        repeat(16) {
            val mid = (lo + hi) / 2f
            if (reads(mid)) hi = mid else lo = mid
        }
        return hi
    }

    /** [tint] at [a] over the opaque [behind], with [veil] over that: the colour text on the glass sits on. */
    fun surface(tint: Int, a: Float, behind: Int, veil: Int): Int {
        val glass = over(alpha(tint, a), behind)
        return if ((veil ushr 24) == 0) glass else over(veil, glass)
    }

    /** [a] moved [k] (0..1) of the way to [b], channel by channel; opaque. */
    fun mix(a: Int, b: Int, k: Float): Int {
        val t = k.coerceIn(0f, 1f)
        fun ch(shift: Int): Int {
            val x = a shr shift and 0xFF
            val y = b shr shift and 0xFF
            return (x + (y - x) * t + 0.5f).toInt().coerceIn(0, 255)
        }
        return OPAQUE or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** [c] as hue (degrees), saturation and lightness (0..1) into [out]. */
    fun toHsl(c: Int, out: FloatArray) {
        val r = (c shr 16 and 0xFF) / 255f
        val g = (c shr 8 and 0xFF) / 255f
        val b = (c and 0xFF) / 255f
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val l = (mx + mn) / 2f
        val d = mx - mn
        var h = 0f
        var s = 0f
        if (d > 1e-6f) {
            s = d / (1f - abs(2f * l - 1f))
            h = when (mx) {
                r -> ((g - b) / d).mod(6f)
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            } * 60f
        }
        out[0] = h; out[1] = s.coerceIn(0f, 1f); out[2] = l
    }

    /** An opaque colour from hue (degrees), saturation and lightness (0..1). */
    fun fromHsl(h: Float, s: Float, l: Float): Int {
        val c = (1f - abs(2f * l - 1f)) * s
        val x = c * (1f - abs((h / 60f).mod(2f) - 1f))
        val m = l - c / 2f
        val r: Float
        val g: Float
        val b: Float
        when {
            h < 60f -> { r = c; g = x; b = 0f }
            h < 120f -> { r = x; g = c; b = 0f }
            h < 180f -> { r = 0f; g = c; b = x }
            h < 240f -> { r = 0f; g = x; b = c }
            h < 300f -> { r = x; g = 0f; b = c }
            else -> { r = c; g = 0f; b = x }
        }
        fun ch(v: Float) = ((v + m) * 255f + 0.5f).toInt().coerceIn(0, 255)
        return OPAQUE or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
    }
}
