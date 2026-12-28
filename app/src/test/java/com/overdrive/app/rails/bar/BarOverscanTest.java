package com.overdrive.app.rails.bar;

import static com.overdrive.app.rails.bar.BarOverscan.BOTTOM;
import static com.overdrive.app.rails.bar.BarOverscan.LEFT;
import static com.overdrive.app.rails.bar.BarOverscan.RIGHT;
import static com.overdrive.app.rails.bar.BarOverscan.TOP;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * lv2-portrait2: the band's overscan on a turned screen. Android 10 turns display 0's overscan with the screen
 * (DisplayFrames' rotated overscan); the band must land on the screen's bottom, whichever way it stands.
 */
public class BarOverscanTest {

    @Test
    public void turnsAsAndroidTurnsTheOverscan() {
        int[] natural = {1, 2, 3, 4};
        assertArrayEquals(new int[] {1, 2, 3, 4}, BarOverscan.turned(natural, 0));
        // ROTATION_90: left = top, top = right, right = bottom, bottom = left
        assertArrayEquals(new int[] {2, 3, 4, 1}, BarOverscan.turned(natural, 1));
        // ROTATION_180: left = right, top = bottom, right = left, bottom = top
        assertArrayEquals(new int[] {3, 4, 1, 2}, BarOverscan.turned(natural, 2));
        // ROTATION_270: left = bottom, top = left, right = top, bottom = right
        assertArrayEquals(new int[] {4, 1, 2, 3}, BarOverscan.turned(natural, 3));
    }

    @Test
    public void theOldBottomBandLiesAlongASideOfAnUprightScreen() {
        // What the emulator's window manager showed for core's parked band (overscan [0,0][0,44]) on an upright screen:
        // mRotatedDisplayInfoOverscan [44,0][0,0] at rotation 3 and [0,0][44,0] at rotation 1.
        int[] oldBand = {0, 0, 0, 44};
        assertArrayEquals(new int[] {44, 0, 0, 0}, BarOverscan.turned(oldBand, 3));
        assertArrayEquals(new int[] {0, 0, 44, 0}, BarOverscan.turned(oldBand, 1));
    }

    @Test
    public void theBandGoesOnTheNaturalEdgeThatIsTheScreensBottom() {
        assertEquals(BOTTOM, BarOverscan.naturalEdge(BOTTOM, 0));
        assertEquals(LEFT, BarOverscan.naturalEdge(BOTTOM, 1));
        assertEquals(TOP, BarOverscan.naturalEdge(BOTTOM, 2));
        assertEquals(RIGHT, BarOverscan.naturalEdge(BOTTOM, 3));
        assertArrayEquals(new int[] {0, 0, 0, 116}, BarOverscan.withBand(new int[4], 116, 0));
        assertArrayEquals(new int[] {116, 0, 0, 0}, BarOverscan.withBand(new int[4], 116, 1));
        assertArrayEquals(new int[] {0, 116, 0, 0}, BarOverscan.withBand(new int[4], 116, 2));
        assertArrayEquals(new int[] {0, 0, 116, 0}, BarOverscan.withBand(new int[4], 116, 3));
    }

    @Test
    public void turnedBackTheBandIsAtTheBottomAndNothingElseMoves() {
        int[] original = {10, 20, 30, 40};
        for (int rotation = 0; rotation < 4; rotation++) {
            int[] before = BarOverscan.turned(original, rotation);
            int[] after = BarOverscan.turned(BarOverscan.withBand(original, 116, rotation), rotation);
            assertEquals("bottom at " + rotation, before[BOTTOM] + 116, after[BOTTOM]);
            // The bar's windows are placed from the turned left and top: the band never moves them.
            assertEquals("left at " + rotation, before[LEFT], after[LEFT]);
            assertEquals("top at " + rotation, before[TOP], after[TOP]);
            assertEquals("right at " + rotation, before[RIGHT], after[RIGHT]);
        }
    }

    @Test
    public void landscapeIsAsBefore() {
        // Rotation 0: the band added to the natural bottom, as core always did.
        int[] original = {0, 0, 0, 14};
        assertArrayEquals(new int[] {0, 0, 0, 14 + 26}, BarOverscan.withBand(original, 26, 0));
        assertArrayEquals(original, BarOverscan.turned(original, 0));
    }

    @Test
    public void theBandAtTheBottomIsTheOneWrittenForTheScreenAsItStands() {
        // lv2-cambar: the emulator (overscan [0,0][0,44] for a band parked in landscape, [0,0][0,116] hidden) and the
        // Seal's logs (overscan [0,0][14,0] for the band parked at 270°). Turned with BYD's camera view up, the write
        // waits: the band lies along a side, none of it at the bottom.
        int[] none = new int[4];
        int[] parkedLandscape = {0, 0, 0, 44};
        assertEquals(44, BarOverscan.bandAtBottom(parkedLandscape, none, 0));
        assertEquals(0, BarOverscan.bandAtBottom(parkedLandscape, none, 3));
        assertEquals(0, BarOverscan.bandAtBottom(parkedLandscape, none, 1));
        assertEquals(116, BarOverscan.bandAtBottom(new int[] {0, 0, 0, 116}, none, 0));
        assertEquals(0, BarOverscan.bandAtBottom(new int[] {0, 0, 0, 116}, none, 3));
        int[] parkedUpright = {0, 0, 14, 0};
        assertEquals(14, BarOverscan.bandAtBottom(parkedUpright, none, 3));
        assertEquals(0, BarOverscan.bandAtBottom(parkedUpright, none, 0));
        // Whatever was written, at the rotation it was written for: the band itself.
        for (int rotation = 0; rotation < 4; rotation++) {
            assertEquals(116, BarOverscan.bandAtBottom(BarOverscan.withBand(none, 116, rotation), none, rotation));
        }
        // A head unit's own overscan is not the band's: only what the band added counts.
        int[] own = {0, 0, 0, 14};
        assertEquals(26, BarOverscan.bandAtBottom(BarOverscan.withBand(own, 26, 0), own, 0));
        assertEquals(0, BarOverscan.bandAtBottom(own, own, 0));
        assertEquals(0, BarOverscan.bandAtBottom(none, own, 0));
    }

    @Test
    public void noBandAddsNothingAndTheOriginalIsLeftAlone() {
        int[] original = {5, 6, 7, 8};
        assertArrayEquals(original, BarOverscan.withBand(original, 0, 3));
        assertArrayEquals(original, BarOverscan.withBand(original, -40, 1));
        assertArrayEquals(new int[] {5, 6, 7, 8}, original);
    }
}
