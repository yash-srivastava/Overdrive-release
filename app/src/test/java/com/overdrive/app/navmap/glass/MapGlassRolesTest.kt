package com.overdrive.app.navmap.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The map buttons' colour roles: labels read on their keys and on the glass, in both of the map's themes. */
class MapGlassRolesTest {

    private val themes = listOf(MapGlassColors.NIGHT, MapGlassColors.DAY)

    private fun r(c: Int) = (c shr 16) and 0xFF
    private fun g(c: Int) = (c shr 8) and 0xFF
    private fun b(c: Int) = c and 0xFF

    @Test
    fun aPrimaryKeysWhiteLabelReads() {
        for (c in themes) {
            val body = MapGlassRoles.primaryBody(c)
            assertTrue("${c.night} label on the key", MapGlassColors.contrast(c.onAccent, body) >= MapGlassRoles.TEXT_MIN)
            // still the accent glass: green leads, and the key reads against the glass round it
            assertTrue("${c.night} green", g(body) > r(body) && g(body) > b(body))
            assertEquals("${c.night} opaque", 0xFF, body ushr 24)
        }
        // by day the lit accent reads as it is; at night it deepens only a little
        assertEquals(MapGlassColors.DAY.cta, MapGlassRoles.primaryBody(MapGlassColors.DAY))
        val n = MapGlassRoles.primaryBody(MapGlassColors.NIGHT)
        assertTrue(g(n) < g(MapGlassColors.NIGHT.cta) && g(MapGlassColors.NIGHT.cta) - g(n) < 40)
    }

    @Test
    fun destructiveTextReadsOnTheGlass() {
        for (c in themes) {
            val t = MapGlassRoles.dangerText(c)
            assertTrue("${c.night} danger", MapGlassColors.contrast(t, c.surface) >= MapGlassRoles.TEXT_MIN)
            assertTrue("${c.night} red", r(t) > g(t) && r(t) > b(t))
        }
        // the night's red already reads; the day's is darkened, not swapped
        assertEquals(MapGlassColors.NIGHT.danger, MapGlassRoles.dangerText(MapGlassColors.NIGHT))
        val day = MapGlassRoles.dangerText(MapGlassColors.DAY)
        assertTrue(r(day) < r(MapGlassColors.DAY.danger))
    }

    @Test
    fun apartMovesOnlyAsFarAsNeeded() {
        val grey = 0xFF808080.toInt()
        val white = -0x1
        val black = 0xFF000000.toInt()
        // already readable: unchanged
        assertEquals(black, MapGlassRoles.apart(black, white, 4.5))
        // darker than a light ground: darkens to just past the bar
        val onWhite = MapGlassRoles.apart(grey, white, 4.5)
        assertTrue(MapGlassColors.contrast(onWhite, white) >= 4.5)
        assertTrue(MapGlassColors.contrast(onWhite, white) < 4.6)
        assertTrue(r(onWhite) < 0x80)
        // lighter than a dark ground: lightens
        val onBlack = MapGlassRoles.apart(0xFF303030.toInt(), black, 4.5)
        assertTrue(MapGlassColors.contrast(onBlack, black) >= 4.5)
        assertTrue(r(onBlack) > 0x30)
        // a bar no colour can reach on that side gives the extreme (grey is the lighter, so white)
        assertEquals(white, MapGlassRoles.apart(grey, 0xFF767676.toInt(), 21.0))
    }
}
