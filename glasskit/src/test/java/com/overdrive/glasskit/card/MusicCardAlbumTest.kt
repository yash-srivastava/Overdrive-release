package com.overdrive.glasskit.card

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Album gets its own line only when the row fits title, artist, album and track. */
class MusicCardAlbumTest {
    @Test
    fun albumOwnLineNeedsRoomForTheExtraLine() {
        // u=1: title 30, artist 19, albumGap 26.8, trackGap 16, track 18 (non-compact)
        assertTrue(MusicFace.albumOwnLine(200f, 30f, 19f, 26.8f, 16f, 6f, false, 1f))
        assertFalse(MusicFace.albumOwnLine(120f, 30f, 19f, 26.8f, 16f, 6f, false, 1f))
        // compact: trackH 5, trackGap 12
        assertTrue(MusicFace.albumOwnLine(160f, 23f, 17f, 24.4f, 12f, 5f, true, 1f))
        assertFalse(MusicFace.albumOwnLine(90f, 23f, 17f, 24.4f, 12f, 5f, true, 1f))
    }
}
