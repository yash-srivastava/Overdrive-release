package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The top band's readings from the window manager's dumps: BYD's status bar's frame, its pull-down's state and BYD's
 * overlays inside the strip. Fixtures are window-block excerpts from the DiLink 3 car dump and the Android 10 and 13
 * emulators; "-synthetic" ones are those blocks edited into a state no dump caught.
 */
public class TopDumpsTest {

    static String fixture(String name) {
        try (InputStream in = TopDumpsTest.class.getResourceAsStream("/topbar/" + name)) {
            if (in == null) throw new AssertionError("missing fixture " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    static void assertFrame(int l, int t, int r, int b, Rect f) {
        assertNotNull("no frame", f);
        assertEquals("[" + l + "," + t + "][" + r + "," + b + "]", TopDumps.describe(f));
    }

    // ── The status bar's frame ───────────────────────────────────────────────────────────────────────────────────

    @Test
    public void dilink3StatusBarWindow_is1920x84() {
        assertFrame(0, 0, 1920, 84, TopDumps.statusBarFrame(fixture("dilink3-windows.txt")));
    }

    @Test
    public void android10StatusBarWindow_isItsBar() {
        assertFrame(0, 0, 1920, 36, TopDumps.statusBarFrame(fixture("a10-statusbar-closed.txt")));
    }

    @Test
    public void android13StatusBarWindow_readsTheFramesLine() {
        assertFrame(0, 0, 1920, 36, TopDumps.statusBarFrame(fixture("a13-windows.txt")));
    }

    @Test
    public void expandedStatusBarWindow_isNoBarFrame() {
        // Android 10 lays the shade and heads-ups out in the status bar's own window: full height is not the bar.
        assertNull(TopDumps.statusBarFrame(fixture("a10-statusbar-open-synthetic.txt")));
        assertNull(TopDumps.statusBarFrame(fixture("a10-statusbar-headsup-synthetic.txt")));
    }

    @Test
    public void noStatusBarWindow_noFrame() {
        assertNull(TopDumps.statusBarFrame(""));
        assertNull(TopDumps.statusBarFrame(fixture("a13-shade-open.txt")));
        assertNull(TopDumps.statusBarFrame("  Window #1 Window{1 u0 StatusBar}:\n    mFrame=[0,0][0,0] last=[0,0][0,0]\n"));
    }

    @Test
    public void android13Insets_are1920x36() {
        assertFrame(0, 0, 1920, 36, TopDumps.insetsStatusBarFrame(fixture("a13-displays.txt")));
    }

    @Test
    public void android10InsetsTopBar_isTheBar() {
        assertFrame(0, 0, 1920, 36, TopDumps.insetsStatusBarFrame(fixture("a10-displays.txt")));
    }

    @Test
    public void dilink3Insets_readDisplayZerosSectionOnly() {
        // Display 4 comes first in the car's dump, with an empty top bar of its own.
        assertFrame(0, 0, 1920, 84, TopDumps.insetsStatusBarFrame(fixture("dilink3-displays.txt")));
    }

    @Test
    public void noInsets_noFrame() {
        assertNull(TopDumps.insetsStatusBarFrame(""));
        assertNull(TopDumps.insetsStatusBarFrame("  Display: mDisplayId=0\n      InsetsSource type=ITYPE_STATUS_BAR"
                + " frame=[0,0][0,0] visible=false\n"));
        assertNull(TopDumps.insetsStatusBarFrame("  Display: mDisplayId=1\n      InsetsSource type=ITYPE_STATUS_BAR"
                + " frame=[0,0][1920,36] visible=true\n"));
    }

    // ── The pull-down ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void bydQsBar_closedThenOpen() {
        assertEquals(TopDumps.PULL_CLOSED, TopDumps.pullDown(fixture("dilink3-windows.txt"), "BydQSBar"));
        assertEquals(TopDumps.PULL_OPEN, TopDumps.pullDown(fixture("dilink3-bydqsbar-open-synthetic.txt"), "BydQSBar"));
    }

    @Test
    public void android10StatusBar_openHeadsUpClosed() {
        assertEquals(TopDumps.PULL_OPEN, TopDumps.pullDown(fixture("a10-statusbar-open-synthetic.txt"), "StatusBar"));
        assertEquals(TopDumps.PULL_HEADS_UP,
                TopDumps.pullDown(fixture("a10-statusbar-headsup-synthetic.txt"), "StatusBar"));
        assertEquals(TopDumps.PULL_CLOSED, TopDumps.pullDown(fixture("a10-statusbar-closed.txt"), "StatusBar"));
        // BYD's own status bar never expands on DiLink 3: closed too.
        assertEquals(TopDumps.PULL_CLOSED, TopDumps.pullDown(fixture("dilink3-windows.txt"), "StatusBar"));
    }

    @Test
    public void android13Shade_openHeadsUpClosed() {
        assertEquals(TopDumps.PULL_OPEN, TopDumps.pullDown(fixture("a13-shade-open.txt"), "NotificationShade"));
        assertEquals(TopDumps.PULL_HEADS_UP,
                TopDumps.pullDown(fixture("a13-shade-headsup-synthetic.txt"), "NotificationShade"));
        assertEquals(TopDumps.PULL_CLOSED, TopDumps.pullDown(fixture("a13-windows.txt"), "NotificationShade"));
    }

    @Test
    public void pullDownReadsOnlyTheNamedWindow() {
        // The StatusBar block in the same dump says nothing about the shade, and a missing window is no pull-down.
        assertEquals(TopDumps.PULL_CLOSED, TopDumps.pullDown(fixture("a13-windows.txt"), "BydQSBar"));
        assertEquals(TopDumps.PULL_CLOSED, TopDumps.pullDown("", "NotificationShade"));
    }

    // ── BYD's overlays ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void voiceAssistantInsideTheStrip_isAnOverlay() {
        Rect band = TopDumps.rect(0, 0, 1920, 84);
        assertTrue(TopDumps.overlayIn(fixture("dilink3-vrassistant-shown-synthetic.txt"), band,
                "com.byd.vrassistant"));
        assertFalse(TopDumps.overlayIn(fixture("dilink3-vrassistant-low-synthetic.txt"), band,
                "com.byd.vrassistant"));
    }

    @Test
    public void hiddenOverlayOrOtherPackage_isNone() {
        Rect band = TopDumps.rect(0, 0, 1920, 84);
        // The car's own dump: the assistant's window exists, hidden (mViewVisibility=0x8, an empty frame).
        assertFalse(TopDumps.overlayIn(fixture("dilink3-windows.txt"), band, "com.byd.vrassistant"));
        assertFalse(TopDumps.overlayIn(fixture("dilink3-vrassistant-shown-synthetic.txt"), band, "com.byd.other"));
        assertFalse(TopDumps.overlayIn("", band, "com.byd.vrassistant"));
    }

    // ── lv2-reverseseam: the bottom bar's readings ───────────────────────────────────────────────────────────────

    @Test
    public void aWindowIsShownWithASurfaceThePolicyDoesntHide() {
        String car = fixture("dilink3-windows.txt");
        // BYD's pull-down with no surface, and its status bar hidden by the policy (the car's own dump): neither.
        assertFalse(TopDumps.block(car, TopDumps.BYD_QS_BAR).shown());
        assertFalse(TopDumps.block(car, TopDumps.STATUS_BAR).shown());
        assertTrue(TopDumps.block(fixture("dilink3-navbar-parked-synthetic.txt"), "NavigationBar0").shown());
        assertFalse(TopDumps.block(fixture("dilink3-navbar-hidden-synthetic.txt"), "NavigationBar0").shown());
        assertTrue(TopDumps.block(car, TopDumps.STATUS_BAR).onDisplay(0));
        assertFalse(TopDumps.block(car, TopDumps.STATUS_BAR).onDisplay(4));
    }

    @Test
    public void theVisibleFrameIsTheFramesLinesNotTheInsets() {
        // Android 10: "content=[0,0][1920,84] visible=[0,0][1920,84]"; the insets line's "visible=[0,0][0,0]" is not it.
        assertFrame(0, 0, 1920, 84, TopDumps.block(fixture("dilink3-windows.txt"), TopDumps.STATUS_BAR).visibleFrame());
        assertFrame(0, 84, 1920, 976, TopDumps.block(fixture("dilink3-avc-shown-synthetic.txt"),
                "com.byd.avc/com.byd.avc.AutoVideoActivity").visibleFrame());
        // Android 13 has no such line.
        for (TopDumps.Block b : TopDumps.blocks(fixture("a13-windows.txt"))) assertNull(b.visibleFrame());
    }
}
