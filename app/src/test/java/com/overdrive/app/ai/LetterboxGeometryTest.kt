package com.overdrive.app.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * JVM tests for the letterbox fit + box mapping the detector uses for every
 * non-native crop size. Covers the shipped 640×480 model canvas and the
 * legacy 640×640 fallback so a future asset change can't silently skew the
 * coordinate mapping.
 */
class LetterboxGeometryTest {

    @Test
    fun mosaicQuadrantFitsRectangularCanvasExactly() {
        // 320×240 quadrant → 640×480 canvas: exact 2× fit, zero padding.
        val g = LetterboxGeometry.fit(320, 240, 640, 480)
        assertEquals(640, g.contentW)
        assertEquals(480, g.contentH)
        assertEquals(0f, g.padX, 0f)
        assertEquals(0f, g.padY, 0f)
    }

    @Test
    fun foveatedWindowIsIdentity() {
        val g = LetterboxGeometry.fit(640, 480, 640, 480)
        assertEquals(640, g.contentW)
        assertEquals(480, g.contentH)
        assertEquals(0f, g.padX, 0f)
        assertEquals(0f, g.padY, 0f)
    }

    @Test
    fun mosaicQuadrantIntoLegacySquareCanvasPadsVertically() {
        // Pre-1b behavior: 320×240 quadrant letterboxed into 640×640.
        val g = LetterboxGeometry.fit(320, 240, 640, 640)
        assertEquals(640, g.contentW)
        assertEquals(480, g.contentH)
        assertEquals(0f, g.padX, 0f)
        assertEquals(80f, g.padY, 0f)
    }

    @Test
    fun squareSourceIntoRectangularCanvasPadsHorizontally() {
        // Legacy 640×640 crop fed to the 640×480 canvas (rollback scenario).
        val g = LetterboxGeometry.fit(640, 640, 640, 480)
        assertEquals(480, g.contentW)
        assertEquals(480, g.contentH)
        assertEquals(80f, g.padX, 0f)
        assertEquals(0f, g.padY, 0f)
    }

    @Test
    fun bypassesTheCanvasOnlyForAnExactFloatRgbBackingArray() {
        val g = LetterboxGeometry.fit(320, 240, 640, 480)
        val bytes = 640 * 480 * 3
        val source = ByteBuffer.wrap(ByteArray(bytes))
        assertTrue(g.canReuseResizedArray(640, 480, false, source))
        assertFalse(g.canReuseResizedArray(640, 480, true, source))
        assertFalse(g.canReuseResizedArray(640, 480, false, source.asReadOnlyBuffer()))
        assertFalse(g.canReuseResizedArray(640, 480, false, ByteBuffer.allocateDirect(bytes)))
        assertFalse(g.canReuseResizedArray(640, 480, false, ByteBuffer.allocate(bytes + 1)))
        assertFalse(g.canReuseResizedArray(640, 480, false,
            ByteBuffer.wrap(ByteArray(bytes + 8), 0, bytes)))
        assertFalse(g.canReuseResizedArray(640, 480, false,
            ByteBuffer.wrap(ByteArray(bytes + 8), 8, bytes).slice()))
        source.limit(bytes - 1)
        assertFalse(g.canReuseResizedArray(640, 480, false, source))
        source.limit(bytes)
        source.position(1)
        assertFalse(g.canReuseResizedArray(640, 480, false, source))
    }

    @Test
    fun zeroLeadingPadsDoNotHideOnePixelOfTrailingPadding() {
        val horizontal = LetterboxGeometry.fit(639, 480, 640, 480)
        val vertical = LetterboxGeometry.fit(640, 479, 640, 480)
        val exact = ByteBuffer.allocate(640 * 480 * 3)
        for (g in listOf(horizontal, vertical)) {
            assertEquals(0f, g.padX, 0f)
            assertEquals(0f, g.padY, 0f)
            assertFalse(g.canReuseResizedArray(640, 480, false, exact))
        }
        val rollback = LetterboxGeometry.fit(320, 240, 640, 640)
        assertFalse(rollback.canReuseResizedArray(640, 640, false, ByteBuffer.allocate(640 * 640 * 3)))
    }

    @Test
    fun mapBoxUndoesTheMosaicQuadrantScale() {
        // A box centered in the 640×480 canvas maps back to the 320×240
        // quadrant center at half scale.
        val g = LetterboxGeometry.fit(320, 240, 640, 480)
        val p = g.mapBox(160f, 120f, 480f, 360f, 320, 240)
        assertEquals(80, p[0])   // objX
        assertEquals(60, p[1])   // objY
        assertEquals(160, p[2])  // objW
        assertEquals(120, p[3])  // objH
    }

    @Test
    fun mapBoxClipsIntoThePaddingAndStaysInsideTheCrop() {
        // Legacy square canvas: box reaching above/below the content band is
        // clipped to the content box before scaling — padding never maps to
        // negative or overflowing crop coordinates.
        val g = LetterboxGeometry.fit(320, 240, 640, 640)
        val p = g.mapBox(0f, 40f, 640f, 600f, 320, 240)
        assertEquals(0, p[0])
        assertEquals(0, p[1])
        assertEquals(320, p[2])
        assertEquals(240, p[3])
    }

    @Test
    fun mapBoxClampsToCropBounds() {
        // Rounding can push an edge box 1px past the crop; the map must stay
        // inside [0, imgW]×[0, imgH] with non-negative sizes.
        val g = LetterboxGeometry.fit(640, 480, 640, 480)
        val p = g.mapBox(-50f, -50f, 700f, 530f, 640, 480)
        assertTrue(p[0] in 0..640)
        assertTrue(p[1] in 0..480)
        assertTrue(p[0] + p[2] <= 640)
        assertTrue(p[1] + p[3] <= 480)
        assertTrue(p[2] >= 0 && p[3] >= 0)
    }
}
