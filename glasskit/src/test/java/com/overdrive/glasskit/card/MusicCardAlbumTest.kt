package com.overdrive.glasskit.card

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Album gets its own line only when the art square fits title, artist, album and track. */
class MusicCardAlbumTest {
    @Test
    fun albumOwnLineAtRealShapeSizes() {
        // SQUARE (u=1): art 84u, title 23, artist 17, albumGap 24.4, trackGap 12, track 5 -> needs 93.4u
        assertFalse(MusicFace.albumOwnLine(84f, 23f, 17f, 24.4f, 12f, 5f, true, 1f))
        // CARD: art 118u, title 30, artist 19, albumGap 26.8, trackGap 16, track 18 -> needs 123.6u
        assertFalse(MusicFace.albumOwnLine(118f, 30f, 19f, 26.8f, 16f, 6f, false, 1f))
        // LARGE: art 150u, title 36, artist 22, albumGap 30.4, trackGap 16, track 18 -> needs 137.8u
        assertTrue(MusicFace.albumOwnLine(150f, 36f, 22f, 30.4f, 16f, 6f, false, 1f))
        assertFalse(MusicFace.albumOwnLine(137f, 36f, 22f, 30.4f, 16f, 6f, false, 1f))
    }
}
