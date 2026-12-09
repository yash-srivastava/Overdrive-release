package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import org.junit.Test;

/**
 * When the bar steps aside for BYD's own screens: R, the camera view in front (com.byd.avc on DiLink 3), or its window
 * on top; and when it comes back, a settle after the last of them, so R to N to R never flickers.
 */
public class BarNativeScreensTest {
    private static final String CAMERA = "com.byd.avc";
    private static final String MAPS = "com.google.android.apps.maps";
    private static final long T0 = 1_000_000L;
    private static final long SETTLE = BarNativeScreens.SETTLE_MS;
    private static final int UNAVAILABLE = Integer.MIN_VALUE;

    private static int reasons(boolean reverse, String front, String window) {
        return BarNativeScreens.reasons(reverse, front, window);
    }

    // ── What holds ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void theCameraViewIsListedByItsExactPackage() {
        assertTrue(BarNativeScreens.listed(CAMERA));
        assertTrue(BarNativeScreens.listed("com.ts.avm"));
        assertFalse(BarNativeScreens.listed(null));
        assertFalse(BarNativeScreens.listed(""));
        assertFalse(BarNativeScreens.listed("com.byd.avcx"));
        assertFalse(BarNativeScreens.listed("com.byd"));
        assertFalse(BarNativeScreens.listed(MAPS));
        // OverDrive's own screens never hold it: its camera layers are drawn above the bar, its pages end at it.
        assertFalse(BarNativeScreens.listed("com.overdrive.app"));
        assertFalse(BarNativeScreens.listed("com.overdrive.launcher"));
        // CarPlay and Android Auto keep the compact band.
        assertFalse(BarNativeScreens.listed("com.byd.carplay.ui"));
        assertFalse(BarNativeScreens.listed("com.byd.androidauto"));
    }

    @Test
    public void reverseTheCameraInFrontAndItsWindowEachHold() {
        assertEquals(0, reasons(false, MAPS, MAPS));
        assertEquals(0, reasons(false, null, null));
        assertEquals(BarNativeScreens.REVERSE, reasons(true, MAPS, null));
        assertEquals(BarNativeScreens.FRONT, reasons(false, CAMERA, null));
        assertEquals(BarNativeScreens.WINDOW, reasons(false, null, CAMERA));
        assertEquals(BarNativeScreens.WINDOW, reasons(false, MAPS, CAMERA));
        assertEquals(BarNativeScreens.REVERSE | BarNativeScreens.FRONT | BarNativeScreens.WINDOW,
                reasons(true, CAMERA, CAMERA));
    }

    @Test
    public void theGearMonitorsFreshReadingWinsOverTheLastChangeHeard() {
        // Fresh R, whatever the last edge said.
        assertTrue(BarNativeScreens.reverse(-1, GearMonitor.GEAR_R, GearMonitor.GEAR_D, false));
        // Fresh D vetoes an R edge that was never followed by another.
        assertFalse(BarNativeScreens.reverse(-1, GearMonitor.GEAR_D, GearMonitor.GEAR_R, false));
        // The reading went stale (or the monitor isn't running): the last change heard stands.
        assertTrue(BarNativeScreens.reverse(-1, UNAVAILABLE, GearMonitor.GEAR_R, false));
        assertFalse(BarNativeScreens.reverse(-1, UNAVAILABLE, GearMonitor.GEAR_N, false));
        // Nothing known: not R.
        assertFalse(BarNativeScreens.reverse(-1, UNAVAILABLE, -1, false));
        assertFalse(BarNativeScreens.reverse(-1, 0, 7, false));
    }

    @Test
    public void anRHeardBeforeAccWentOffNeverKeepsTheBarAway() {
        // ACC off stops the gear monitor: its last R must not hold the bar away until the next drive.
        assertFalse(BarNativeScreens.reverse(-1, UNAVAILABLE, GearMonitor.GEAR_R, true));
        // A fresh reading is the car's own, ACC or not.
        assertTrue(BarNativeScreens.reverse(-1, GearMonitor.GEAR_R, GearMonitor.GEAR_R, true));
    }

    @Test
    public void aDebugBuildsScriptedGearComesFirst() {
        assertTrue(BarNativeScreens.reverse(GearMonitor.GEAR_R, GearMonitor.GEAR_P, GearMonitor.GEAR_P, true));
        assertFalse(BarNativeScreens.reverse(GearMonitor.GEAR_D, GearMonitor.GEAR_R, GearMonitor.GEAR_R, false));
        assertEquals(GearMonitor.GEAR_R, BarNativeScreens.gearOf("R"));
        assertEquals(GearMonitor.GEAR_R, BarNativeScreens.gearOf(" r\n"));
        assertEquals(GearMonitor.GEAR_R, BarNativeScreens.gearOf("reverse"));
        assertEquals(GearMonitor.GEAR_D, BarNativeScreens.gearOf("D"));
        assertEquals(GearMonitor.GEAR_N, BarNativeScreens.gearOf("n"));
        assertEquals(GearMonitor.GEAR_P, BarNativeScreens.gearOf("P"));
        assertEquals(GearMonitor.GEAR_R, BarNativeScreens.gearOf("2"));
        assertEquals(-1, BarNativeScreens.gearOf(""));
        assertEquals(-1, BarNativeScreens.gearOf(null));
        assertEquals(-1, BarNativeScreens.gearOf("9"));
        assertEquals(-1, BarNativeScreens.gearOf("x"));
    }

    // ── The hold over time ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void rHoldsAtOnceAndLetsGoOneSettleAfterLeavingIt() {
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        assertFalse(h.update(0, T0));
        assertFalse(h.held());
        assertTrue(h.update(reasons(true, MAPS, null), T0 + 10));
        assertTrue(h.held());
        assertEquals(T0 + 10, h.since());
        assertEquals(-1L, h.releaseAt());
        // Out of R: still away until the settle is over.
        assertFalse(h.update(0, T0 + 5_000));
        assertTrue(h.held());
        assertEquals(T0 + 5_000 + SETTLE, h.releaseAt());
        assertFalse(h.update(0, T0 + 5_000 + SETTLE - 1));
        assertTrue(h.held());
        assertTrue(h.update(0, T0 + 5_000 + SETTLE));
        assertFalse(h.held());
        assertEquals(-1L, h.releaseAt());
    }

    @Test
    public void rToNAndBackToRNeverFlickers() {
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        int r = reasons(true, MAPS, null);
        h.update(r, T0);
        // N for a moment (no camera view on this car), then R again before the settle ends.
        assertFalse(h.update(0, T0 + 4_000));
        assertFalse(h.update(0, T0 + 4_000 + SETTLE / 2));
        assertTrue(h.held());
        assertFalse(h.update(r, T0 + 4_000 + SETTLE - 10));
        assertTrue(h.held());
        // The settle starts over from the second time R ends, not the first.
        assertFalse(h.update(0, T0 + 9_000));
        assertFalse(h.update(0, T0 + 9_000 + SETTLE - 1));
        assertTrue(h.held());
        assertTrue(h.update(0, T0 + 9_000 + SETTLE));
    }

    @Test
    public void theFrontViewThatStaysAfterRKeepsTheBarAway() {
        // The owner's Seal, 2026-12-04 16:29-16:30: the camera view came with R, stayed through four R/D changes and
        // finished itself 7.4 s after the last R to D.
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        assertTrue(h.update(reasons(false, CAMERA, null), T0));            // its task in front a moment before R
        assertFalse(h.update(reasons(true, CAMERA, null), T0 + 300));
        assertFalse(h.update(reasons(false, CAMERA, null), T0 + 20_000));  // R to D: the view stays
        assertFalse(h.update(reasons(true, CAMERA, null), T0 + 37_000));   // D to R
        assertFalse(h.update(reasons(false, CAMERA, null), T0 + 80_000));  // R to D, the last
        assertFalse(h.update(reasons(false, CAMERA, null), T0 + 87_000));
        assertTrue(h.held());
        // The view finishes; the home comes back: the bar follows a settle later.
        assertFalse(h.update(reasons(false, "com.overdrive.launcher", null), T0 + 87_400));
        assertTrue(h.held());
        assertTrue(h.update(reasons(false, "com.overdrive.launcher", null), T0 + 87_400 + SETTLE));
        assertFalse(h.held());
    }

    @Test
    public void theTurnSignalAndRadarViewsHoldWithoutR() {
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        assertTrue(h.update(reasons(false, CAMERA, null), T0));
        assertTrue(h.held());
        assertFalse(h.update(reasons(false, MAPS, null), T0 + 6_000));
        assertTrue(h.update(reasons(false, MAPS, null), T0 + 6_000 + SETTLE));
        assertFalse(h.held());
    }

    @Test
    public void theViewClosingAndOpeningAgainWithinTheSettleKeepsTheBarAway() {
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        h.update(reasons(false, CAMERA, null), T0);
        assertFalse(h.update(reasons(false, MAPS, null), T0 + 5_000));
        assertFalse(h.update(reasons(false, CAMERA, null), T0 + 5_000 + 800));
        assertTrue(h.held());
        assertEquals(-1L, h.releaseAt());
        assertEquals(T0, h.since());
    }

    @Test
    public void onlyAWindowHoldsTillItGoes() {
        // The task list unreadable (no app in front known), the window manager's top window is the camera's.
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        assertTrue(h.update(reasons(false, null, CAMERA), T0));
        assertEquals(BarNativeScreens.WINDOW, h.reasons());
        assertFalse(h.update(reasons(false, null, null), T0 + 2_000));
        assertEquals(0, h.reasons());
        assertTrue(h.update(reasons(false, null, null), T0 + 2_000 + SETTLE));
        assertFalse(h.held());
    }

    @Test
    public void ordinaryAppsNeverHoldIt() {
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        for (String pkg : new String[] {MAPS, "com.byd.carplay.ui", "com.overdrive.app", "com.byd.bluetoothcall", null}) {
            assertFalse(h.update(reasons(false, pkg, pkg), T0));
            assertFalse(h.held());
        }
    }

    @Test
    public void theLogNamesWhatHolds() {
        assertEquals("reverse", BarNativeScreens.describe(BarNativeScreens.REVERSE, MAPS, null));
        assertEquals("com.byd.avc in front",
                BarNativeScreens.describe(reasons(false, CAMERA, CAMERA), CAMERA, CAMERA));
        assertEquals("reverse, com.byd.avc in front", BarNativeScreens.describe(reasons(true, CAMERA, null), CAMERA,
                null));
        assertEquals("com.byd.avc's window on top", BarNativeScreens.describe(reasons(false, null, CAMERA), null,
                CAMERA));
        assertEquals("nothing", BarNativeScreens.describe(0, MAPS, MAPS));
    }
}
