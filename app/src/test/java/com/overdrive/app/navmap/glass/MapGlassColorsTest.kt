package com.overdrive.app.navmap.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Glass kit's colour roles: readable on the glass in both of the map's themes, and the map's own night. */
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
    fun compositingAndContrastMaths() {
        assertEquals(0xFF808080.toInt(), MapGlassColors.over(0x80FFFFFF.toInt(), 0xFF000000.toInt()))
        assertEquals(21.0, MapGlassColors.contrast(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), 0.01)
        assertEquals(1.0, MapGlassColors.contrast(0xFF123456.toInt(), 0xFF123456.toInt()), 0.001)
    }
}
