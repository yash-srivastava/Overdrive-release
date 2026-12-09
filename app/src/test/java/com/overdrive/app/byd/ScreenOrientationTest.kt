package com.overdrive.app.byd

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which way the centre screen stands, for the rotate toggle: BYD's physical orientation first (1 and 3 upright, 0 and
 * 2 landscape), else display 0's size, as the projection panes read it; unknown when neither says.
 */
class ScreenOrientationTest {
    @After
    fun putTheDeviceBack() = ScreenOrientation.overrideForTests(null)

    @Test
    fun bydsPhysicalOrientationComesFirst() {
        for (p in listOf(1, 3)) assertEquals(ScreenOrientation.UPRIGHT, ScreenOrientation.of(p, 1920, 1080))
        for (p in listOf(0, 2)) assertEquals(ScreenOrientation.LANDSCAPE, ScreenOrientation.of(p, 1080, 1920))
    }

    @Test
    fun withoutItDisplay0sSizeSays() {
        assertEquals(ScreenOrientation.UPRIGHT, ScreenOrientation.of(null, 1440, 2560))
        assertEquals(ScreenOrientation.LANDSCAPE, ScreenOrientation.of(null, 2560, 1440))
        // A reading the firmware doesn't define falls back to the size too.
        assertEquals(ScreenOrientation.UPRIGHT, ScreenOrientation.of(7, 1080, 1920))
        // A square or unknown display is landscape, or unknown.
        assertEquals(ScreenOrientation.LANDSCAPE, ScreenOrientation.of(null, 1000, 1000))
        assertEquals(ScreenOrientation.UNKNOWN, ScreenOrientation.of(null, 0, 0))
        assertEquals(ScreenOrientation.UNKNOWN, ScreenOrientation.of(-1, 0, 1920))
    }

    @Test
    fun aReaderThatThrowsIsUnknown() {
        ScreenOrientation.overrideForTests { throw IllegalStateException("no window service") }
        assertEquals(ScreenOrientation.UNKNOWN, ScreenOrientation.read())
        ScreenOrientation.overrideForTests { ScreenOrientation.UPRIGHT }
        assertEquals(ScreenOrientation.UPRIGHT, ScreenOrientation.read())
    }
}
