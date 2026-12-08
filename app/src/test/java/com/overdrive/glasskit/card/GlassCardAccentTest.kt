package com.overdrive.glasskit.card

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The cards' accent partner and neutral cast: the reference looks keep the mock's mint (the green partner, the mint
 * neutrals), a host's other accent brings its own partner, and a cast moves the cards' own neutrals to its hue.
 */
class GlassCardAccentTest {
    private val sky = 0xFF58B9FF.toInt()
    private val skyGlow = 0xFF3FB0FF.toInt()

    private fun chroma(c: Int): Int {
        val r = c shr 16 and 0xFF
        val g = c shr 8 and 0xFF
        val b = c and 0xFF
        return max(r, max(g, b)) - min(r, min(g, b))
    }

    private fun hue(c: Int): Float {
        val r = (c shr 16 and 0xFF) / 255f
        val g = (c shr 8 and 0xFF) / 255f
        val b = (c and 0xFF) / 255f
        val mx = max(r, max(g, b))
        val d = mx - min(r, min(g, b))
        if (d <= 0f) return 0f
        return when (mx) {
            r -> ((g - b) / d).mod(6f)
            g -> (b - r) / d + 2f
            else -> (r - g) / d + 4f
        } * 60f
    }

    private fun hueGap(a: Float, b: Float): Float = abs(a - b).let { min(it, 360f - it) }

    /** [t] with a [cast], as a host passes it. */
    private fun cast(t: GlassCardTokens, cast: Int) = GlassCardTokens(
        ink = t.ink, ink2 = t.ink2, ink3 = t.ink3, ink4 = t.ink4, accent = t.accent, glow = t.glow, good = t.good,
        warn = t.warn, warnGlow = t.warnGlow, danger = t.danger, dangerGlow = t.dangerGlow, regen = t.regen, fuel = t.fuel,
        glassTop = t.glassTop, glassBot = t.glassBot, edgeHi = t.edgeHi, edgeLo = t.edgeLo, etch = t.etch,
        shadowColor = t.shadowColor, shadowFar = t.shadowFar, shadowNear = t.shadowNear, sheen = t.sheen, sheenStop = t.sheenStop,
        onAccent = t.onAccent, fillOn = t.fillOn, fillCtl = t.fillCtl, fillTog = t.fillTog, chipFill = t.chipFill,
        chipRing = t.chipRing, playTop = t.playTop, playInk = t.playInk, light = t.light, flat = t.flat, cast = cast,
    )

    @Test
    fun theReferenceLooksPairTheirGlowWithGreenAsTheMockDoes() {
        for (t in listOf(GlassCardTokens.NIGHT, GlassCardTokens.DAY, GlassCardTokens.CLEAR)) {
            assertEquals(t.good, t.partner)
            assertEquals(0, t.cast)
            // no cast: the cards draw their own neutrals as they always have
            for (c in intArrayOf(0xFFB2C2BC.toInt(), 0xFF08100D.toInt(), 0xFF142320.toInt(), 0xFF050B09.toInt(), 0xFFE7F2ED.toInt())) {
                assertEquals(c, t.tint(c))
            }
            assertEquals(t.partner, t.withFaces(null).partner)
            assertEquals(t.partner, t.withGlass(20f, .5f).partner)
            // the same accent again keeps the green
            assertEquals(t.good, t.withAccent(t.accent, t.glow).partner)
        }
        assertEquals(0xFF5BD382.toInt(), GlassCardTokens.NIGHT.partner)
        // the reference values, built without Android (plain bit maths)
        assertEquals(0x94283630.toInt(), GlassCardTokens.NIGHT.glassTop)
        assertEquals(0xFF12291F.toInt(), GlassCardTokens.DAY.shadowColor)
    }

    @Test
    fun anotherAccentBringsItsOwnPartnerInItsOwnHue() {
        val n = GlassCardTokens.NIGHT
        val t = n.withAccent(sky, skyGlow)
        assertNotEquals(n.good, t.partner)
        assertTrue(hueGap(hue(t.partner), hue(skyGlow)) < 3f)
        // as much deeper than the glow as the mock's green is than the mock's glow
        val mint = CardColor.luminance(n.good) / CardColor.luminance(n.glow)
        assertEquals(mint, CardColor.luminance(t.partner) / CardColor.luminance(skyGlow), .02f)
        assertEquals(t.partner, t.withFaces(null).partner)
        assertEquals(t.partner, t.withGlass(22f, 1f).partner)
        // the neutrals keep their cast: withAccent changes the accent only
        assertEquals(n.cast, t.cast)
        assertEquals(n.ink, t.ink)
    }

    @Test
    fun aCastMovesTheCardsOwnNeutralsToItsHueKeepingTheirLuminance() {
        val t = cast(GlassCardTokens.NIGHT, sky)
        for (c in intArrayOf(0xFFB2C2BC.toInt(), 0xFF08100D.toInt(), 0xFF142320.toInt(), 0xFF050B09.toInt(), 0xFFE7F2ED.toInt(), 0x9E142320.toInt())) {
            val out = t.tint(c)
            assertEquals("alpha of #%08X".format(c), c ushr 24, out ushr 24)
            assertEquals("luminance of #%08X".format(c), CardColor.luminance(c), CardColor.luminance(out), .004f)
            if (chroma(out) >= 6) assertTrue("hue of #%08X → #%08X".format(c, out), hueGap(hue(out), hue(sky)) < 10f)
        }
        // a grey cast: no hue at all
        val grey = cast(GlassCardTokens.NIGHT, 0xFF808080.toInt())
        for (c in intArrayOf(0xFFB2C2BC.toInt(), 0xFF08100D.toInt(), 0xFF142320.toInt())) assertEquals(0, chroma(grey.tint(c)))
        // a grey stays as it is under any cast
        assertEquals(0xFF333333.toInt(), t.tint(0xFF333333.toInt()))
        assertEquals(0x80FFFFFF.toInt(), t.tint(0x80FFFFFF.toInt()))
    }

    @Test
    fun deeperKeepsTheHueAndReachesTheLuminanceAsked() {
        for (c in intArrayOf(skyGlow, 0xFFFF7452.toInt(), 0xFFB676FF.toInt(), 0xFFFFCF4D.toInt(), 0xFF2FF0BD.toInt())) {
            for (k in floatArrayOf(.49f, .76f, .9f)) {
                val d = CardColor.deeper(c, k)
                assertEquals(CardColor.luminance(c) * k, CardColor.luminance(d), .006f)
                assertTrue(hueGap(hue(d), hue(c)) < 3f)
                assertEquals(0xFF, d ushr 24)
            }
        }
        assertEquals(0, chroma(CardColor.deeper(0xFFFFFFFF.toInt(), .76f)))
        assertEquals(1f, CardColor.luminance(0xFFFFFFFF.toInt()), 1e-4f)
        assertEquals(0f, CardColor.luminance(0xFF000000.toInt()), 1e-6f)
    }
}
