package com.overdrive.app.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import org.junit.Test;

/** #1869: the DI5 overlay holds the last speed and driving gear, grey, through a short source gap. */
public class DiLink5OverlayHoldTest {

    @Test
    public void aDrivingGearIsHeldWhileMovingForFifteenSeconds() {
        DiLink5OverlayHold h = new DiLink5OverlayHold();
        h.gearKnown(GearMonitor.GEAR_D, 100_000L);
        assertEquals(GearMonitor.GEAR_D, h.heldGear(101_000L, true));
        assertEquals(GearMonitor.GEAR_D, h.heldGear(115_000L, true));
        // past the window it is unknown again
        assertEquals(0, h.heldGear(115_001L, true));
        h.gearKnown(GearMonitor.GEAR_S, 200_000L);
        assertEquals(GearMonitor.GEAR_S, h.heldGear(210_000L, true));
        h.gearKnown(GearMonitor.GEAR_M, 300_000L);
        assertEquals(GearMonitor.GEAR_M, h.heldGear(310_000L, true));
    }

    @Test
    public void noHoldWithoutMotion() {
        DiLink5OverlayHold h = new DiLink5OverlayHold();
        h.gearKnown(GearMonitor.GEAR_D, 100_000L);
        assertEquals(0, h.heldGear(101_000L, false));
    }

    @Test
    public void parkNeutralAndReverseAreNeverHeld() {
        DiLink5OverlayHold h = new DiLink5OverlayHold();
        for (int g : new int[] {GearMonitor.GEAR_P, GearMonitor.GEAR_N, GearMonitor.GEAR_R, 0, 99}) {
            h.gearKnown(g, 100_000L);
            assertEquals("gear " + g, 0, h.heldGear(101_000L, true));
        }
        // the latest known reading decides: D then P is not a held D
        h.gearKnown(GearMonitor.GEAR_D, 100_000L);
        h.gearKnown(GearMonitor.GEAR_P, 101_000L);
        assertEquals(0, h.heldGear(102_000L, true));
    }

    @Test
    public void nothingIsHeldBeforeAReading() {
        DiLink5OverlayHold h = new DiLink5OverlayHold();
        assertEquals(0, h.heldGear(1_000L, true));
        assertEquals(-1, h.heldSpeed(1_000L, false));
    }

    @Test
    public void speedIsHeldUpToTheExistingUnknownWindow() {
        DiLink5OverlayHold h = new DiLink5OverlayHold();
        h.speedKnown(64, 100_000L);
        // the DIRECT cutoff is 3 s; the held value stays drawn (grey) to the dump path's 12 s
        assertEquals(64, h.heldSpeed(103_500L, false));
        assertEquals(64, h.heldSpeed(112_000L, false));
        assertEquals(-1, h.heldSpeed(112_001L, false));
    }

    @Test
    public void aQuarantinedSpeedIsNeverHeld() {
        DiLink5OverlayHold h = new DiLink5OverlayHold();
        h.speedKnown(80, 100_000L);
        assertEquals(-1, h.heldSpeed(101_000L, true));
        // and the discredited value is dropped, not resumed when the quarantine lifts
        assertEquals(-1, h.heldSpeed(102_000L, false));
    }

    @Test
    public void motionComesFromACurrentSpeedElseLiveGps() {
        assertTrue(DiLink5OverlayHold.isMoving(true, 40, false, 0.0));
        // a current 0 km/h is a stop, whatever GPS says
        assertFalse(DiLink5OverlayHold.isMoving(true, 0, true, 60.0));
        assertTrue(DiLink5OverlayHold.isMoving(false, 0, true, 30.0));
        assertTrue(DiLink5OverlayHold.isMoving(false, 0, true, 5.0));
        // GPS jitter or a fix without Doppler (0.0) is not motion
        assertFalse(DiLink5OverlayHold.isMoving(false, 0, true, 4.9));
        assertFalse(DiLink5OverlayHold.isMoving(false, 0, true, 0.0));
        // no evidence is not motion
        assertFalse(DiLink5OverlayHold.isMoving(false, 0, false, 80.0));
    }

}
