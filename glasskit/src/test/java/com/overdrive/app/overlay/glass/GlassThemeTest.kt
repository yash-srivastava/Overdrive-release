package com.overdrive.app.overlay.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The widgets' theme with and without a host's: no theme is exactly the reference looks; a host's accent reads on every
 * look's glass, by day and at night; its transparency never thins the glass below what keeps the ink reading over a
 * white or a black backdrop; Glass Day is day and Clear is flat.
 */
class GlassThemeTest {
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    /** Every token of the reference looks, as they were before host themes: a theme without a host's must not move one. */
    @Test
    fun noHostThemeIsTodaysLooksExactly() {
        assertSame(GlassTheme.NIGHT, GlassTheme.of(true, null))
        assertSame(GlassTheme.DAY, GlassTheme.of(false, null))
        assertSame(GlassTheme.NIGHT, GlassTheme.of(true))
        for (night in listOf(true, false)) {
            val t = GlassTheme.of(night, null)
            fun c(n: Long, d: Long) = (if (night) n else d).toInt()
            fun f(n: Float, d: Float) = if (night) n else d
            assertEquals(night, t.night)
            assertNull(t.spec)
            assertEquals(c(0xFF5DDBB6, 0xFF007A62), t.accent)
            assertEquals(c(0xFF5BD382, 0xFF1F7A3F), t.good)
            assertEquals(c(0xFFFFB870, 0xFFA6601C), t.warn)
            assertEquals(c(0xFFFFB4AB, 0xFFBA1A1A), t.danger)
            assertEquals(c(0xFF2FF0BD, 0xFF00A884), t.glowAccent)
            assertEquals(c(0xFF3BE07A, 0xFF1FA650), t.glowGood)
            assertEquals(c(0xFFFFA23A, 0xFFE08A12), t.glowWarn)
            assertEquals(c(0xFFFF5A4F, 0xFFE5342B), t.glowDanger)
            assertEquals(c(0xFFF6C343, 0xFFCF9410), t.fuel)
            assertEquals(c(0xFF58B9FF, 0xFF1C6FD6), t.regen)
            assertEquals(c(0xFF8CCBFF, 0xFF1759B3), t.regenText)
            assertEquals(c(0xFFE7F2ED, 0xFF0B1A15), t.text)
            assertEquals(c(0xA8E7F2ED, 0xA80B1A15), t.text2)
            assertEquals(c(0x66E7F2ED, 0x6B0B1A15), t.text3)
            assertEquals(c(0xFFFFFFFF, 0xFF0B281E), t.ink)
            assertEquals(c(0xFF000000, 0xFF12291F), t.shadow)
            assertEquals(f(0.55f, 0.26f), t.shadowA, 0f)
            assertEquals(c(0x38FFFFFF, 0x3D0B281E), t.etch)
            assertEquals(c(0xFF24302B, 0xFFFFFFFF), t.glassTop)
            assertEquals(c(0xFF010A07, 0xFFE9F0EB), t.glassBot)
            assertEquals(c(0xFF000000, 0xFF183026), t.edgeDark)
            assertEquals(f(0.30f, 1f), t.litA, 0f)
            assertEquals(f(0.34f, 0.10f), t.thickA, 0f)
            assertEquals(f(0.42f, 0.95f), t.outlineHi, 0f)
            assertEquals(f(0.60f, 0.20f), t.outlineLo, 0f)
            assertEquals(c(0xFFB2C2BC, 0xFFFFFFFF), t.fog)
            assertEquals(f(0.32f, 0.55f), t.fogA, 0f)
            assertEquals(c(0xFF08100D, 0xFFFFFFFF), t.fogPlate)
            assertEquals(f(0.24f, 0.9f), t.sheenA, 0f)
            // the parts a host's theme adds keep the glass as it was drawn
            assertFalse(t.flat)
            assertEquals(1f, t.hiA, 0f)
            assertNull(t.outline)
            assertEquals(0, t.blur)
            for (tint in listOf(0.7f, 0.82f, 0.95f)) assertEquals(tint, t.fill(tint), 0f)
        }
    }

    @Test
    fun theSameHostThemeIsTheSameInstance() {
        val a = GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFFFF8A6B))
        val b = GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFFFF8A6B))
        assertSame(a, b)
        // another accent is another theme
        assertFalse(a === GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFF58B9FF)))
    }

    @Test
    fun glassDayIsDayEvenAtNight() {
        val t = GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS_DAY, 0xFF007A62))
        assertFalse(t.night)
        assertEquals(GlassTheme.DAY.text, t.text)
        assertEquals(GlassTheme.DAY.glassTop, t.glassTop)
        assertEquals(GlassTheme.DAY.glassBot, t.glassBot)
        assertFalse(t.flat)
    }

    @Test
    fun clearIsFlatCardsInClearsInk() {
        for (night in listOf(true, false)) {
            val t = GlassTheme.of(night, spec(GlassThemeSpec.Look.CLEAR, 0xFF1F9D63, transparency = 100, blur = 26))
            assertTrue(t.flat)
            assertEquals(night, t.night)
            assertEquals(t.glassTop, t.glassBot)
            assertEquals(0f, t.hiA, 0f)
            assertEquals(0f, t.litA, 0f)
            assertEquals(0f, t.thickA, 0f)
            assertEquals(0f, t.sheenA, 0f)
            assertEquals(4, t.outline!!.size)
            // Clear has no frost, and its cards keep their own fill whatever the transparency
            assertEquals(0, t.blur)
            assertEquals(t.fill(0.82f), GlassTheme.of(night, spec(GlassThemeSpec.Look.CLEAR, 0xFF1F9D63, transparency = 0)).fill(0.7f), 0f)
            assertEquals(if (night) 0xFFE9ECEE.toInt() else 0xFF15191C.toInt(), t.text)
            // its ink reads on its card over anything behind it
            for (s in t.surfaces) assertTrue(GlassThemeTone.contrast(t.text, s) >= 7f)
        }
    }

    /** Accents an owner may get: the launcher's swatch tones per look, toned colours (ambient, paint, wallpaper), Pace's bands. */
    private val accents = listOf(
        // Glass at night: mint, sky, amber, coral, violet, silver
        0xFF5DDBB6, 0xFF58B9FF, 0xFFF6C343, 0xFFFF8A6B, 0xFFC58CFF, 0xFFEFEFEF,
        // Glass Day
        0xFF007A62, 0xFF1667C9, 0xFF8C6200, 0xFFB8432A, 0xFF7438CF, 0xFF383838,
        // Clear and Clear at night
        0xFF1F9D63, 0xFF2F6FE0, 0xFFA87400, 0xFFCC4B2C, 0xFF7743D3, 0xFF2A3136, 0xFF36B87B, 0xFF6FA3FF, 0xFFE0AA3A,
        0xFFFF8E6E, 0xFFB08CFF, 0xFFCDD4D8,
        // anything else: pure primaries, a pale yellow, a cyan, white, black, grey, brown, Pace-like green, amber and red
        0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFFFFFF00, 0xFFFFF7A0, 0xFF00FFFF, 0xFFFFFFFF, 0xFF000000, 0xFF808080,
        0xFF8B4513, 0xFF3DDC84, 0xFFFFB000, 0xFFFF3B30,
    ).map { it.toInt() }

    private val looks = listOf(
        GlassThemeSpec.Look.GLASS to true, GlassThemeSpec.Look.GLASS_DAY to false,
        GlassThemeSpec.Look.CLEAR to false, GlassThemeSpec.Look.CLEAR to true,
        // a "glass" look by day (no launcher sends it, but it reads too)
        GlassThemeSpec.Look.GLASS to false,
    )

    @Test
    fun accentTextAndGlyphsReadOnEveryLooksGlass() {
        for ((look, night) in looks) for (style in GlassThemeSpec.Style.entries) for (a in accents) {
            val t = GlassTheme.of(night, GlassThemeSpec(look, a, style))
            val what = "$look night=$night $style accent=${hex(a)}"
            for (s in t.surfaces) {
                assertTrue("$what text ${hex(t.accent)} on ${hex(s)}", GlassThemeTone.contrast(t.accent, s) >= GlassThemeTone.TEXT)
                assertTrue("$what glyph ${hex(t.glowAccent)} on ${hex(s)}", GlassThemeTone.contrast(t.glowAccent, s) >= GlassThemeTone.GLYPH)
            }
            assertEquals("$what opaque", 0xFF, t.accent ushr 24)
            assertEquals("$what opaque glow", 0xFF, t.glowAccent ushr 24)
        }
    }

    @Test
    fun anAccentThatReadsStaysTheLaunchersOwn() {
        // the launcher's tone arrives unchanged wherever it reads already; one that doesn't moves only as far as it must
        for ((look, night) in looks) for (a in accents) {
            val t = GlassTheme.of(night, GlassThemeSpec(look, a))
            if (GlassThemeTone.least(a, t.surfaces) >= GlassThemeTone.TEXT + GlassThemeTone.SPARE) {
                assertEquals("$look night=$night", hex(a), hex(t.accent))
            }
        }
        // the launcher's Glass tones at night read as they are, violet's but for a touch of lift
        for (a in listOf(0xFF5DDBB6, 0xFF58B9FF, 0xFFF6C343, 0xFFFF8A6B, 0xFFEFEFEF)) {
            assertEquals(hex(a.toInt()), hex(GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, a)).accent))
        }
        // Mint keeps today's accent by day and at night, and today's glow at night
        assertEquals(GlassTheme.NIGHT.accent, GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFF5DDBB6)).accent)
        assertEquals(GlassTheme.DAY.accent, GlassTheme.of(false, spec(GlassThemeSpec.Look.GLASS_DAY, 0xFF007A62)).accent)
        assertEquals(GlassTheme.NIGHT.glowAccent, GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFF5DDBB6)).glowAccent)
        // a deep blue at night comes out a lighter blue, still blue
        val blue = GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFF0000FF)).accent
        assertTrue((blue and 0xFF) > (blue shr 16 and 0xFF) && (blue and 0xFF) > (blue shr 8 and 0xFF))
        // a pale yellow by day comes out a deeper yellow, still warm
        val yellow = GlassTheme.of(false, spec(GlassThemeSpec.Look.GLASS_DAY, 0xFFFFF7A0)).accent
        assertTrue((yellow shr 16 and 0xFF) > (yellow and 0xFF))
    }

    /** The colour the ink sits on through the glass at its alpha, over [behind]: as GlassWidgetView lays it. */
    private fun through(t: GlassTheme, a: Float, behind: Int): Int = if (t.night) {
        GlassThemeTone.over(GlassThemeTone.alpha(white, 0.075f * t.hiA), GlassThemeTone.over(GlassThemeTone.alpha(t.glassTop, a), behind))
    } else {
        GlassThemeTone.over(GlassThemeTone.alpha(t.edgeDark, t.thickA * 0.45f), GlassThemeTone.over(GlassThemeTone.alpha(t.glassBot, a), behind))
    }

    @Test
    fun theClearestGlassKeepsTheInkReadingOverWhiteAndOverBlack() {
        for ((look, night) in listOf(GlassThemeSpec.Look.GLASS to true, GlassThemeSpec.Look.GLASS_DAY to false)) {
            for (style in GlassThemeSpec.Style.entries) {
                val t = GlassTheme.of(night, GlassThemeSpec(look, GlassTheme.referenceAccent(look), style, transparency = 100))
                val a = t.fill(0.82f)
                assertEquals("$look $style: the clearest glass is the floor", t.legibleFloor, a, 1e-4f)
                assertTrue("$look $style floor $a", a in 0.50f..0.66f)
                for (behind in listOf(white, black)) {
                    val under = through(t, a, behind)
                    val what = "$look $style over ${hex(behind)} at $a"
                    assertTrue("$what ink ${GlassThemeTone.contrast(t.text, under)}", GlassThemeTone.contrast(t.text, under) >= GlassThemeTone.TEXT)
                    val ink2 = GlassThemeTone.over(t.text2, under)
                    assertTrue("$what ink2 ${GlassThemeTone.contrast(ink2, under)}", GlassThemeTone.contrast(ink2, under) >= GlassThemeTone.TEXT2)
                }
            }
        }
    }

    @Test
    fun transparencyMovesTheGlassFromSolidToItsFloorAndNeverBelow() {
        for ((look, night) in listOf(GlassThemeSpec.Look.GLASS to true, GlassThemeSpec.Look.GLASS_DAY to false)) {
            for (style in GlassThemeSpec.Style.entries) for (tint in listOf(0.7f, 0.82f, 0.95f)) {
                var last = 2f
                for (tr in 0..100 step 5) {
                    val t = GlassTheme.of(night, GlassThemeSpec(look, GlassTheme.referenceAccent(look), style, transparency = tr))
                    val a = t.fill(tint)
                    val what = "$look $style tint $tint transparency $tr: $a"
                    assertTrue("$what clears as it goes", a <= last + 1e-4f)
                    last = a
                    // never below the floor, unless the owner's own tint already is
                    assertTrue("$what floor ${t.legibleFloor}", a >= minOf(tint, t.legibleFloor) - 1e-4f)
                    // whatever the launcher thinned, the ink reads over the worst backdrop
                    if (a < tint - 1e-4f) {
                        val worst = through(t, a, if (night) white else black)
                        assertTrue("$what ink", GlassThemeTone.contrast(t.text, worst) >= GlassThemeTone.TEXT)
                    }
                }
            }
        }
        // today's transparency with Frosted glass is the owner's tint exactly; 0 is nearly solid
        val today = GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFF5DDBB6))
        assertEquals(0.82f, today.fill(0.82f), 0f)
        assertEquals(0.96f, GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFF5DDBB6, transparency = 0)).fill(0.82f), 1e-4f)
        // and today's glass colours, highlights and edges
        assertEquals(GlassTheme.NIGHT.glassTop, today.glassTop)
        assertEquals(1f, today.hiA, 0f)
    }

    @Test
    fun specsParseAndAbsentMeansNone() {
        assertNull(GlassThemeSpec.of(null, 0xFF5DDBB6.toInt(), "lens", 50, 26))
        assertNull(GlassThemeSpec.of("aurora", 0xFF5DDBB6.toInt(), "lens", 50, 26))
        val s = GlassThemeSpec.of("glass_day", 0x337438CF, "lens", 140, 99)
        assertNotNull(s)
        s!!
        assertEquals(GlassThemeSpec.Look.GLASS_DAY, s.look)
        assertEquals(0xFF7438CF.toInt(), s.accent) // opaque
        assertEquals(GlassThemeSpec.Style.LENS, s.style)
        assertEquals(100, s.transparency)
        assertEquals(GlassThemeSpec.BLUR_MAX, s.blur)
        // a missing accent is the look's own, a missing style Frosted, a missing transparency today's, no blur
        val bare = GlassThemeSpec.of("clear", null, null, null, null)!!
        assertEquals(GlassTheme.referenceAccent(GlassThemeSpec.Look.CLEAR), bare.accent)
        assertEquals(GlassThemeSpec.Style.FROSTED, bare.style)
        assertEquals(GlassThemeSpec.TRANSPARENCY, bare.transparency)
        assertEquals(0, bare.blur)
        assertEquals(GlassThemeSpec.Style.FROSTED, GlassThemeSpec.of("glass", null, "prism", null, null)!!.style)
        // value equality
        assertEquals(GlassThemeSpec.of("glass", 1, "lens", 10, 2), GlassThemeSpec.of("glass", 1, "lens", 10, 2))
    }

    @Test
    fun theBlurIsTheGlassFamilysOnly() {
        assertEquals(26, GlassTheme.of(true, spec(GlassThemeSpec.Look.GLASS, 0xFF5DDBB6, blur = 26)).blur)
        assertEquals(12, GlassTheme.of(false, spec(GlassThemeSpec.Look.GLASS_DAY, 0xFF007A62, blur = 12)).blur)
        assertEquals(0, GlassTheme.of(false, spec(GlassThemeSpec.Look.CLEAR, 0xFF1F9D63, blur = 26)).blur)
    }

    private fun spec(look: GlassThemeSpec.Look, accent: Long, transparency: Int = 50, blur: Int = 0) =
        GlassThemeSpec(look, accent.toInt(), GlassThemeSpec.Style.FROSTED, transparency, blur)

    private fun hex(c: Int) = "#" + Integer.toHexString(c).uppercase()
}
