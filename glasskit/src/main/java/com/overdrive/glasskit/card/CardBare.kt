package com.overdrive.glasskit.card

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A card with no glass behind it ([CardStyle.glass] off): its content straight on the wallpaper, legible without a
 * plate, as a lock screen's clock is.
 *
 * - **Tone.** The ink is light or dark by what is under the card: the mean luminance of the frost there ([lightInk]);
 *   without a frost, the look's own (light ink at night). [tokens] gives the face opaque inks of that tone.
 * - **Halo.** [CardHalo] draws a soft halo of the other tone around everything the face draws, at [edgeAlpha] right at
 *   each glyph's edge and fading over a few px, with a faint wide glow beyond ([glowAlpha]).
 * - **Contrast.** The inks keep at least [MIN_CONTRAST]:1 against the worst a photo can put behind them: white (behind
 *   light ink) or black (behind dark ink) seen through the halo at its edge ([worstBehind]). [legible] moves a colour
 *   (the accent, a warning) as little as that takes.
 *
 * Pure: colour maths on packed ARGB and the halo's blur on plain arrays, so it is unit tested.
 */
object CardBare {
    /** WCAG AA for body text. */
    const val MIN_CONTRAST = 4.5f

    /**
     * The frost's mean luminance under a card above which its ink turns dark (a bright sky, snow, a white wall): a
     * little above where dark and light ink contrast alike (0.18), as a lock screen keeps light ink over mid tones.
     */
    const val DARK_INK_ABOVE = 0.30f

    /** The halo's alpha at a glyph's edge: black behind light ink, white behind dark ink. */
    const val EDGE_DARK = 0.70f
    const val EDGE_LIGHT = 0.80f

    /** The wide glow's alpha where it is strongest. */
    const val GLOW_DARK = 0.30f
    const val GLOW_LIGHT = 0.34f

    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BLACK = 0xFF000000.toInt()

    // the inks of each tone; dark's are Glass Day's, light's are white and two opaque greys
    private const val LIGHT_INK = WHITE
    private const val LIGHT_INK2 = 0xFFE3EAE7.toInt()
    private const val LIGHT_INK3 = 0xFFC8D1CD.toInt()
    private const val DARK_INK = 0xFF0B1A15.toInt()
    private const val DARK_INK2 = 0xFF2E3D38.toInt()
    private const val DARK_INK3 = 0xFF43514C.toInt()

    /** Light ink over [meanLuminance] (0..1; NaN when nothing under the card is known: [t]'s own tone). */
    fun lightInk(meanLuminance: Float, t: GlassCardTokens): Boolean =
        if (meanLuminance.isNaN()) !t.light else meanLuminance <= DARK_INK_ABOVE

    /** The halo behind [light] ink: black, or white behind dark ink. */
    fun haloColor(light: Boolean): Int = if (light) BLACK else WHITE

    fun edgeAlpha(light: Boolean): Float = if (light) EDGE_DARK else EDGE_LIGHT

    fun glowAlpha(light: Boolean): Float = if (light) GLOW_DARK else GLOW_LIGHT

    /** The worst a photo can put behind [light] ink: white (or black) through the halo at a glyph's edge. */
    fun worstBehind(light: Boolean): Int =
        CardColor.over(CardColor.alpha(haloColor(light), edgeAlpha(light)), if (light) WHITE else BLACK)

    /** WCAG 2's contrast ratio of two opaque colours, 1 to 21. */
    fun contrast(a: Int, b: Int): Float {
        val la = CardColor.luminance(a)
        val lb = CardColor.luminance(b)
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }

    /**
     * [c], opaque, as it keeps [MIN_CONTRAST] (with a little to spare) against [worstBehind]: itself when it already
     * does, else mixed toward white (light ink) or black (dark ink) only as far as that takes.
     */
    fun legible(c: Int, light: Boolean): Int {
        val opaque = c or 0xFF000000.toInt()
        val behind = worstBehind(light)
        val want = MIN_CONTRAST + 0.1f
        if (contrast(opaque, behind) >= want) return opaque
        val toward = if (light) WHITE else BLACK
        var lo = 0f
        var hi = 1f
        repeat(16) {
            val mid = (lo + hi) / 2f
            if (contrast(mix(opaque, toward, mid), behind) >= want) hi = mid else lo = mid
        }
        return mix(opaque, toward, hi)
    }

    /**
     * [t] for a card with no glass: [light] or dark inks, opaque and legible over any photo with the halo, and the
     * colours its text uses (the accent, warnings, regen, fuel) made legible too. Glows, gradients' far ends and the
     * glass itself keep [t]'s (nothing draws the glass).
     */
    fun tokens(t: GlassCardTokens, light: Boolean): GlassCardTokens {
        val ink = t.tint(if (light) LIGHT_INK else DARK_INK)
        val accent = legible(t.accent, light)
        return GlassCardTokens(
            ink = ink,
            ink2 = legible(t.tint(if (light) LIGHT_INK2 else DARK_INK2), light),
            ink3 = legible(t.tint(if (light) LIGHT_INK3 else DARK_INK3), light),
            ink4 = CardColor.alpha(ink, if (light) .30f else .22f),
            accent = accent, glow = t.glow, good = legible(t.good, light), warn = legible(t.warn, light),
            warnGlow = t.warnGlow, danger = legible(t.danger, light), dangerGlow = legible(t.dangerGlow, light),
            regen = legible(t.regen, light), fuel = legible(t.fuel, light),
            glassTop = t.glassTop, glassBot = t.glassBot, edgeHi = t.edgeHi, edgeLo = t.edgeLo, etch = t.etch,
            shadowColor = t.shadowColor, shadowFar = t.shadowFar, shadowNear = t.shadowNear,
            sheen = t.sheen, sheenStop = t.sheenStop,
            onAccent = if (light) 0xFF021A12.toInt() else WHITE,
            fillOn = t.fillOn, fillCtl = t.fillCtl, fillTog = t.fillTog,
            chipFill = CardColor.alpha(accent, if (light) .16f else .12f), chipRing = CardColor.alpha(accent, if (light) .34f else .30f),
            playTop = t.playTop, playInk = t.playInk,
            light = !light, flat = t.flat, radius = t.radius, depth = t.depth, faces = t.faces, partner = t.partner, cast = t.cast,
        )
    }

    /** [a] moved [k] (0..1) of the way to [b], channel by channel; opaque. */
    fun mix(a: Int, b: Int, k: Float): Int {
        val t = k.coerceIn(0f, 1f)
        fun ch(shift: Int): Int {
            val x = a shr shift and 0xFF
            val y = b shr shift and 0xFF
            return (x + (y - x) * t + 0.5f).toInt().coerceIn(0, 255)
        }
        return 0xFF000000.toInt() or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    // ── the halo's masks ───────────────────────────────────────────────────────────────────────

    /** The box radius whose three passes blur about as much as a gaussian of [sigma] px (at least 1). */
    fun boxRadius(sigma: Float): Int = max(1, ((sqrt(4f * sigma * sigma + 1f) - 1f) / 2f).roundToInt())

    /** Three box passes of [radius] over [a] (one alpha 0..255 per px, [w]×[h], row-major), through [tmp]: about a gaussian. */
    fun blur(a: IntArray, tmp: IntArray, w: Int, h: Int, radius: Int) {
        if (w <= 0 || h <= 0 || radius <= 0) return
        repeat(3) {
            boxH(a, tmp, w, h, radius)
            boxV(tmp, a, w, h, radius)
        }
    }

    /** The first [n] of [a] times [k], up to 255: the halo at full strength out to where the blur has fallen to 1/[k]. */
    fun spread(a: IntArray, n: Int, k: Float) {
        for (i in 0 until n) {
            val v = a[i]
            if (v != 0) a[i] = min(255, (v * k + 0.5f).toInt())
        }
    }

    private fun boxH(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            var sum = 0
            for (i in -r..r) sum += src[row + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                dst[row + x] = sum / div
                sum += src[row + (x + r + 1).coerceAtMost(w - 1)] - src[row + (x - r).coerceAtLeast(0)]
            }
        }
    }

    private fun boxV(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        for (x in 0 until w) {
            var sum = 0
            for (i in -r..r) sum += src[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = sum / div
                sum += src[(y + r + 1).coerceAtMost(h - 1) * w + x] - src[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }
}
