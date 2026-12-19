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
        // DiLink 5: its camera view (the Sealion 7's 360 view) and its camera service
        assertTrue(BarNativeScreens.listed("com.byd.avm"));
        assertTrue(BarNativeScreens.listed("com.ts.avm"));
        assertFalse(BarNativeScreens.listed("com.byd.avmx"));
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

    // ── lv2-reverse: the cover over BYD's bar, and the band kept, while the bar steps aside ─────────────────────

    /** The visibility the camera view (DiLink 3, system UI 0x0) and the home ask for: the navigation bar shown. */
    private static final int NAV_SHOWN = 0;
    /** The camera view full screen: it hides the navigation bar itself (HIDE_NAVIGATION, with immersive and the rest). */
    private static final int FULL_SCREEN = 0x1000 | 0x4 | BarNativeScreens.Cover.HIDE_NAVIGATION;
    private static final long AFTER = BarNativeScreens.Cover.AFTER_MS;
    private static final long OUT = BarNativeScreens.Cover.NAV_OUT_MS;

    /** A cover with BYD's bar parked under our band and the navigation bar shown, as from the home. */
    private static BarNativeScreens.Cover parked() {
        BarNativeScreens.Cover c = new BarNativeScreens.Cover();
        c.byd(true, T0);
        c.visibility(NAV_SHOWN, T0);
        return c;
    }

    @Test
    public void theBandIsPaintedPlainWhereBydsParkedBarShowsInIt() {
        BarNativeScreens.Cover c = parked();
        // R from the home: BYD's bar parked under the band, its writes waiting. lv2-reverseshown: the band window
        // paints plain at once, under our bar shown over it (never seen: our band is opaque) or as the fallback cover.
        assertTrue(c.bydShows(T0));
        assertTrue(c.wanted(true, T0));
        // No hold: an ordinary auto-hide never paints it.
        assertFalse(c.wanted(false, T0));
        assertEquals(-1L, c.nextChange(T0));
        // BYD's bar hidden by our policy (an app that hides the navigation bar, our bar coming up), or nothing of
        // BYD's under the band (auto-hidden over a full-screen app, band 0): nothing to paint.
        BarNativeScreens.Cover none = new BarNativeScreens.Cover();
        none.byd(false, T0);
        none.visibility(NAV_SHOWN, T0);
        assertFalse(none.bydShows(T0));
        assertFalse(none.wanted(true, T0));
        assertEquals(-1L, none.nextChange(T0));
    }

    @Test
    public void theCoverGoesOnceBydsBarHasSlidOutForAFullScreenCameraView() {
        BarNativeScreens.Cover c = parked();
        assertTrue(c.wanted(true, T0));
        // It hides the navigation bar itself: the cover stays while BYD's bar slides out, then goes, so nothing of
        // ours lies over its picture, which reaches the bottom now.
        c.visibility(FULL_SCREEN, T0 + 1_000);
        assertTrue(c.wanted(true, T0 + 1_000));
        assertEquals(T0 + 1_000 + OUT, c.nextChange(T0 + 1_000));
        assertTrue(c.wanted(true, T0 + 1_000 + OUT - 1));
        assertFalse(c.wanted(true, T0 + 1_000 + OUT));
        // Visibilities that keep it hidden don't start the slide over.
        long t = T0 + 1_000 + OUT + 100;
        c.visibility(BarNativeScreens.Cover.HIDE_NAVIGATION, t);
        assertFalse(c.wanted(true, t));
        assertEquals(-1L, c.nextChange(t));
        // Only the status bar hidden: BYD's bar shows, so the cover is back at once.
        c.visibility(0x4, t + 500);
        assertTrue(c.wanted(true, t + 500));
        // Full screen again, then it leaves full screen (system UI 0x0): BYD's bar shows again, and so does the cover.
        c.visibility(FULL_SCREEN, t + 1_000);
        assertFalse(c.wanted(true, t + 1_000 + OUT));
        c.visibility(NAV_SHOWN, t + 1_000 + OUT + 500);
        assertTrue(c.wanted(true, t + 1_000 + OUT + 500));
    }

    @Test
    public void aCameraViewThatStartsFullScreenGetsNoCoverOnceBydsBarIsOut() {
        // The view comes up full screen, then shows the navigation bar.
        BarNativeScreens.Cover c = parked();
        c.visibility(FULL_SCREEN, T0);
        assertTrue(c.wanted(true, T0 + 100)); // BYD's bar, shown under ours a moment ago, slides out
        assertFalse(c.wanted(true, T0 + OUT));
        c.visibility(NAV_SHOWN, T0 + OUT + 3_000);
        assertTrue(c.wanted(true, T0 + OUT + 3_000));
    }

    @Test
    public void theCoverStaysWhileOurBarSlidesBackInThenGoes() {
        BarNativeScreens.Cover c = parked();
        assertTrue(c.wanted(true, T0));
        c.holdEnded(T0 + 10_000);
        assertEquals(T0 + 10_000 + AFTER, c.until());
        assertEquals(T0 + 10_000 + AFTER, c.nextChange(T0 + 10_000));
        // Ours sliding back in over BYD's bar, still parked (nothing was written): covered all the way.
        assertTrue(c.wanted(false, T0 + 10_000));
        assertTrue(c.wanted(false, T0 + 10_000 + AFTER - 1));
        assertFalse(c.wanted(false, T0 + 10_000 + AFTER));
        assertEquals(-1L, c.nextChange(T0 + 10_000 + AFTER));
        // Our bar went down meanwhile: nothing lingers.
        c.holdEnded(T0 + 20_000);
        c.cancel();
        assertEquals(-1L, c.until());
        assertFalse(c.wanted(false, T0 + 20_000));
    }

    @Test
    public void theCoverStaysWhileBydsBarSlidesOutAfterTheWriteThatWaited() {
        // Back for another band (or app), BYD's bar goes back to hidden as ours comes in: covered while it slides out.
        BarNativeScreens.Cover c = parked();
        c.holdEnded(T0 + 10_000);
        c.byd(false, T0 + 10_005);
        assertTrue(c.wanted(false, T0 + 10_005));
        assertEquals(T0 + 10_005 + OUT, c.nextChange(T0 + 10_005));
        assertTrue(c.wanted(false, T0 + 10_005 + OUT - 1));
        assertFalse(c.wanted(false, T0 + 10_005 + OUT));
        // Over a full-screen app (ours still away), the write that waited hides BYD's bar: covered while it slides
        // out, then the app has its whole screen.
        BarNativeScreens.Cover f = parked();
        f.holdEnded(T0 + 10_000);
        assertTrue(f.wanted(false, T0 + 10_000));
        f.byd(false, T0 + 10_010);
        assertTrue(f.wanted(false, T0 + 10_010 + OUT - 1));
        assertFalse(f.wanted(false, T0 + 10_010 + OUT));
        // Never longer than the linger, whatever BYD's bar does.
        BarNativeScreens.Cover g = parked();
        g.holdEnded(T0);
        assertFalse(g.wanted(false, T0 + AFTER));
    }

    @Test
    public void aNewCoverHasNothingToLingerFor() {
        BarNativeScreens.Cover c = new BarNativeScreens.Cover();
        assertEquals(-1L, c.until());
        assertEquals(-1L, c.nextChange(T0));
        assertFalse(c.wanted(false, T0));
        assertFalse(c.wanted(true, T0));
    }

    @Test
    public void tapsStopOnlyInRWithOurBarShownOrTheCoverUp() {
        int shown = BarNativeScreens.MODE_SHOWN;
        int cover = BarNativeScreens.MODE_COVER;
        int away = BarNativeScreens.MODE_AWAY;
        int none = BarNativeScreens.MODE_NONE;
        // lv2-reverseshown: in R our bar shown over the camera view takes no tap (a stray one must not take the driver
        // off the reverse view), and the window keeps them all, so none reaches the view or BYD's bar under it.
        assertTrue(BarNativeScreens.swallows(shown, true));
        assertTrue(BarNativeScreens.touchable(shown, true));
        // Out of R (the view still up after R to D, a turn-signal, radar or hand-opened 360 view, an R gone stale):
        // our bar works as ever.
        assertFalse(BarNativeScreens.swallows(shown, false));
        assertTrue(BarNativeScreens.touchable(shown, false));
        // The cover (the launcher can't draw ours): in R it stops them, so none presses BYD's Home under it; out of R
        // they go through to BYD's bar, so its keys still work with ours gone.
        assertTrue(BarNativeScreens.swallows(cover, true));
        assertTrue(BarNativeScreens.touchable(cover, true));
        assertFalse(BarNativeScreens.swallows(cover, false));
        assertFalse(BarNativeScreens.touchable(cover, false));
        // Away: the edge strip passes every tap to BYD's screen, R or not.
        assertFalse(BarNativeScreens.swallows(away, true));
        assertFalse(BarNativeScreens.touchable(away, false));
        // No hold: our bar takes its own taps, the plain paint (lingering under it) stops none.
        assertFalse(BarNativeScreens.swallows(none, true));
        assertTrue(BarNativeScreens.touchable(none, false));
    }

    @Test
    public void theBandStaysReservedWhileBydsWritesWait() {
        // Stepped aside for the camera view: BYD's bar and the band are left as they were, so the home keeps them.
        assertEquals(104, BarNativeScreens.bandWhileAway(true, 104));
        // Stepped aside over a full-screen app (band 0 in force), or no band yet.
        assertEquals(0, BarNativeScreens.bandWhileAway(true, 0));
        assertEquals(0, BarNativeScreens.bandWhileAway(true, -1));
        // An ordinary auto-hide gives the band back to the apps.
        assertEquals(0, BarNativeScreens.bandWhileAway(false, 104));
    }

    // ── lv2-reverseshown: our bar shown over BYD's screen, the plain cover only as the fallback ─────────────────

    /** The mode a host would take now, from the hold, the cover's view of BYD's bar and whether the launcher draws. */
    private static int mode(BarNativeScreens.Hold h, BarNativeScreens.Cover c, boolean draws, long now) {
        return BarNativeScreens.mode(h.held(), c.bydShows(now), draws);
    }

    @Test
    public void whereBydsBarShowsInTheBandOurBarStaysShownElseItStepsAside() {
        assertEquals(BarNativeScreens.MODE_NONE, BarNativeScreens.mode(false, true, true));
        assertEquals(BarNativeScreens.MODE_NONE, BarNativeScreens.mode(false, false, false));
        // BYD's bar parked (or covered) in our band, its writes waiting: ours stays drawn over it, exactly as ever.
        assertEquals(BarNativeScreens.MODE_SHOWN, BarNativeScreens.mode(true, true, true));
        // The launcher can't draw ours (dead, hung, gone, its first frame to come): the plain cover, never BYD's bar.
        assertEquals(BarNativeScreens.MODE_COVER, BarNativeScreens.mode(true, true, false));
        // Nothing of BYD's in the band (the view hides the navigation bar itself, or our policy hides it): away, so the
        // camera view shows to the edge.
        assertEquals(BarNativeScreens.MODE_AWAY, BarNativeScreens.mode(true, false, true));
        assertEquals(BarNativeScreens.MODE_AWAY, BarNativeScreens.mode(true, false, false));
        assertEquals("shown", BarNativeScreens.modeName(BarNativeScreens.MODE_SHOWN));
        assertEquals("cover", BarNativeScreens.modeName(BarNativeScreens.MODE_COVER));
        assertEquals("away", BarNativeScreens.modeName(BarNativeScreens.MODE_AWAY));
        assertEquals("none", BarNativeScreens.modeName(BarNativeScreens.MODE_NONE));
    }

    @Test
    public void rFromTheHomeKeepsOurBarShownThroughTheViewWithNoMoveAtAll() {
        // The owner's report, 2026-12-13: R from the home, BYD's camera view up, the band all black. Now ours stays.
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        BarNativeScreens.Cover c = parked();
        assertEquals(BarNativeScreens.MODE_NONE, mode(h, c, true, T0));
        h.update(reasons(true, "com.overdrive.launcher", null), T0);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0));
        assertTrue(BarNativeScreens.swallows(BarNativeScreens.MODE_SHOWN, true));
        // The view comes up 0.3 s later (it keeps the status bar and asks for nothing: system UI 0x0): still shown.
        h.update(reasons(true, CAMERA, null), T0 + 300);
        c.visibility(NAV_SHOWN, T0 + 300);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0 + 300));
        assertEquals(-1L, c.nextChange(T0 + 300)); // nothing due by itself: no slide, no flicker
        // R to D, the view still up: shown, and its taps are its own again.
        h.update(reasons(false, CAMERA, null), T0 + 20_000);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0 + 20_000));
        assertFalse(BarNativeScreens.swallows(BarNativeScreens.MODE_SHOWN, false));
        assertTrue(BarNativeScreens.sheetAllowed(true, BarNativeScreens.MODE_SHOWN, false));
        // The view closes by itself; a settle later the hold ends with our bar where it always was.
        h.update(reasons(false, "com.overdrive.launcher", null), T0 + 27_400);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0 + 27_400));
        assertTrue(h.update(reasons(false, "com.overdrive.launcher", null), T0 + 27_400 + SETTLE));
        assertEquals(BarNativeScreens.MODE_NONE, mode(h, c, true, T0 + 27_400 + SETTLE));
    }

    @Test
    public void aFullScreenViewSendsOurBarAwayOnceBydsBarHasSlidOutAndBackWhenItShowsItAgain() {
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        BarNativeScreens.Cover c = parked();
        h.update(reasons(true, CAMERA, null), T0);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0));
        // It hides the navigation bar itself: ours stays over BYD's bar while that slides out, then steps aside, and
        // the camera shows to the edge, nothing black.
        c.visibility(FULL_SCREEN, T0 + 500);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0 + 500 + OUT - 1));
        assertEquals(T0 + 500 + OUT, c.nextChange(T0 + 500));
        assertEquals(BarNativeScreens.MODE_AWAY, mode(h, c, true, T0 + 500 + OUT));
        assertFalse(BarNativeScreens.touchable(BarNativeScreens.MODE_AWAY, false));
        // It shows the navigation bar again (BYD's bar slides back into the band): ours is back over it at once.
        c.visibility(NAV_SHOWN, T0 + 9_000);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0 + 9_000));
        // A view that starts full screen: away once BYD's bar is out.
        BarNativeScreens.Cover f = parked();
        f.visibility(FULL_SCREEN, T0);
        assertEquals(BarNativeScreens.MODE_AWAY, mode(h, f, true, T0 + OUT));
    }

    @Test
    public void theCoverStandsInOnlyWhileTheLauncherCantDrawOurBar() {
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        BarNativeScreens.Cover c = parked();
        h.update(reasons(true, CAMERA, null), T0);
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0));
        // The launcher dies or hangs in R: the band window stays, painted plain over BYD's bar, which never shows.
        assertEquals(BarNativeScreens.MODE_COVER, mode(h, c, false, T0 + 1_000));
        assertTrue(c.wanted(true, T0 + 1_000));
        // It is back and draws: shown again.
        assertEquals(BarNativeScreens.MODE_SHOWN, mode(h, c, true, T0 + 3_000));
        // BYD's bar back for good (the restore after the view, or its cap): nothing to cover, nothing held.
        c.byd(false, T0 + 70_000);
        assertEquals(BarNativeScreens.MODE_AWAY, mode(h, c, false, T0 + 70_000 + OUT));
        assertFalse(c.wanted(true, T0 + 70_000 + OUT));
    }

    @Test
    public void theClimatePanelStaysClosedInROrWithOurBarAway() {
        // No hold: as ever.
        assertTrue(BarNativeScreens.sheetAllowed(false, BarNativeScreens.MODE_NONE, false));
        // In R, over any of BYD's screens: never (it would cover the reverse view).
        assertFalse(BarNativeScreens.sheetAllowed(true, BarNativeScreens.MODE_SHOWN, true));
        // Out of R from our bar shown over the view: the driver's own choice, as Home is.
        assertTrue(BarNativeScreens.sheetAllowed(true, BarNativeScreens.MODE_SHOWN, false));
        // Our bar away or only its cover there: never.
        assertFalse(BarNativeScreens.sheetAllowed(true, BarNativeScreens.MODE_AWAY, false));
        assertFalse(BarNativeScreens.sheetAllowed(true, BarNativeScreens.MODE_COVER, false));
        assertFalse(BarNativeScreens.sheetAllowed(true, BarNativeScreens.MODE_NONE, false));
    }

    @Test
    public void ourBarKeepsItsBandOverBydsBarWhileShown() {
        // The usual: our band is the one BYD's bar is laid out for.
        assertEquals(116, BarNativeScreens.shownBand(116, 116, 116));
        // CarPlay's compact band when R came: kept (the camera view in front would get the full one), no move.
        assertEquals(90, BarNativeScreens.shownBand(90, 90, 116));
        // A smaller margin for the app before (BYD's bar laid out lower, inside ours): ours keeps its own.
        assertEquals(116, BarNativeScreens.shownBand(116, 100, 116));
        // A bigger one: ours grows to cover BYD's bar whole.
        assertEquals(136, BarNativeScreens.shownBand(116, 136, 116));
        // Back from the edge strip within the hold: the app's band, and at least BYD's bar's.
        assertEquals(116, BarNativeScreens.shownBand(0, 90, 116));
        assertEquals(136, BarNativeScreens.shownBand(0, 136, 116));
        assertEquals(116, BarNativeScreens.shownBand(0, -1, 116));
    }

    @Test
    public void shownOverBydsScreenOurBandFitsBydsBar() {
        int shown = BarNativeScreens.MODE_SHOWN;
        // The owner's car (DiLink 3): BYD's bar 90 px, the camera picture laid out for it at the panel's bottom edge.
        // Clear at medium (104) and large (118): ours fits BYD's bar, covering none of the picture.
        assertEquals(90, BarNativeScreens.overBand(shown, 104, 104, 104, 90, true));
        assertEquals(90, BarNativeScreens.overBand(shown, 118, 118, 118, 90, true));
        // Glass at large (132), and coming back from the edge strip within the hold: the same.
        assertEquals(90, BarNativeScreens.overBand(shown, 132, 132, 132, 90, true));
        assertEquals(90, BarNativeScreens.overBand(shown, 0, 104, 104, 90, true));
        // Small (92) already fits within the slack: left as it is, no resize.
        assertEquals(92, BarNativeScreens.overBand(shown, 92, 92, 92, 90, true));
        // CarPlay's compact band when R came: already BYD's bar's.
        assertEquals(90, BarNativeScreens.overBand(shown, 90, 90, 104, 90, true));
        // The cover (the launcher can't draw ours) still covers BYD's bar whole.
        assertEquals(104, BarNativeScreens.overBand(BarNativeScreens.MODE_COVER, 104, 104, 104, 90, true));
        assertEquals(104, BarNativeScreens.overBand(BarNativeScreens.MODE_COVER, 90, 104, 104, 90, true));
        // A launcher without the compact bar, or BYD's bar of no known height: the shown band as before.
        assertEquals(104, BarNativeScreens.overBand(shown, 104, 104, 104, 90, false));
        assertEquals(104, BarNativeScreens.overBand(shown, 104, 104, 104, 0, true));
        // BYD's bar as tall as ours or taller: nothing to fit.
        assertEquals(120, BarNativeScreens.overBand(shown, 104, 120, 104, 120, true));
    }

    // ── lv2-reverseseam: our band meets BYD's camera view, nothing of BYD's bar between ─────────────────────────

    /** The band sizes of BarRuntime.bandPx: Clear 104 and Glass 116 mock px, times S 0.88, M 1, L 1.14 and the panel. */
    private static int bandPx(float mock, float size, float panel) {
        return (int) (mock * size * panel + 0.5f);
    }

    private static final float[] SIZES = {0.88f, 1f, 1.14f};

    @Test
    public void overBydsScreenOurBandKeepsAllOfBydsBarUnderItAtEverySize() {
        int shown = BarNativeScreens.MODE_SHOWN;
        // The owner's Seal (DiLink 3, 1920x1080, BYD's bar 90 px, no overscan of its own). BYD's bar stays parked at
        // the top of the band in force when R came, so ours keeps that band: none of BYD's bar shows above it. Read or
        // not, the window manager has BYD's bar starting right there.
        for (float mock : new float[] {104f, 116f}) {
            for (float size : SIZES) {
                int band = bandPx(mock, size, 1f);
                assertEquals(band, BarNativeScreens.meetBand(band, 1080, -1, -1, 90));
                assertEquals(band, BarNativeScreens.meetBand(band, 1080, 1080 - band, 1080 - band, 90));
            }
        }
        // Clear: S 92, M 104, L 119; Glass: S 102, M 116, L 132.
        assertEquals(92, bandPx(104f, 0.88f, 1f));
        assertEquals(119, bandPx(104f, 1.14f, 1f));
        assertEquals(132, bandPx(116f, 1.14f, 1f));
        // lv2-reverseband: the view ends right at our band's top (the Seal's log: BYD's bar starts at y=976, the view
        // ends at y=976), so the band stays whole and our bar fills it: no strip of our ground above a bar drawn at
        // BYD's bar's height (lv2-reverseseam's white or black band, 14 px at M and 29 at L in Clear).
        for (float mock : new float[] {104f, 116f}) {
            for (float size : SIZES) {
                int band = bandPx(mock, size, 1f);
                assertEquals(band, BarNativeScreens.viewBand(band, 1080, 1080 - band, 1080 - band, 90));
                assertEquals(band, BarNativeScreens.viewBand(band, 1080, -1, -1, 90));
            }
        }
        // Clear's small size (92) fits BYD's 90 px bar: lv2-reversefit left it whole too.
        assertEquals(92, BarNativeScreens.overBand(shown, 92, 92, 92, 90, true));
    }

    @Test
    public void theCoversBandIsTheShownOne() {
        // Shown to cover and back never resizes the window: both take the band from the same reads.
        assertEquals(BarNativeScreens.viewBand(104, 1080, 976, 976, 90),
                BarNativeScreens.viewBand(BarNativeScreens.shownBand(104, 104, 104), 1080, 976, 976, 90));
        assertEquals(104, BarNativeScreens.viewBand(BarNativeScreens.shownBand(104, 104, 104), 1080, 976, 976, 90));
    }

    @Test
    public void aViewReachingIntoOurBand_cutsIt_butNeverShowsBydsBar() {
        // BYD's bar parked at the panel's bottom edge (990) under our 104 px band, the view ending on it: the band is
        // cut to the view's bottom and our bar fills the 90 px left, BYD's bar under it whole.
        assertEquals(90, BarNativeScreens.viewBand(104, 1080, 990, 990, 90));
        // BYD's bar unread (hidden by our policy, so nothing of it can show): the view's bottom alone.
        assertEquals(90, BarNativeScreens.viewBand(104, 1080, -1, 990, 90));
        // BYD's bar starting above the view's bottom: cut only to BYD's bar's top, which shows over the view anyway.
        assertEquals(100, BarNativeScreens.viewBand(104, 1080, 980, 990, 90));
        assertEquals("BYD's bar at our top: nothing to cut", 104, BarNativeScreens.viewBand(104, 1080, 976, 990, 90));
        // Never shorter than BYD's bar nor 60 % of the band: a read that deep is no view's bottom over BYD's bar.
        assertEquals(90, BarNativeScreens.viewBand(104, 1080, -1, 1070, 90));
        assertEquals(63, BarNativeScreens.viewBand(104, 1080, -1, 1070, 0));
        assertEquals("a read at or past the band's bottom is none", 104, BarNativeScreens.viewBand(104, 1080, -1, 1080, 90));
        // A head unit's own overscan (the band's bottom at 1066): the same, from there.
        assertEquals(90, BarNativeScreens.viewBand(104, 1066, 976, 976, 90));
        assertEquals(104, BarNativeScreens.viewBand(104, 1066, 962, 962, 90));
        assertEquals(0, BarNativeScreens.viewBand(-1, 1080, -1, 1000, 90));
    }

    @Test
    public void aGapUnderTheView_isFilledByOurBand() {
        // The view's visible frame ending above our band's top (a gap): the band reaches up to it, our bar filling it.
        assertEquals(124, BarNativeScreens.viewBand(104, 1080, -1, 956, 90));
        assertEquals(114, BarNativeScreens.viewBand(104, 1080, 966, -1, 90));
        // More than half of BYD's bar above: not taken (no gap is that tall), the band whole.
        assertEquals(104, BarNativeScreens.viewBand(104, 1080, -1, 976 - 46, 90));
    }

    @Test
    public void otherPanelsAndDensitiesMeetTheirViewToo() {
        // A 2560x1440 panel (4/3 px per mock px): BYD's bar 120 px; Clear M 139, L 158; Glass L 176.
        int clearM = bandPx(104f, 1f, 4f / 3f);
        assertEquals(139, clearM);
        assertEquals(139, BarNativeScreens.meetBand(clearM, 1440, 1440 - clearM, 1440 - clearM, 120));
        assertEquals(139, BarNativeScreens.viewBand(clearM, 1440, 1440 - clearM, 1440 - clearM, 120));
        // A 1280x720 panel (2/3): BYD's bar 60 px; Clear M 69, parked at its top, stays whole.
        assertEquals(69, bandPx(104f, 1f, 2f / 3f));
        assertEquals(69, BarNativeScreens.viewBand(69, 720, 651, 651, 60));
        // The Android 10 emulator (240 dpi): AOSP's 72 px bar under every size.
        assertEquals(132, BarNativeScreens.meetBand(132, 1080, 948, 948, 72));
        assertEquals(132, BarNativeScreens.viewBand(132, 1080, 948, 948, 72));
    }

    @Test
    public void aHeadUnitsOwnOverscanMovesTheBandNotTheSeam() {
        // A DiLink 3 whose panel hides 14 px at the bottom (overscan 0,0,0,14): our band and BYD's bar parked at its top
        // both sit above it, the band's bottom edge at 1066.
        assertEquals(104, BarNativeScreens.meetBand(104, 1066, 962, 962, 90));
        // A read against the panel's bottom by mistake (BYD's bar 14 px lower) lies below our top: not taken, never less.
        assertEquals(104, BarNativeScreens.meetBand(104, 1066, 976, 976, 90));
    }

    @Test
    public void whereTheWindowManagerHasBydsBarOrAGapHigherOurBandReachesIt() {
        // BYD's bar's frame taller than its inset (a frame height of 100 over a 90 px inset): its top 10 px higher.
        assertEquals(114, BarNativeScreens.meetBand(104, 1080, 966, -1, 90));
        // The view's visible frame ending above BYD's bar (a gap under the view): bled over too.
        assertEquals(124, BarNativeScreens.meetBand(104, 1080, -1, 956, 90));
        // Both: the higher wins.
        assertEquals(124, BarNativeScreens.meetBand(104, 1080, 966, 956, 90));
        assertEquals(114, BarNativeScreens.meetBand(104, 1080, 966, 990, 90));
        // A gap under the view is taken up to half of BYD's bar above the band; more is not (no gap is that tall).
        assertEquals(104 + 45, BarNativeScreens.meetBand(104, 1080, -1, 976 - 45, 90));
        assertEquals(104, BarNativeScreens.meetBand(104, 1080, -1, 976 - 46, 90));
        // lv2-cambar: BYD's bar's own frame, shown, up to a whole bar above: laid out above our band still in force (our
        // policy hid it when the view came, BYD shows it over the view anyway: the owner's photo, 2026-12-19), it is
        // covered whole. One our policy hides is never read (bydBarTop: -1, below); a frame higher still is no bar's.
        assertEquals(104 + 46, BarNativeScreens.meetBand(104, 1080, 976 - 46, -1, 90));
        assertEquals(104 + 90, BarNativeScreens.meetBand(104, 1080, 886, -1, 90));
        assertEquals(104 + 90, BarNativeScreens.meetBand(104, 1080, 886, 886, 90));
        assertEquals(104, BarNativeScreens.meetBand(104, 1080, 885, -1, 90));
        // Nonsense: never a band taller than BYD's bar whole and the little more a frame can take.
        assertEquals(104, BarNativeScreens.meetBand(104, 1080, 300, 0, 90));
        assertEquals(104, BarNativeScreens.meetBand(104, 1080, 966, -1, 0));
        // Reads lower than our band's top: ours never gets shorter than BYD's bar whole.
        assertEquals(104, BarNativeScreens.meetBand(104, 1080, 990, 990, 90));
        assertEquals(0, BarNativeScreens.meetBand(-1, 1080, -1, -1, 90));
    }

    @Test
    public void theWindowManagersDumpSaysWhereBydsBarAndItsViewLie() {
        // BYD's bar parked under a 104 px band on the Seal: from y=976.
        assertEquals(976, BarNativeScreens.bydBarTop(TopDumpsTest.fixture("dilink3-navbar-parked-synthetic.txt")));
        // Hidden by our policy (laid out above the band, no surface shown): none.
        assertEquals(-1, BarNativeScreens.bydBarTop(TopDumpsTest.fixture("dilink3-navbar-hidden-synthetic.txt")));
        assertEquals(-1, BarNativeScreens.bydBarTop(null));
        assertEquals(-1, BarNativeScreens.bydBarTop(""));
        // Another display's navigation bar is not ours.
        String other = TopDumpsTest.fixture("dilink3-navbar-parked-synthetic.txt")
                .replace("NavigationBar0", "NavigationBar4").replace("mDisplayId=0 ", "mDisplayId=4 ");
        assertEquals(-1, BarNativeScreens.bydBarTop(other));
        // The camera view's window: its visible frame ends at BYD's bar's top (its splash, gone, is skipped).
        String avc = TopDumpsTest.fixture("dilink3-avc-shown-synthetic.txt");
        assertEquals(976, BarNativeScreens.viewBottom(avc, CAMERA));
        assertEquals(-1, BarNativeScreens.viewBottom(avc, MAPS));
        assertEquals(-1, BarNativeScreens.viewBottom(null, CAMERA));
        assertEquals(-1, BarNativeScreens.viewBottom(avc, null));
        // Not the insets lines' "visible=" (Cur insets: ... visible=[0,84][0,104]): the Frames line's.
        assertFalse(avc.contains("visible=[0,84][1920,104]"));
        // A dump without Frames lines (Android 11 and later): its frame.
        String noFrames = avc.replace("        content=[0,84][1920,976] visible=[0,84][1920,976]\n", "");
        assertFalse(noFrames.contains("content=[0,84][1920,976]"));
        assertEquals(1080, BarNativeScreens.viewBottom(noFrames, CAMERA));
    }

    @Test
    public void theAndroid10EmulatorsOwnDumpsMeetAtTheSameRow() {
        // The emulator (Clear M, 104 px band over AOSP's 72 px bar parked at its top), with the camera view stand-in up:
        // BYD's bar from y=976, the view's visible frame to y=976 (its window is the whole panel), our band 104 from 976.
        int top = BarNativeScreens.bydBarTop(TopDumpsTest.fixture("a10-navbar-parked.txt"));
        int bottom = BarNativeScreens.viewBottom(TopDumpsTest.fixture("a10-avc-standin-shown.txt"), CAMERA);
        assertEquals(976, top);
        assertEquals(976, bottom);
        assertEquals(104, BarNativeScreens.meetBand(104, 1080, top, bottom, 72));
        assertEquals("our bar fills all of it", 104, BarNativeScreens.viewBand(104, 1080, top, bottom, 72));
    }

    // ── lv2-cambar: BYD's camera view with our band kept by the overscan, and on a screen that turns ─────────────

    /** BYD's bar hidden by our policy (it sets the hide-navigation flag for every window, the view's included). */
    private static BarNativeScreens.Cover hiddenByPolicy() {
        BarNativeScreens.Cover c = new BarNativeScreens.Cover();
        c.byd(false, T0);
        c.visibility(BarNativeScreens.Cover.HIDE_NAVIGATION, T0);
        return c;
    }

    @Test
    public void aBandOurOverscanStillKeepsIsNeverLeftEmpty() {
        // The owner's photos, 2026-12-19: BYD's camera view laid out above an empty band, nothing of ours in it. BYD's
        // bar was hidden by our policy when the view came up, the band still in force (its writes wait): away left it
        // empty. Ours stays shown in it now; it lies over nothing of the view, which ends at its top.
        assertEquals(BarNativeScreens.MODE_SHOWN, BarNativeScreens.mode(true, false, true, true));
        // Nothing for the launcher to show and nothing of BYD's to cover: away, as before (no plain cover over nothing).
        assertEquals(BarNativeScreens.MODE_AWAY, BarNativeScreens.mode(true, false, true, false));
        // Nothing kept at the bottom (auto-hidden, the band 0; or the screen turned): away, the view has the bottom.
        assertEquals(BarNativeScreens.MODE_AWAY, BarNativeScreens.mode(true, false, false, true));
        // BYD's bar in our band: shown or the cover, whatever is kept.
        assertEquals(BarNativeScreens.MODE_SHOWN, BarNativeScreens.mode(true, true, true, true));
        assertEquals(BarNativeScreens.MODE_COVER, BarNativeScreens.mode(true, true, true, false));
        assertEquals(BarNativeScreens.MODE_SHOWN, BarNativeScreens.mode(true, true, false, true));
        // No hold: nothing changes.
        assertEquals(BarNativeScreens.MODE_NONE, BarNativeScreens.mode(false, false, true, true));
        assertEquals(BarNativeScreens.MODE_NONE, BarNativeScreens.mode(false, true, true, true));
        // The three-way form is the same with nothing kept.
        for (boolean byd : new boolean[] {false, true}) {
            for (boolean draws : new boolean[] {false, true}) {
                assertEquals(BarNativeScreens.mode(true, byd, false, draws), BarNativeScreens.mode(true, byd, draws));
            }
        }
    }

    @Test
    public void onlyABandTheLauncherCanFillCountsAsKept() {
        // Hidden by our policy, the whole band is kept: Glass M 116 on the emulator, Clear M 104 on the Seal.
        assertTrue(BarNativeScreens.reserved(116, 116));
        assertTrue(BarNativeScreens.reserved(104, 104));
        // A projection app's compact band (BYD's bar's 90 px) under a 104 px bar: still one the launcher fits into.
        assertTrue(BarNativeScreens.reserved(90, 104));
        // BYD's bar parked under ours leaves the band less BYD's bar (Seal 14 to 42, emulator 44 to 60): not kept.
        assertFalse(BarNativeScreens.reserved(14, 104));
        assertFalse(BarNativeScreens.reserved(42, 132));
        assertFalse(BarNativeScreens.reserved(44, 116));
        assertFalse(BarNativeScreens.reserved(60, 132));
        // The least share the launcher fits its bar into (BarFit.MIN): 63 of 104.
        assertTrue(BarNativeScreens.reserved(63, 104));
        assertFalse(BarNativeScreens.reserved(62, 104));
        assertFalse(BarNativeScreens.reserved(0, 104));
        assertFalse(BarNativeScreens.reserved(116, 0));
    }

    @Test
    public void theBandAtTheBottomIsOurOverscanThereAndBydsBarAboveIt() {
        // For the screen as it stood when the view came: the band in force, parked (26 + 90), hidden (116 + 0).
        assertEquals(116, BarNativeScreens.bottomBand(26, true, 90));
        assertEquals(116, BarNativeScreens.bottomBand(116, false, 90));
        assertEquals(104, BarNativeScreens.bottomBand(14, true, 90));
        // Turned since: BYD's bar alone at the bottom, or nothing.
        assertEquals(90, BarNativeScreens.bottomBand(0, true, 90));
        assertEquals(0, BarNativeScreens.bottomBand(0, false, 90));
        assertEquals(0, BarNativeScreens.bottomBand(-5, true, -1));
        // Not turned: the shown band as before (the window's, never less than the bottom's).
        assertEquals(BarNativeScreens.shownBand(116, 116, 116), BarNativeScreens.shownBand(116, 116, 116, false));
        assertEquals(BarNativeScreens.shownBand(90, 90, 116), BarNativeScreens.shownBand(90, 90, 116, false));
        assertEquals(BarNativeScreens.shownBand(0, 136, 116), BarNativeScreens.shownBand(0, 136, 116, false));
        // Turned: the bottom's alone, whatever the window had for the other side.
        assertEquals(72, BarNativeScreens.shownBand(116, 72, 116, true));
        assertEquals(116, BarNativeScreens.shownBand(72, 116, 116, true));
        assertEquals(0, BarNativeScreens.shownBand(116, -1, 116, true));
    }

    @Test
    public void openedParkedThenTurnedOurBandCoversOnlyBydsBarAtTheBottom() {
        // The emulator (Glass M, AOSP's 72 px bar parked under a 116 px band: overscan 44 at the natural bottom). The view
        // opened in landscape: ours over BYD's bar and the overscan, 116 px from y=964, where the view's insets end.
        int[] none = new int[4];
        int[] written = BarOverscan.withBand(none, 116 - 72, 0);
        int land = BarNativeScreens.bottomBand(BarOverscan.bandAtBottom(written, none, 0), true, 72);
        assertEquals(116, land);
        assertEquals(116, BarNativeScreens.viewBand(BarNativeScreens.shownBand(116, land, 116, false), 1080, 964, 964,
                72));
        // Turned to 270° with the view up (the write waits): the overscan along the left, BYD's bar alone at the bottom.
        // Before, ours kept 116 px there and covered the view's bottom 44 px above BYD's bar; now BYD's bar's 72.
        int up = BarNativeScreens.bottomBand(BarOverscan.bandAtBottom(written, none, 3), true, 72);
        assertEquals(72, up);
        int shown = BarNativeScreens.shownBand(116, up, 116, true);
        assertEquals(72, BarNativeScreens.viewBand(shown, 1920, -1, -1, 72));
        // Read again where they lie now: BYD's bar and the view's insets both from y=1848, ours from there too.
        assertEquals(72, BarNativeScreens.viewBand(shown, 1920, 1848, 1848, 72));
        // The old way, for the record: the window's band kept, the view's bottom 44 px under ours.
        assertEquals(116, BarNativeScreens.viewBand(BarNativeScreens.shownBand(116, 116, 116), 1920, 976, 976, 72));
        // Turned back: the band as written is at the bottom again.
        int back = BarNativeScreens.bottomBand(BarOverscan.bandAtBottom(written, none, 0), true, 72);
        assertEquals(116, BarNativeScreens.viewBand(BarNativeScreens.shownBand(72, back, 116, false), 1080, 964, 964,
                72));
        // The Seal (Clear M 104 over BYD's 90 px bar, overscan 14): BYD's bar's 90 at the bottom once turned, at any
        // size the launcher fits its bar into (S 92, M 104, L 119 Clear; Glass up to 132).
        for (int band : new int[] {92, 104, 119, 102, 116, 132}) {
            int[] seal = BarOverscan.withBand(none, band - 90, 0);
            int turned = BarNativeScreens.bottomBand(BarOverscan.bandAtBottom(seal, none, 3), true, 90);
            assertEquals("band " + band, 90, BarNativeScreens.viewBand(
                    BarNativeScreens.shownBand(band, turned, band, true), 1920, 1830, 1830, 90));
            assertTrue("band " + band, 90 >= band * BarNativeScreens.LEAST_SHARE);
        }
    }

    @Test
    public void openedWithBydsBarHiddenOurBarFillsTheBandTheOverscanKeeps() {
        // The emulator, reproduced: an app that hides the navigation bar itself has BYD's bar hidden by our policy, the
        // 116 px band in force (overscan 116 at the natural bottom); the camera view comes up over it.
        BarNativeScreens.Hold h = new BarNativeScreens.Hold();
        BarNativeScreens.Cover c = hiddenByPolicy();
        int[] none = new int[4];
        int[] written = BarOverscan.withBand(none, 116, 0);
        h.update(reasons(false, CAMERA, null), T0);
        boolean kept = BarNativeScreens.reserved(BarOverscan.bandAtBottom(written, none, 0), 116);
        assertTrue(kept);
        // Before: away, the view's insets ending at y=964 above an empty band. Now: ours shown in it, 116 px from 964.
        assertEquals(BarNativeScreens.MODE_AWAY, mode(h, c, true, T0 + OUT));
        assertEquals(BarNativeScreens.MODE_SHOWN, BarNativeScreens.mode(h.held(), c.bydShows(T0 + OUT), kept, true));
        int bottom = BarNativeScreens.bottomBand(BarOverscan.bandAtBottom(written, none, 0), c.bydShows(T0 + OUT), 72);
        assertEquals(116, bottom);
        assertEquals(116, BarNativeScreens.viewBand(BarNativeScreens.shownBand(116, bottom, 116, false), 1080, -1, 964,
                72));
        // No plain cover under ours (BYD's bar isn't in the band); in R, taps held off as ever.
        assertFalse(c.wanted(true, T0 + OUT));
        assertTrue(BarNativeScreens.swallows(BarNativeScreens.MODE_SHOWN, true));
        assertTrue(BarNativeScreens.touchable(BarNativeScreens.MODE_SHOWN, false));
        // Turned to 270°: the band along the left, nothing kept at the bottom and BYD's bar hidden: away, and the view
        // reaches the bottom. Turned back: shown in the band again.
        boolean keptUp = BarNativeScreens.reserved(BarOverscan.bandAtBottom(written, none, 3), 116);
        assertFalse(keptUp);
        assertEquals(BarNativeScreens.MODE_AWAY, BarNativeScreens.mode(h.held(), c.bydShows(T0 + 5_000), keptUp, true));
        assertEquals(BarNativeScreens.MODE_SHOWN, BarNativeScreens.mode(h.held(), c.bydShows(T0 + 9_000), kept, true));
        // Upright when the band was written (the owner's portrait photo: overscan on the natural right at 270°): kept.
        int[] upright = BarOverscan.withBand(none, 104, 3);
        assertTrue(BarNativeScreens.reserved(BarOverscan.bandAtBottom(upright, none, 3), 104));
        // BYD shows its bar over the view anyway, laid out above our band (the owner's landscape photo): read shown, a
        // whole bar above ours, it is covered whole, so the view meets one bar of ours, nothing empty under it.
        assertEquals(104 + 90, BarNativeScreens.viewBand(BarNativeScreens.shownBand(104, 104, 104, false), 1080,
                1080 - 104 - 90, 1080 - 104 - 90, 90));
    }

    @Test
    public void theLineAtTheHoldsEndSaysWhatOurBarDid() {
        int shown = 1 << BarNativeScreens.MODE_SHOWN;
        int away = 1 << BarNativeScreens.MODE_AWAY;
        int cover = 1 << BarNativeScreens.MODE_COVER;
        assertEquals("shown", BarNativeScreens.modesSeen(shown, 0));
        assertEquals("shown, away", BarNativeScreens.modesSeen(shown | away, 0));
        assertEquals("shown, cover; 1 tap held off in R", BarNativeScreens.modesSeen(shown | cover, 1));
        assertEquals("away; 3 taps held off in R", BarNativeScreens.modesSeen(away, 3));
        assertEquals("no bar", BarNativeScreens.modesSeen(0, 0));
    }
}
