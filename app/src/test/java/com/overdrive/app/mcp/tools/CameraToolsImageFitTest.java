package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The still budget: at most 1280 px wide and 250 KB, quality 80 first, decoded down by powers of two. */
public class CameraToolsImageFitTest {

    @Test
    public void budgetIs1280PxAnd250Kb() {
        assertEquals(1280, CameraImageFit.MAX_WIDTH);
        assertEquals(256_000, CameraImageFit.MAX_BYTES);
    }

    @Test
    public void wideStillsAreScaledToTheMaximumWidthKeepingAspect() {
        assertArrayEquals(new int[] {1280, 960}, CameraImageFit.fitSize(2560, 1920, 1280));   // Seal full mosaic
        assertArrayEquals(new int[] {1280, 360}, CameraImageFit.fitSize(2560, 720, 1280));
        assertArrayEquals(new int[] {1280, 720}, CameraImageFit.fitSize(1920, 1080, 1280));   // DiLink 5 native
        assertArrayEquals(new int[] {1280, 240}, CameraImageFit.fitSize(5120, 960, 1280));    // a raw strip
        assertArrayEquals(new int[] {1280, 1}, CameraImageFit.fitSize(4000, 1, 1280));
    }

    @Test
    public void narrowStillsAreNeverScaledUp() {
        assertArrayEquals(new int[] {1280, 960}, CameraImageFit.fitSize(1280, 960, 1280));  // one Seal camera
        assertArrayEquals(new int[] {1280, 720}, CameraImageFit.fitSize(1280, 720, 1280));  // one Tang camera
        assertArrayEquals(new int[] {960, 540}, CameraImageFit.fitSize(960, 540, 1280));    // one DiLink 5 camera
        assertArrayEquals(new int[] {320, 180}, CameraImageFit.fitSize(320, 180, 1280));    // a page thumbnail
    }

    @Test
    public void noPictureHasNoSize() {
        assertNull(CameraImageFit.fitSize(0, 960, 1280));
        assertNull(CameraImageFit.fitSize(1280, 0, 1280));
        assertNull(CameraImageFit.fitSize(-1, 10, 1280));
        assertNull(CameraImageFit.fitSize(10, 10, 0));
    }

    @Test
    public void decodeStepNeverGoesBelowTheTarget() {
        assertEquals(2, CameraImageFit.sampleSize(2560, 1280));
        assertEquals(4, CameraImageFit.sampleSize(5120, 1280));
        assertEquals(1, CameraImageFit.sampleSize(1920, 1280));
        assertEquals(1, CameraImageFit.sampleSize(1280, 1280));
        assertEquals(2, CameraImageFit.sampleSize(1280, 640));
        assertEquals(1, CameraImageFit.sampleSize(1279, 640));
        assertEquals(1, CameraImageFit.sampleSize(960, 640));
        assertEquals(1, CameraImageFit.sampleSize(2560, 0));
        for (int w = 1; w <= 6000; w += 37) {
            for (int target : new int[] {1, 320, 640, 1280}) {
                int s = CameraImageFit.sampleSize(w, target);
                assertTrue(w + "->" + target, s >= 1 && Integer.bitCount(s) == 1);
                assertTrue(w + "->" + target, s == 1 || w / s >= target);
            }
        }
    }

    @Test
    public void stillsWithinBudgetAreSentUnchanged() {
        assertTrue(CameraImageFit.fitsAsIs(1280, 960, 256_000));
        assertTrue(CameraImageFit.fitsAsIs(320, 180, 9_000));
        assertFalse(CameraImageFit.fitsAsIs(1280, 960, 256_001));
        assertFalse(CameraImageFit.fitsAsIs(1281, 960, 100_000));
        assertFalse(CameraImageFit.fitsAsIs(1280, 960, 0));
        assertFalse(CameraImageFit.fitsAsIs(0, 960, 100_000));
    }

    @Test
    public void encodeAttemptsLowerQualityThenSize() {
        assertEquals(4, CameraImageFit.ATTEMPTS);
        assertEquals(80, CameraImageFit.quality(0));
        assertEquals(70, CameraImageFit.quality(1));
        assertEquals(60, CameraImageFit.quality(2));
        assertEquals(60, CameraImageFit.quality(3));
        assertEquals(80, CameraImageFit.quality(-5));
        assertEquals(60, CameraImageFit.quality(99));
        for (int a = 0; a < 3; a++) {
            assertArrayEquals(new int[] {1280, 960}, CameraImageFit.attemptSize(1280, 960, a));
        }
        assertArrayEquals(new int[] {960, 720}, CameraImageFit.attemptSize(1280, 960, 3));
        assertArrayEquals(new int[] {1, 1}, CameraImageFit.attemptSize(1, 1, 3));
        int previous = Integer.MAX_VALUE;
        for (int a = 0; a < CameraImageFit.ATTEMPTS; a++) {
            int cost = CameraImageFit.quality(a) * CameraImageFit.attemptSize(1280, 960, a)[0];
            assertTrue("attempt " + a + " must not cost more than the one before", cost <= previous);
            previous = cost;
        }
    }

    @Test
    public void clipStillsAreCutMidClipAndTimedWhereTheyWereCut() {
        assertEquals(30_000_000L, CameraImageFit.clipFrameUs(60_000L));   // a 60 s clip: 30 s in
        assertEquals(1_000_000L, CameraImageFit.clipFrameUs(1_500L));     // never inside the first second
        assertEquals(1_000_000L, CameraImageFit.clipFrameUs(0L));         // unknown duration
        assertEquals(1_000_000L, CameraImageFit.clipFrameUs(-5L));
        long start = 1_797_730_867_000L;
        assertEquals(start + 30_000L, CameraImageFit.clipFrameTimeMs(start, CameraImageFit.clipFrameUs(60_000L)));
        assertEquals(start, CameraImageFit.clipFrameTimeMs(start, 0L));    // the first-frame fallback
        assertEquals(start, CameraImageFit.clipFrameTimeMs(start, -1L));
    }

    @Test
    public void anEventClipStartsItsPreRollBeforeTheTriggerItIsNamedFor() {
        long trigger = 1_797_730_867_000L;   // the file name's time
        // First segment: the sidecar's preRecordMs of history comes before the trigger.
        long start = CameraImageFit.clipStartMs(trigger, 14_200L);
        assertEquals(trigger - 14_200L, start);
        // A key frame decoded 21.5 s after the clip's first frame was recorded 7.3 s after the trigger.
        assertEquals(trigger + 7_300L, CameraImageFit.clipFrameTimeMs(start, 21_500_000L));
        // Later segments carry no pre-roll.
        assertEquals(trigger, CameraImageFit.clipStartMs(trigger, 0L));
        assertEquals(trigger, CameraImageFit.clipStartMs(trigger, -3L));
    }

    @Test
    public void mosaicCellsKeepTheWholeMosaicWithinTheWidth() {
        assertArrayEquals(new int[] {640, 480}, CameraImageFit.mosaicTile(1280, 960));
        assertArrayEquals(new int[] {640, 360}, CameraImageFit.mosaicTile(1280, 720));
        assertArrayEquals(new int[] {640, 360}, CameraImageFit.mosaicTile(960, 540));
        assertArrayEquals(new int[] {320, 240}, CameraImageFit.mosaicTile(320, 240));
        for (int w = 2; w <= 4000; w += 53) {
            int[] cell = CameraImageFit.mosaicTile(w, Math.max(1, w * 3 / 4));
            assertTrue("width " + w, cell[0] * 2 <= CameraImageFit.MAX_WIDTH);
        }
        assertNull(CameraImageFit.mosaicTile(0, 0));
    }
}
