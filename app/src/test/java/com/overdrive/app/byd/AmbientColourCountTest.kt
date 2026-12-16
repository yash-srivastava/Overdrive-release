package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Test

/** lv2-ambientaccent: a trim's colour count as BYD's own screen reads SET_IAL_COLOR_CONFIG, and the write cap. */
class AmbientColourCountTest {
    @Test
    fun theConfigMapsToBydsSeekbar() {
        assertEquals(6, AmbientProbe.seekbarMaxOf(3))
        assertEquals(63, AmbientProbe.seekbarMaxOf(5))
        assertEquals(126, AmbientProbe.seekbarMaxOf(6))
        // anything else, an unreadable config included, is BYD's default: 31 colours
        for (other in intArrayOf(-1, 0, 1, 2, 4, 7, 65535)) assertEquals(30, AmbientProbe.seekbarMaxOf(other))
    }

    @Test
    fun noSettingDeviceHasNoCountAndTheWriteCapStays() {
        assertEquals(-1, AmbientProbe.colourCountFor(null))
        assertEquals(31, AmbientProbe.colourMaxFor(null))
    }
}
