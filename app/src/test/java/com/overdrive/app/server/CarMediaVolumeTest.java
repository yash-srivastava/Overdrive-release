package com.overdrive.app.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * Pure rules of the DiLink 5 media-volume lowering: the lowered index, whether the driver moved the
 * volume during the turn, and the marker file's format.
 */
public class CarMediaVolumeTest {

    @Test
    public void theLoweredIndexIsAThirdRoundedAndClamped() {
        assertEquals(3, CarMediaVolume.loweredIndex(10, 0));
        assertEquals(1, CarMediaVolume.loweredIndex(4, 0));
        assertEquals(1, CarMediaVolume.loweredIndex(2, 0));
        assertEquals(1, CarMediaVolume.loweredIndex(1, 0));
        assertEquals(0, CarMediaVolume.loweredIndex(0, 0));
        assertEquals(13, CarMediaVolume.loweredIndex(39, 0));
        assertEquals(5, CarMediaVolume.loweredIndex(6, 5));
        assertEquals(3, CarMediaVolume.loweredIndex(3, 5));
    }

    @Test
    public void theSavedIndexComesBackOnlyWhileTheVolumeIsStillLowered() {
        assertEquals(9, CarMediaVolume.restoreIndex(9, 3, 3));
        assertEquals(-1, CarMediaVolume.restoreIndex(9, 3, 8));
        assertEquals(-1, CarMediaVolume.restoreIndex(9, 3, 1));
    }

    @Test
    public void theMarkerIsExactlyTwoNonNegativeIntegersWithLoweredBelowSaved() {
        assertArrayEquals(new int[] {9, 3}, CarMediaVolume.parseMarker("9 3"));
        assertArrayEquals(new int[] {12, 4}, CarMediaVolume.parseMarker(" 12 4 "));
        assertNull(CarMediaVolume.parseMarker("garbage"));
        assertNull(CarMediaVolume.parseMarker(null));
        assertNull(CarMediaVolume.parseMarker(""));
        assertNull(CarMediaVolume.parseMarker("9"));
        assertNull(CarMediaVolume.parseMarker("-9 3"));
        assertNull(CarMediaVolume.parseMarker("9 -3"));
        assertNull(CarMediaVolume.parseMarker("3 3"));
        assertNull(CarMediaVolume.parseMarker("2 3"));
        assertNull(CarMediaVolume.parseMarker("9 3 1"));
    }
}
