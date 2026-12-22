package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.BarContract;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** slimband: our band over apps and the home, and what is kept from them ({@link BarBand}). */
public class BarBandTest {
    private static final int V = BarContract.VERSION_SLIM_BAND;
    /** BYD's bar on every DiLink 3 and 4 car logged, and our medium bar: Glass and Clear. */
    private static final int BYD = 90, GLASS = 116, CLEAR = 104;

    /**
     * Where Android 10 ends an app at the bottom of a {@code display} px screen: the window's bottom inset (BYD's bar and
     * the overscan), and the overscan once more for each optional content root that pads by it ({@code roots}: 0 for an
     * ordinary app, 1 for the platform's decor under a transparent status bar, 2 with AppCompat's own).
     */
    private static int appEnds(int display, int bydBar, int overscan, int roots) {
        return display - bydBar - overscan - roots * overscan;
    }

    @Test
    public void aBandKeptWithOverscanLeavesAStripUnderAMapAndNoneIsLeftNow() {
        // As it was (measured on a car, 1920x1080 and 1080x1920): our bar from y=964, the map ended at 912, 52 px black.
        int before = GLASS - BYD;
        assertEquals(912, appEnds(1080, BYD, before, 2));
        assertEquals(1752, appEnds(1920, BYD, before, 2));
        assertEquals(52, (1080 - GLASS) - appEnds(1080, BYD, before, 2));
        // Now nothing is kept beyond BYD's bar, and our bar is as tall: every kind of app ends exactly at it.
        boolean slim = BarBand.slim(V, true, BYD, GLASS);
        int overscan = BarBand.margin(BYD, 0, 1080) - BYD;
        int bar = BarBand.over(slim, false, BYD, GLASS);
        assertEquals(0, overscan);
        for (int roots = 0; roots <= 2; roots++) {
            assertEquals(1080 - bar, appEnds(1080, BYD, overscan, roots));
            assertEquals(1920 - bar, appEnds(1920, BYD, overscan, roots));
        }
    }

    @Test
    public void overAnAppBydsBarsHeightOverOurHomeOurOwn() {
        assertEquals(BYD, BarBand.over(true, false, BYD, GLASS));
        assertEquals(GLASS, BarBand.over(true, true, BYD, GLASS));
        assertEquals(CLEAR, BarBand.over(false, false, BYD, CLEAR));
    }

    @Test
    public void onlyForALauncherThatLaysItsHomeOutForItAndABydBarThatFits() {
        assertTrue(BarBand.slim(V, true, BYD, GLASS));
        assertTrue("the small bar's band may be BYD's bar's height", BarBand.slim(V, true, BYD, BYD));
        assertFalse("an older launcher's home would end under the bar", BarBand.slim(V - 1, true, BYD, GLASS));
        assertFalse("no compact bar to draw", BarBand.slim(V, false, BYD, GLASS));
        assertFalse("BYD's bar unknown, or no navigation bar", BarBand.slim(V, true, 0, GLASS));
        assertFalse("BYD's bar taller than ours", BarBand.slim(V, true, 120, GLASS));
    }

    @Test
    public void anAppsOwnMarginOnlyAdds() {
        assertEquals(BYD, BarBand.margin(BYD, 0, 1080));
        assertEquals(BYD + 20, BarBand.margin(BYD, 20, 1080));
        // Given to close the strip, which is gone: it would hide BYD's bar again and put the app under ours.
        assertEquals(BYD, BarBand.margin(BYD, -18, 1080));
        assertEquals(BYD, BarBand.margin(BYD, -200, 1080));
        assertEquals("a third of the display at most", 360, BarBand.margin(BYD, 400, 1080));
        assertEquals(BYD, BarBand.margin(BYD, 40, 0));
        assertEquals("never less than BYD's bar", BYD, BarBand.margin(BYD, 0, 200));
    }

    @Test
    public void steppedAsideTheHomeKeepsTheBandItIsLaidOutFor() {
        // BYD's camera view up: what is in force stays (its writes wait), and the home hears its own band, not the part
        // of it kept from apps, or it laid out again under the view and once more as the bar came back.
        assertEquals(GLASS, BarNativeScreens.bandWhileAway(true, BarBand.told(true, BYD, GLASS)));
        assertEquals(GLASS, BarNativeScreens.bandWhileAway(true, BarBand.told(false, GLASS, GLASS)));
        assertEquals("over a full-screen app nothing", 0, BarNativeScreens.bandWhileAway(false, BarBand.told(true, BYD, GLASS)));
        assertEquals(0, BarNativeScreens.bandWhileAway(true, BarBand.told(true, 0, GLASS)));
    }

    @Test
    public void overBydsCameraViewOurBarIsBydsFromTheStart() {
        // From our home (its band taller): BYD's bar is all there is at the bottom, so ours never covers the view's rows
        // while the view's edge is still unread, nor after.
        int bottom = BarNativeScreens.bottomBand(0, true, BYD);
        int shown = BarNativeScreens.shownBand(GLASS, bottom, BYD, true);
        assertEquals(BYD, shown);
        assertEquals(BYD, BarNativeScreens.viewBand(shown, 1080, -1, -1, BYD));
        assertEquals(BYD, BarNativeScreens.viewBand(shown, 1080, 990, 990, BYD));
        assertEquals(BYD, BarNativeScreens.viewBand(shown, 1080, 990, 1080, BYD));
    }

    @Test
    public void fromTheHomeToAnAppNothingIsWrittenToDisplayZero() throws IOException {
        // The same is kept in front of both, so only our band's height changes (BYD's bar stays parked under it).
        assertEquals(BarBand.margin(BYD, 0, 1080), BYD);
        String src = read("app/src/main/java/com/overdrive/app/rails/bar/BarHost.java");
        String follow = src.substring(src.indexOf("private void followFront() {"));
        follow = follow.substring(0, follow.indexOf("\n    }\n"));
        int keep = follow.indexOf("if (!parked || autoHidden || marginFor(apps.foreground) != appliedMargin");
        assertTrue(keep >= 0);
        assertTrue(follow.indexOf("cancelPark();") > keep);
        assertTrue(follow.indexOf("layoutBar();") > follow.indexOf("applyByd(\"band for \" + apps.foreground);"));
        // The home is told its own band while it is up, whatever the app in front gets.
        assertTrue(src.contains("BarBand.told(slimBand(), byd != null ? byd.bandInForce : 0, spec.bandPx)) : spec.bandPx) : 0;"));
        assertTrue(src.contains("if (pkg == null || isLauncher(pkg)) return slim ? bydNavPx() : spec.bandPx;"));
    }

    private static String read(String rel) throws IOException {
        for (Path p = Paths.get("").toAbsolutePath(); p != null; p = p.getParent()) {
            if (Files.exists(p.resolve(rel))) return new String(Files.readAllBytes(p.resolve(rel)), StandardCharsets.UTF_8);
        }
        throw new IOException(rel + " not found");
    }
}
