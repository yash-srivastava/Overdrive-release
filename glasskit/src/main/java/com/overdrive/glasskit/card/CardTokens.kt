package com.overdrive.glasskit.card

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import kotlin.math.max

/**
 * The colours, glass and type a home grid's cards draw with. A host builds one from its own theme (the launcher
 * from its palette, so an accent the owner picks reaches the cards); [NIGHT], [DAY] and [CLEAR] are the reference
 * looks. Colours are packed ARGB. Immutable: a theme switch hands the host a new instance.
 *
 * @property flat Clear's flat cards: no sheen, no label dots, no glows (by day, and at night where [light] is false).
 * @property light the light looks (Glass Day and Clear by day), for the parts that pick a light or dark variant.
 * @property depth glass depth: scales the sheen and the lit edge; 1 is the reference.
 * @property partner the accent's gradient partner, the deep end of its bars and cells (the glow is the bright end):
 *   [good] in the reference looks, as the mock's mint pairs its glow with green; another accent's own hue, made deeper.
 * @property cast what the neutrals the cards draw themselves (fog, plates, a camera frame's stand-in) are cast in, by
 *   [tint]: 0 keeps the reference looks' faint mint; else a colour whose hue they take (a grey: none).
 */
class GlassCardTokens(
    val ink: Int, val ink2: Int, val ink3: Int, val ink4: Int,
    val accent: Int, val glow: Int, val good: Int, val warn: Int, val warnGlow: Int,
    val danger: Int, val dangerGlow: Int, val regen: Int, val fuel: Int,
    val glassTop: Int, val glassBot: Int,
    val edgeHi: Int, val edgeLo: Int, val etch: Int,
    val shadowColor: Int, val shadowFar: Shadow, val shadowNear: Shadow,
    val sheen: Int, val sheenStop: Float,
    val onAccent: Int,
    val fillOn: Int, val fillCtl: Int, val fillTog: Int,
    val chipFill: Int, val chipRing: Int,
    val playTop: Int, val playInk: Int,
    val light: Boolean,
    val flat: Boolean,
    val radius: Float = 26f,
    val depth: Float = 1f,
    /** Barlow 500, 600 and 700 (or the owner's typeface); null: the engine's bundled Barlow. */
    val faces: Array<Typeface>? = null,
    val partner: Int = good,
    val cast: Int = 0,
) {
    /** One `box-shadow` layer in design px: offset y, blur, spread, and the alpha of [shadowColor]. */
    class Shadow(val dy: Float, val blur: Float, val spread: Float, val alpha: Float)

    /**
     * The same look with another accent: its glow, chip and play button follow, and its gradients' partner becomes the
     * new glow made as much deeper as this look's partner is than its glow (so no green shows under another accent).
     * The neutrals keep their cast.
     */
    fun withAccent(accent: Int, glow: Int): GlassCardTokens = GlassCardTokens(
        ink, ink2, ink3, ink4, accent, glow, good, warn, warnGlow, danger, dangerGlow, regen, fuel,
        glassTop, glassBot, edgeHi, edgeLo, etch, shadowColor, shadowFar, shadowNear, sheen, sheenStop, onAccent,
        fillOn, fillCtl, fillTog, alpha(accent, if (light) .08f else .10f), alpha(accent, if (light) .20f else .22f),
        if (light) playTop else lighten(accent, .45f), playInk, light, flat, radius, depth, faces,
        if (accent == this.accent && glow == this.glow) partner
        else CardColor.deeper(glow, CardColor.luminance(partner) / max(CardColor.luminance(this.glow), 1e-4f)),
        cast,
    )

    fun withFaces(faces: Array<Typeface>?): GlassCardTokens = GlassCardTokens(
        ink, ink2, ink3, ink4, accent, glow, good, warn, warnGlow, danger, dangerGlow, regen, fuel,
        glassTop, glassBot, edgeHi, edgeLo, etch, shadowColor, shadowFar, shadowNear, sheen, sheenStop, onAccent,
        fillOn, fillCtl, fillTog, chipFill, chipRing, playTop, playInk, light, flat, radius, depth, faces, partner, cast,
    )

    fun withGlass(radius: Float, depth: Float): GlassCardTokens = GlassCardTokens(
        ink, ink2, ink3, ink4, accent, glow, good, warn, warnGlow, danger, dangerGlow, regen, fuel,
        glassTop, glassBot, edgeHi, edgeLo, etch, shadowColor, shadowFar, shadowNear, sheen, sheenStop, onAccent,
        fillOn, fillCtl, fillTog, chipFill, chipRing, playTop, playInk, light, flat, radius, depth, faces, partner, cast,
    )

    /** [c], a neutral the cards draw in the reference looks' faint mint, in this look's [cast]: itself when there is none. */
    fun tint(c: Int): Int = if (cast == 0) c else CardColor.inHueOf(c, cast)

    companion object {
        // plain bit maths, as Color.argb and Color.rgb, so the reference looks build on the JVM too (they are unit tested)
        private fun rgba(r: Int, g: Int, b: Int, a: Float) = ((a * 255f + 0.5f).toInt() shl 24) or (r shl 16) or (g shl 8) or b
        private fun alpha(c: Int, a: Float) = (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24)
        private fun lighten(c: Int, t: Float): Int {
            fun ch(shift: Int): Int = (c shr shift and 0xFF).let { it + ((255 - it) * t).toInt() }
            return 0xFF000000.toInt() or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        /** Glass, night: the reference tokens. */
        val NIGHT = GlassCardTokens(
            ink = 0xFFE7F2ED.toInt(), ink2 = rgba(231, 242, 237, .68f), ink3 = rgba(231, 242, 237, .42f), ink4 = rgba(231, 242, 237, .18f),
            accent = 0xFF5DDBB6.toInt(), glow = 0xFF2FF0BD.toInt(), good = 0xFF5BD382.toInt(), warn = 0xFFFFB870.toInt(),
            warnGlow = 0xFFFFA23A.toInt(), danger = 0xFFFFB4AB.toInt(), dangerGlow = 0xFFFF5A4F.toInt(),
            regen = 0xFF58B9FF.toInt(), fuel = 0xFFF6C343.toInt(),
            glassTop = rgba(40, 54, 48, .58f), glassBot = rgba(2, 10, 7, .74f),
            edgeHi = rgba(255, 255, 255, .17f), edgeLo = rgba(0, 0, 0, .55f), etch = rgba(255, 255, 255, .08f),
            shadowColor = Color.BLACK, shadowFar = Shadow(30f, 60f, -20f, .75f), shadowNear = Shadow(10f, 24f, -12f, .6f),
            sheen = rgba(255, 255, 255, .10f), sheenStop = .32f,
            onAccent = 0xFF021A12.toInt(),
            fillOn = rgba(255, 255, 255, .06f), fillCtl = rgba(255, 255, 255, .05f), fillTog = rgba(255, 255, 255, .045f),
            chipFill = rgba(93, 219, 182, .10f), chipRing = rgba(93, 219, 182, .22f),
            playTop = 0xFF8FF3D6.toInt(), playInk = 0xFF021A12.toInt(),
            light = false, flat = false,
        )

        /** Glass Day. */
        val DAY = GlassCardTokens(
            ink = 0xFF0B1A15.toInt(), ink2 = rgba(11, 26, 21, .66f), ink3 = rgba(11, 26, 21, .44f), ink4 = rgba(11, 26, 21, .14f),
            accent = 0xFF007A62.toInt(), glow = 0xFF00A884.toInt(), good = 0xFF1F7A3F.toInt(), warn = 0xFFA6601C.toInt(),
            warnGlow = 0xFFE08A12.toInt(), danger = 0xFFBA1A1A.toInt(), dangerGlow = 0xFFE5342B.toInt(),
            regen = 0xFF1C6FD6.toInt(), fuel = 0xFFCF9410.toInt(),
            glassTop = rgba(255, 255, 255, .80f), glassBot = rgba(236, 243, 239, .70f),
            edgeHi = Color.WHITE, edgeLo = rgba(24, 48, 38, .16f), etch = rgba(11, 40, 30, .07f),
            shadowColor = 0xFF12291F.toInt(), shadowFar = Shadow(30f, 60f, -28f, .35f), shadowNear = Shadow(10f, 22f, -14f, .25f),
            sheen = rgba(255, 255, 255, .85f), sheenStop = .40f,
            onAccent = Color.WHITE,
            fillOn = rgba(11, 40, 30, .05f), fillCtl = rgba(11, 40, 30, .05f), fillTog = rgba(11, 40, 30, .045f),
            chipFill = rgba(0, 122, 98, .08f), chipRing = rgba(0, 122, 98, .20f),
            playTop = 0xFF13A383.toInt(), playInk = Color.WHITE,
            light = true, flat = false,
        )

        /** Clear: minimal, light and flat. */
        val CLEAR = GlassCardTokens(
            ink = 0xFF15191C.toInt(), ink2 = rgba(21, 25, 28, .62f), ink3 = rgba(21, 25, 28, .40f), ink4 = rgba(21, 25, 28, .10f),
            accent = 0xFF1F9D63.toInt(), glow = 0xFF22B573.toInt(), good = 0xFF1F9D63.toInt(), warn = 0xFFC27A12.toInt(),
            warnGlow = 0xFFE8920F.toInt(), danger = 0xFFD23A2F.toInt(), dangerGlow = 0xFFE5423A.toInt(),
            regen = 0xFF2F6FE0.toInt(), fuel = 0xFFC9950C.toInt(),
            glassTop = rgba(255, 255, 255, .92f), glassBot = rgba(248, 249, 249, .88f),
            edgeHi = Color.WHITE, edgeLo = rgba(0, 0, 0, .06f), etch = rgba(0, 0, 0, .05f),
            shadowColor = Color.BLACK, shadowFar = Shadow(18f, 40f, -24f, .25f), shadowNear = Shadow(6f, 14f, -10f, .18f),
            sheen = 0, sheenStop = 0f,
            onAccent = Color.WHITE,
            fillOn = rgba(0, 0, 0, .05f), fillCtl = rgba(0, 0, 0, .05f), fillTog = rgba(0, 0, 0, .045f),
            chipFill = rgba(31, 157, 99, .10f), chipRing = rgba(31, 157, 99, .22f),
            playTop = 0xFF3CC487.toInt(), playInk = Color.WHITE,
            light = true, flat = true, radius = 22f,
        )
    }
}

/**
 * The blurred, saturated quarter-size copy of the wallpaper that frosted cards show through: [bitmap] covers a
 * [screenW]×[screenH] px window. A host bakes it once per wallpaper; the cards only sample it.
 */
class GlassBackdrop(val bitmap: Bitmap, val screenW: Int, val screenH: Int)
