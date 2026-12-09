package com.overdrive.app.byd.light

import com.overdrive.app.byd.BydVehicleData
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * lv2-ambientaccent: the car's ambient colour index becomes the launcher's ambient colour only where the palette is
 * known: BYD's 31 on a DiLink 3/4 car that has 31, a DiLink 5 car's own reported palette or its seven named colours.
 * Anywhere else there is none, and the launcher keeps the chosen accent.
 */
class AmbientAccentMappingTest {
    private val byd = AmbientPalette.AMBIENT_ARGB

    @Test
    fun aThirtyOneColourCarUsesBydsTable() {
        assertSame(byd, AmbientPalette.carPalette(31, false, null))
        assertEquals(31, byd.size)
        assertEquals(0xFFCF39FF.toInt(), byd[0])
        assertEquals("colour 17 is the pale yellow", 0xFFFFFE99.toInt(), byd[16])
        assertEquals("colour 29 is white", 0xFFFFFFFF.toInt(), byd[28])
        assertEquals(0xFFAFF8FF.toInt(), byd[30])
    }

    @Test
    fun aTrimWithAnotherCountHasNoKnownPalette() {
        for (count in intArrayOf(7, 64, 127, 30, 32)) assertNull("$count colours", AmbientPalette.carPalette(count, false, null))
        for (count in intArrayOf(0, 1, -1, BydVehicleData.UNAVAILABLE)) {
            assertNull("$count colours", AmbientPalette.carPalette(count, false, null))
            assertNull("$count colours (DiLink 5)", AmbientPalette.carPalette(count, true, arrayOf("#FF0000")))
        }
    }

    @Test
    fun diLink5UsesTheCarsOwnPaletteOrItsSevenNamedColoursNeverDiLink4s() {
        val reported = Array(31) { "#%02X0000".format(it * 8) }.also { it[0] = "#FF0000" }
        assertArrayEquals(AmbientPalette.argbOf(reported), AmbientPalette.carPalette(31, true, reported))
        // DiLink 5 numbers its colours its own way: without the car's own, 31 colours mean nothing known
        assertNull(AmbientPalette.carPalette(31, true, null))
        // a reported palette of another size is not this car's
        assertNull(AmbientPalette.carPalette(31, true, arrayOf("#FF0000", "#00FF00")))
        // the seven named colours (ice blue … dark blue)
        val seven = AmbientPalette.carPalette(7, true, null)!!
        assertEquals(7, seven.size)
        assertEquals(0xFF7FD4FF.toInt(), seven[0])
        assertEquals(0xFF0030FF.toInt(), seven[6])
    }

    @Test
    fun theColourShownIsTheIndexInThePaletteWhileTheLightIsOn() {
        val on = 1
        val unknownSwitch = BydVehicleData.UNAVAILABLE
        assertEquals(0xFFFFFE99.toInt(), AmbientPalette.shownArgb(true, 17, on, byd))
        assertEquals("a trim that doesn't report its switch", 0xFF0024E9.toInt(), AmbientPalette.shownArgb(true, 3, unknownSwitch, byd))
        assertEquals("switched off", 0, AmbientPalette.shownArgb(true, 17, 0, byd))
        assertEquals("never read", 0, AmbientPalette.shownArgb(false, 17, on, byd))
        assertEquals("no palette", 0, AmbientPalette.shownArgb(true, 17, on, null))
        assertEquals("outside the palette", 0, AmbientPalette.shownArgb(true, 32, on, byd))
        assertEquals("outside the palette", 0, AmbientPalette.shownArgb(true, 0, on, byd))
        assertEquals(0xFF0030FF.toInt(), AmbientPalette.shownArgb(true, 7, on, AmbientPalette.carPalette(7, true, null)))
    }

    @Test
    fun aPaletteWithAColourThatIsntOneIsNone() {
        assertNull(AmbientPalette.argbOf(arrayOf("#FF0000", "red")))
        assertNull(AmbientPalette.argbOf(null))
        assertArrayEquals(intArrayOf(0xFF00FF00.toInt()), AmbientPalette.argbOf(arrayOf("00FF00")))
    }
}
