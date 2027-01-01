package com.overdrive.glasskit.card

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A card with no glass behind it: its inks keep 4.5:1 against the worst a photo can put behind them through the halo,
 * whatever the look and the accent; its tone follows what is under it; and the halo is at full strength at a thin
 * glyph's edge.
 */
class CardBareTest {
    private val looks = listOf(GlassCardTokens.NIGHT, GlassCardTokens.DAY)

    /** The reference accents and colours an owner may pick (a car's paint, a custom one), lights and darks. */
    private val accents = listOf(
        0xFF5DDBB6, 0xFF007A62, 0xFF58B9FF, 0xFFFFB870, 0xFFFF8A7A, 0xFFB79CFF, 0xFFC9D1D6, // the reference looks' and swatch-like
        0xFFFF0000, 0xFF0000FF, 0xFFFFFF00, 0xFF00FF00, 0xFF6A0DAD, 0xFF808080, 0xFF000000, 0xFFFFFFFF, 0xFF8B4513,
    ).map { it.toInt() }

    @Test
    fun everyTextInkKeepsTheFloorOverAnyPhoto() {
        for (base in looks) for (a in accents) for (light in listOf(true, false)) {
            val t = CardBare.tokens(base.withAccent(a, a), light)
            val behind = CardBare.worstBehind(light)
            val inks = mapOf("ink" to t.ink, "ink2" to t.ink2, "ink3" to t.ink3, "accent" to t.accent, "warn" to t.warn,
                "danger" to t.danger, "dangerGlow" to t.dangerGlow, "regen" to t.regen, "fuel" to t.fuel, "good" to t.good)
            for ((name, c) in inks) {
                val k = CardBare.contrast(c, behind)
                assertTrue("light=$light accent=${Integer.toHexString(a)} $name=${Integer.toHexString(c)}: $k", k >= CardBare.MIN_CONTRAST)
                assertEquals("$name is opaque", 0xFF, c ushr 24)
            }
            assertEquals(!light, t.light) // dark ink is the light looks' variant for the parts that pick one
        }
    }

    @Test
    fun theWorstBehindIsWhiteOrBlackThroughTheHalosEdge() {
        // white through 70 % black, black through 80 % white
        assertEquals(0xFF4C4C4C.toInt(), CardBare.worstBehind(true))
        assertEquals(0xFFCCCCCC.toInt(), CardBare.worstBehind(false))
        assertTrue(CardBare.contrast(0xFFFFFFFF.toInt(), CardBare.worstBehind(true)) > 7f)
        assertTrue(CardBare.contrast(0xFF0B1A15.toInt(), CardBare.worstBehind(false)) > 10f)
    }

    @Test
    fun aLegibleColourStaysAsItIs() {
        val mint = 0xFF5DDBB6.toInt() // the night accent is already light enough
        assertEquals(mint, CardBare.legible(mint, light = true))
        val deep = 0xFF0B1A15.toInt()
        assertEquals(deep, CardBare.legible(deep, light = false))
        // one that isn't moves toward white (light ink) or black, only as far as it must
        val blue = 0xFF0000FF.toInt()
        val lifted = CardBare.legible(blue, light = true)
        assertTrue(CardBare.contrast(lifted, CardBare.worstBehind(true)) in CardBare.MIN_CONTRAST..CardBare.MIN_CONTRAST + 0.6f)
        assertTrue((lifted and 0xFF) == 0xFF) // still blue's channel at its top
    }

    @Test
    fun theToneFollowsWhatIsUnderTheCard() {
        val night = GlassCardTokens.NIGHT
        val day = GlassCardTokens.DAY
        assertTrue(CardBare.lightInk(0.05f, day)) // a dark photo by day: light ink
        assertFalse(CardBare.lightInk(0.8f, night)) // snow at night: dark ink
        assertTrue(CardBare.lightInk(CardBare.DARK_INK_ABOVE, night))
        assertFalse(CardBare.lightInk(CardBare.DARK_INK_ABOVE + 0.01f, night))
        // nothing known under it: the look's own tone
        assertTrue(CardBare.lightInk(Float.NaN, night))
        assertFalse(CardBare.lightInk(Float.NaN, day))
        assertEquals(0xFF000000.toInt(), CardBare.haloColor(true))
        assertEquals(0xFFFFFFFF.toInt(), CardBare.haloColor(false))
    }

    @Test
    fun theSoftShadowIsWiderThanTheRimButNeverStronger() {
        // CardHalo's tight mask: the stronger of a rim (radius 1, spread 4) and a soft shadow (radius 3, spread 1.6)
        val w = 61
        val a = IntArray(w)
        val b = IntArray(w)
        for (x in 20 until 41) { a[x] = 255; b[x] = 255 } // a wide stroke, one row
        CardBare.blur(a, IntArray(w), w, 1, 1); CardBare.spread(a, w, 4f)
        CardBare.blur(b, IntArray(w), w, 1, 3); CardBare.spread(b, w, 1.6f)
        assertEquals(255, a[19]) // the rim is full just outside the edge
        assertTrue(b[19] < 255) // the soft shadow is not, so the edge is the rim's
        assertTrue(b[14] > a[14]) // and further out the soft one carries on where the rim has gone
        assertEquals(0, a[14])
    }

    @Test
    fun theHaloIsFullAtAThinStrokesEdge() {
        // a one-pixel stroke (a small label's at the tight mask's size), blurred and spread as CardHalo does
        val w = 41
        val h = 21
        val a = IntArray(w * h)
        val tmp = IntArray(w * h)
        for (y in 0 until h) a[y * w + 20] = 255
        val r = CardBare.boxRadius(2.2f * 0.6f) // TIGHT_SIGMA at a 0.6 mask, one design px a device px
        assertEquals(1, r)
        CardBare.blur(a, tmp, w, h, r)
        CardBare.spread(a, w * h, 5f)
        val mid = 10 * w
        assertEquals(255, a[mid + 20])
        assertEquals(255, a[mid + 19]) // right at its edges
        assertEquals(255, a[mid + 21])
        assertTrue(a[mid + 23] in 1..254) // then it fades
        assertEquals(0, a[mid + 5]) // and is gone a few px away
    }

    @Test
    fun theBlurKeepsItsArea() {
        val w = 32
        val h = 32
        val a = IntArray(w * h)
        for (y in 12 until 20) for (x in 12 until 20) a[y * w + x] = 255
        val before = a.sum()
        CardBare.blur(a, IntArray(w * h), w, h, 2)
        // the box passes floor each average: a little is lost, never gained
        val after = a.sum()
        assertTrue("$before → $after", after <= before && after > before * 0.9)
        assertEquals(1, CardBare.boxRadius(0.1f))
        assertEquals(2, CardBare.boxRadius(2.4f))
    }

    @Test
    fun theDefaultStyleIsTheCardsFirstLook() {
        val d = CardStyle.DEFAULT
        assertTrue(d.glass)
        assertEquals(CardStyle.Weight.REGULAR, d.weight)
        assertEquals(CardStyle.Align.LEFT, d.align)
        assertTrue(d.date && d.amPm)
        assertFalse(d.accent)
        assertEquals(CardStyle(), d)
        assertFalse(d == d.copy(glass = false))
    }

    @Test
    fun onlySparseKindsDropTheirGlass() {
        val bare = CardCatalog.KINDS.filter { CardStyle.Option.GLASS in it.styles }.map { it.id }.toSet()
        assertEquals(setOf("battery", "power", "clock", "speed"), bare)
        val clockStyles = setOf(CardStyle.Option.GLASS, CardStyle.Option.WEIGHT, CardStyle.Option.ALIGN,
            CardStyle.Option.DATE, CardStyle.Option.AM_PM, CardStyle.Option.COLOUR)
        assertEquals(clockStyles, CardCatalog.kind("clock")!!.styles)
        assertTrue(CardCatalog.APP.styles.isEmpty())
        assertTrue(CardCatalog.kind("climate")!!.styles.isEmpty())
    }
}
