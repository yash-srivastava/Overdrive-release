package com.overdrive.app.navmap.glass

import com.overdrive.app.navmap.glass.TrafficColours.Step
import com.overdrive.app.overlay.glass.GlassColor
import com.overdrive.app.overlay.glass.GlassTheme
import com.overdrive.app.overlay.glass.GlassThemeSpec
import com.overdrive.app.overlay.glass.GlassThemeSpec.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Glass kit's colour roles: readable on the glass in both of the map's themes, and the map's own night; and in the
 * launcher's look and accent, with slow and jam out of the accent's way ([TrafficColours]).
 */
class MapGlassColorsTest {

    @Test
    fun theMapsNightPicksTheRoles() {
        assertSame(MapGlassColors.NIGHT, MapGlassColors.of(true))
        assertSame(MapGlassColors.DAY, MapGlassColors.of(false))
        assertTrue(MapGlassColors.NIGHT.night)
        assertNotEquals(MapGlassColors.NIGHT.text, MapGlassColors.DAY.text)
    }

    @Test
    fun textAndIconsReadOnTheGlass() {
        for (c in listOf(MapGlassColors.NIGHT, MapGlassColors.DAY)) {
            val bg = c.surface
            assertTrue("${c.night} text", MapGlassColors.contrast(c.text, bg) >= 7.0)
            assertTrue("${c.night} secondary", MapGlassColors.contrast(c.text2, bg) >= 4.5)
            assertTrue("${c.night} accent", MapGlassColors.contrast(c.accent, bg) >= 4.5)
            // the selected wash keeps the text readable on it
            val selected = MapGlassColors.over(c.fillSelected, bg)
            assertTrue("${c.night} text on selected", MapGlassColors.contrast(c.text, selected) >= 7.0)
            assertTrue("${c.night} accent on selected", MapGlassColors.contrast(c.accent, selected) >= 4.0)
            // white icons and labels on the lit accent glass (large text and icons: 3:1)
            assertTrue("${c.night} on accent", MapGlassColors.contrast(c.onAccent, c.cta) >= 3.0)
            // hints stay visible
            assertTrue("${c.night} hint", MapGlassColors.contrast(c.text3, bg) >= 2.5)
        }
    }

    @Test
    fun softRolesStaySoft() {
        for (c in listOf(MapGlassColors.NIGHT, MapGlassColors.DAY)) {
            for ((name, v) in listOf("fill" to c.fill, "rim" to c.rim, "divider" to c.divider, "ripple" to c.ripple,
                "selected" to c.fillSelected)) {
                val a = (v ushr 24) / 255f
                assertTrue("${c.night} $name translucent", a in 0.04f..0.2f)
            }
            assertEquals("${c.night} opaque surface", 0xFF, c.surface ushr 24)
        }
    }

    @Test
    fun aMapPanelsGroundHidesTheMapButKeepsTheHudsGlass() {
        // MapGlassDrawable lays a panel's glass (glassTop to glassBot at 0.92) on the opaque surface
        fun ch(c: Int, shift: Int) = (c shr shift) and 0xFF
        fun near(a: Int, b: Int, levels: Int) = intArrayOf(16, 8, 0).all { kotlin.math.abs(ch(a, it) - ch(b, it)) <= levels }
        val nightLand = (0xFF shl 24) or MapGlassBasemap.N_LAND.removePrefix("#").toInt(16)
        for (c in listOf(MapGlassColors.NIGHT, MapGlassColors.DAY)) {
            val t = com.overdrive.app.overlay.glass.GlassTheme.of(c.night)
            for (glass in intArrayOf(t.glassTop, t.glassBot)) {
                val panel = MapGlassColors.over(MapGlassColors.alpha(glass, 0.92f), c.surface)
                assertEquals("${c.night} opaque", 0xFF, panel ushr 24)
                // the ground is the glass's own colour: the panel stays the glass, it only stops the map showing through
                assertTrue("${c.night} still the glass", near(panel, glass, 2))
                // and at night it matches the HUD's glass (0.88 to 0.92) over the map's land
                if (c.night) for (hud in floatArrayOf(0.88f, 0.92f)) {
                    assertTrue("night HUD $hud", near(panel, MapGlassColors.over(MapGlassColors.alpha(glass, hud), nightLand), 3))
                }
            }
        }
    }

    @Test
    fun compositingAndContrastMaths() {
        assertEquals(0xFF808080.toInt(), MapGlassColors.over(0x80FFFFFF.toInt(), 0xFF000000.toInt()))
        assertEquals(21.0, MapGlassColors.contrast(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), 0.01)
        assertEquals(1.0, MapGlassColors.contrast(0xFF123456.toInt(), 0xFF123456.toInt()), 0.001)
    }

    // ── the launcher's accent ───────────────────────────────────────────────────────────────────────────────────────

    /** OverDrive Launcher's six swatches, their Glass (night) and Glass Day tones, as its broadcast says them. */
    private val presets = mapOf(
        "mint" to (0xFF5DDBB6.toInt() to 0xFF007A62.toInt()),
        "sky" to (0xFF58B9FF.toInt() to 0xFF1667C9.toInt()),
        "amber" to (0xFFF6C343.toInt() to 0xFF8C6200.toInt()),
        "coral" to (0xFFFF8A6B.toInt() to 0xFFB8432A.toInt()),
        "violet" to (0xFFC58CFF.toInt() to 0xFF7438CF.toInt()),
        "silver" to (0xFFEFEFEF.toInt() to 0xFF383838.toInt()),
    )

    /** The palette a head-unit map draws in for the launcher's [look] and [accent], by [night] or by day. */
    private fun palette(look: Look, accent: Int, night: Boolean) =
        MapGlassPalette.of(MapGlassPalette.theme(night, GlassThemeSpec(look, accent)))

    private fun preset(name: String, night: Boolean): MapGlassPalette {
        val (n, d) = presets.getValue(name)
        return if (night) palette(Look.GLASS, n, true) else palette(Look.GLASS_DAY, d, false)
    }

    @Test
    fun theReferenceMapsKeepTodaysTrafficColours() {
        for (night in booleanArrayOf(true, false)) {
            val t = GlassTheme.of(night)
            val p = MapGlassPalette.of(night)
            assertSame(t, p.theme)
            assertEquals(Step.ORANGE, p.traffic.slow)
            assertEquals(Step.RED, p.traffic.jam)
            // the ribbons exactly as today's, from the reference warn and danger
            assertEquals(t.glowWarn, p.slow.body)
            assertEquals(t.glowWarn, p.slow.glow)
            assertEquals(if (night) GlassColor.darken(t.glowWarn, 0.5f) else GlassColor.darken(t.warn, 0.2f), p.slow.rim)
            assertEquals(if (night) t.warn else GlassColor.lighten(t.glowWarn, 0.35f), p.slow.core)
            assertEquals(t.glowDanger, p.jam.body)
            assertEquals(t.glowDanger, p.jam.glow)
            assertEquals(if (night) GlassColor.darken(t.glowDanger, 0.5f) else GlassColor.darken(t.danger, 0.2f), p.jam.rim)
            assertEquals(if (night) t.danger else GlassColor.lighten(t.glowDanger, 0.38f), p.jam.core)
            // the cluster's Navigator ribbons too, and a head-unit map the launcher says no theme to is the reference look
            val n = MapGlassPalette.navigator(night)
            assertEquals(p.slow.body, n.slow.body)
            assertEquals(p.jam.rim, n.jam.rim)
            assertSame(t, MapGlassPalette.theme(night, null))
            assertSame(p, MapGlassPalette.of(t))
            assertSame(MapGlassColors.of(night), MapGlassColors.of(t))
        }
    }

    @Test
    fun theRouteAlwaysTakesTheAccent() {
        for ((name, tones) in presets) for (night in booleanArrayOf(true, false)) {
            val p = preset(name, night)
            val t = p.theme
            assertEquals("$name night", night, p.night)
            assertEquals(if (night) GlassColor.mix(t.accent, t.glowAccent, 0.5f) else t.accent, p.route.body)
            assertEquals(GlassColor.mix(t.accent, t.glowAccent, 0.55f), p.puck)
            // the launcher's tone, made to read on the map's glass only where it doesn't already (Violet at night)
            if (name != "violet" || !night) assertEquals(name, if (night) tones.first else tones.second, t.accent)
            // the controls' roles take it too
            val c = MapGlassColors.of(t)
            assertEquals(t.accent, c.accent)
            assertEquals(MapGlassColors.alpha(t.accent, 0.35f), c.selection)
        }
    }

    @Test
    fun presetsStepTheTrafficColoursAsTheOwnerDecided() {
        val expected = mapOf(
            "mint" to listOf(Step.ORANGE to Step.RED, Step.ORANGE to Step.RED),
            "sky" to listOf(Step.ORANGE to Step.RED, Step.ORANGE to Step.RED),
            "violet" to listOf(Step.ORANGE to Step.RED, Step.ORANGE to Step.RED),
            "silver" to listOf(Step.ORANGE to Step.RED, Step.ORANGE to Step.RED),
            // amber sits on orange (and on amber and yellow): slow is red, jam dark red
            "amber" to listOf(Step.RED to Step.DARK_RED, Step.RED to Step.DARK_RED),
            // coral sits on orange and red: slow amber, jam dark red (by day, coral's deeper brick: maroon)
            "coral" to listOf(Step.AMBER to Step.DARK_RED, Step.AMBER to Step.MAROON),
        )
        for ((name, pairs) in expected) {
            for ((i, night) in booleanArrayOf(true, false).withIndex()) {
                val p = preset(name, night)
                assertEquals("$name ${if (night) "night" else "day"}", pairs[i], p.traffic.slow to p.traffic.jam)
                assertApart("$name $night", p)
            }
        }
    }

    @Test
    fun anyAccentStepsTrafficOutOfItsWay() {
        // Paint, the ambient light, any #RRGGBB: every look, by night and by day, hues all round, pale to deep
        var n = 0
        for (look in Look.entries) for (night in booleanArrayOf(true, false)) {
            for (h in 0 until 360 step 10) for (sat in floatArrayOf(0.35f, 0.6f, 0.85f, 1f)) for (l in floatArrayOf(0.3f, 0.45f, 0.6f, 0.75f)) {
                val seed = hsl(h.toFloat(), sat, l)
                assertApart("${look.wire} ${if (night) "night" else "day"} ${hex(seed)}", palette(look, seed, night))
                n++
            }
            for (v in 0..255 step 51) {
                val grey = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                assertApart("${look.wire} $night grey $v", palette(look, grey, night))
                n++
            }
        }
        assertTrue(n > 3000)
    }

    @Test
    fun glassDayOnANightMapIsGlass() {
        val day = presets.getValue("amber").second
        val t = MapGlassPalette.theme(true, GlassThemeSpec(Look.GLASS_DAY, day, transparency = 70))
        // the glass matches the night basemap: Glass at night, the launcher's accent made to read there
        assertTrue(t.night)
        assertEquals(Look.GLASS, t.spec?.look)
        assertEquals(70, t.spec?.transparency)
        assertTrue(MapGlassColors.contrast(t.accent, MapGlassColors.NIGHT.surface) >= 4.5)
        // by day it stays Glass Day; Clear keeps its day or night
        assertEquals(Look.GLASS_DAY, MapGlassPalette.theme(false, GlassThemeSpec(Look.GLASS_DAY, day)).spec?.look)
        assertTrue(MapGlassPalette.theme(true, GlassThemeSpec(Look.CLEAR, day)).night)
        // the same theme said again is the same palette and roles
        val a = MapGlassPalette.theme(true, GlassThemeSpec(Look.GLASS, day))
        assertSame(a, MapGlassPalette.theme(true, GlassThemeSpec(Look.GLASS, day)))
        assertSame(MapGlassPalette.of(a), MapGlassPalette.of(a))
        assertSame(MapGlassColors.of(a), MapGlassColors.of(a))
    }

    @Test
    fun theLaunchersAccentReadsOnTheControls() {
        for (name in presets.keys) for (look in Look.entries) for (night in booleanArrayOf(true, false)) {
            val (n, d) = presets.getValue(name)
            val c = MapGlassColors.of(MapGlassPalette.theme(night, GlassThemeSpec(look, if (night) n else d)))
            val label = "$name ${look.wire} $night"
            assertTrue(label, MapGlassColors.contrast(c.text, c.surface) >= 7.0)
            assertTrue(label, MapGlassColors.contrast(c.accent, c.surface) >= 4.0)
            // white icons on the lit accent glass, and a primary key's white label
            assertTrue(label, MapGlassColors.contrast(c.onAccent, c.cta) >= 3.0)
            assertTrue(label, MapGlassColors.contrast(c.onAccent, MapGlassRoles.primaryBody(c)) >= MapGlassRoles.TEXT_MIN)
        }
    }

    @Test
    fun trafficTonesReadOnTheGlassAndPillsTakeThem() {
        for (step in Step.entries) for (night in booleanArrayOf(true, false)) {
            val surface = MapGlassColors.of(night).surface
            // today's day orange is today's (4.2:1 by day); every other tone reads as text on the glass
            val min = if (step == Step.ORANGE && !night) 4.0 else 4.5
            assertTrue("$step $night", MapGlassColors.contrast(step.tone(night), surface) >= min)
        }
        val coral = MapGlassColors.of(preset("coral", true).theme)
        val pill = RouteSheetGlass.Pill.traffic(coral, jam = true)
        assertEquals(Step.DARK_RED.tone(true), pill.text)
        assertEquals(MapGlassColors.alpha(Step.DARK_RED.glow(true), 0.17f), pill.fill)
        assertEquals(Step.ORANGE.tone(false), RouteSheetGlass.Pill.traffic(MapGlassColors.DAY, jam = false).text)
    }

    @Test
    fun anAccentNoPairClearsGetsTheFurthestApart() {
        // a route drawn in a ramp's own colours: still a pair, jam past slow, as far apart as the ramps allow
        for (step in Step.entries) for (night in booleanArrayOf(true, false)) {
            val t = TrafficColours.of(step.glow(night), night)
            assertTrue("$step $night", t.jam.ordinal > t.slow.ordinal)
            assertTrue("$step $night", TrafficColours.apart(step.glow(night), t.slowGlow) > 0.05f)
        }
        // the distances themselves
        assertEquals(0f, TrafficColours.distance(0xFF336699.toInt(), 0xFF336699.toInt()), 1e-6f)
        assertEquals(1f, TrafficColours.distance(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), 1e-3f)
        // a lighter shade of the route counts its hue only; a darker one its lightness too
        val route = 0xFF808080.toInt()
        assertTrue(TrafficColours.apart(route, 0xFFFFFFFF.toInt()) < 0.01f)
        assertTrue(TrafficColours.apart(route, 0xFF000000.toInt()) > 0.5f)
    }

    private fun assertApart(label: String, p: MapGlassPalette) {
        val t = p.traffic
        val route = p.route.body
        assertTrue("$label slow ${t.slow}", TrafficColours.apart(route, t.slowGlow) >= TrafficColours.APART)
        assertTrue("$label jam ${t.jam}", TrafficColours.apart(route, t.jamGlow) >= TrafficColours.APART)
        assertTrue("$label slow/jam ${t.slow}/${t.jam}", TrafficColours.distance(t.slowGlow, t.jamGlow) >= TrafficColours.APART)
        // jam is always the more severe; slow keeps to the warm ramp (red only off amber), jam to the red one
        assertTrue("$label order", t.jam.ordinal > t.slow.ordinal)
        assertTrue("$label slow family", t.slow in setOf(Step.YELLOW, Step.AMBER, Step.ORANGE, Step.RED))
        assertTrue("$label jam family", t.jam in setOf(Step.RED, Step.DARK_RED, Step.MAROON, Step.WINE))
        // the ribbons from the result, as today
        assertEquals(t.slowGlow, p.slow.body)
        assertEquals(t.jamGlow, p.jam.body)
        assertEquals(if (p.night) t.jamTone else GlassColor.lighten(t.jamGlow, 0.38f), p.jam.core)
    }

    private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)

    private fun hsl(h: Float, s: Float, l: Float): Int {
        val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
        val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
        val m = l - c / 2f
        val (r, g, b) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        fun ch(v: Float) = ((v + m) * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
    }
}
