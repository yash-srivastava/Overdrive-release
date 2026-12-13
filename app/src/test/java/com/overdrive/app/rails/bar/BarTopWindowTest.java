package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The window manager's dump, read down to display 0's top fullscreen window (Android 10 and Android 9 layouts). */
public class BarTopWindowTest {

    private static BarSystem.TopWindow read(int displayId, boolean bySection, String dump) {
        BarSystem.TopWindowLines lines = new BarSystem.TopWindowLines(displayId, bySection);
        for (String line : dump.split("\n")) {
            if (lines.feed(line)) break;
        }
        return lines.result();
    }

    private static final String ANDROID_10 = ""
            + "WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)\n"
            + "  Display: mDisplayId=0\n"
            + "    init=1920x1080 240dpi cur=1920x1080 app=1920x920 rng=1080x1004-1920x1844\n"
            + "  DisplayPolicy    mCarDockEnablesAccelerometer=true mDeskDockEnablesAccelerometer=true\n"
            + "    mLastSystemUiFlags=0x8008 mResettingSystemUiFlags=0x0 mForceClearedSystemUiFlags=0x0\n"
            + "    mTopFullscreenOpaqueOrDimmingWindowState=Window{9 u0 com.other/com.other.Main}\n"
            + "    mTopFullscreenOpaqueWindowState=Window{f2fedf4 u0 com.overdrive.fstest/com.overdrive.fstest.Main}\n"
            + "    mTopIsFullscreen=true    mForceStatusBar=false mForceStatusBarFromKeyguard=false\n"
            + "  Display: mDisplayId=1\n"
            + "    mTopFullscreenOpaqueWindowState=Window{1 u0 com.cluster/com.cluster.Main}\n"
            + "    mTopIsFullscreen=false    mForceStatusBar=false\n";

    @Test
    public void android10ReadsDisplayZerosOwnPolicy() {
        BarSystem.TopWindow t = read(0, true, ANDROID_10);
        assertTrue(t.fullscreen);
        assertEquals("com.overdrive.fstest", t.pkg);
    }

    @Test
    public void android10ReadsAnotherDisplayOnlyInItsSection() {
        BarSystem.TopWindow t = read(1, true, ANDROID_10);
        assertFalse(t.fullscreen);
        assertEquals("com.cluster", t.pkg);
        assertNull(read(10, true, ANDROID_10));
    }

    /** Android 13 as an app starts cold: its splash is the top window first (excerpts of display 0's policy). */
    @Test
    public void android13Splash_isTheStartingAppsNotItsOwnWindow() {
        String splash = "  Display: mDisplayId=0 rootTasks=5\n"
                + "    mTopFullscreenOpaqueWindowState=Window{5144c81 u0 Splash Screen com.overdrive.fstest}\n"
                + "    mTopIsFullscreen=true\n";
        BarSystem.TopWindow t = read(0, true, splash);
        assertNull("not the app's own window", t.pkg);
        assertEquals("com.overdrive.fstest", t.starting);
        BarSystem.TopWindow exiting = read(0, true, splash.replace("fstest}", "fstest EXITING}"));
        assertEquals("com.overdrive.fstest", exiting.starting);
        BarSystem.TopWindow own = read(0, true, "  Display: mDisplayId=0\n"
                + "    mTopFullscreenOpaqueWindowState=Window{7191a86 u0 com.overdrive.fstest/com.overdrive.fstest.Main}\n"
                + "    mTopIsFullscreen=true\n");
        assertEquals("com.overdrive.fstest", own.pkg);
        assertNull(own.starting);
        assertNull(BarSystem.startingPackage("Window{1 u0 SnapshotStartingWindow for taskId=12}"));
        assertNull(BarSystem.startingPackage("null"));
    }

    @Test
    public void notFullscreenAndNoWindow() {
        String dump = "  Display: mDisplayId=0\n    mTopFullscreenOpaqueWindowState=null\n    mTopIsFullscreen=false\n";
        BarSystem.TopWindow t = read(0, true, dump);
        assertFalse(t.fullscreen);
        assertNull(t.pkg);
    }

    @Test
    public void android9PolicySectionHasNoHeading() {
        String dump = "WINDOW MANAGER POLICY STATE (dumpsys window policy)\n"
                + "    mTopFullscreenOpaqueWindowState=Window{5 u0 com.video/com.video.Player}\n"
                + "    mTopIsFullscreen=true mForceStatusBar=false\n";
        BarSystem.TopWindow t = read(0, false, dump);
        assertTrue(t.fullscreen);
        assertEquals("com.video", t.pkg);
    }

    @Test
    public void missingFieldsGiveNothing() {
        assertNull(read(0, true, "  Display: mDisplayId=0\n    init=1920x1080\n"));
    }

    @Test
    public void windowPackageOnlyForActivityWindows() {
        assertEquals("com.example", BarSystem.windowPackage("Window{f2fedf4 u0 com.example/com.example.Main}"));
        assertEquals("com.example", BarSystem.windowPackage("Window{f2fedf4 u10 com.example/.Main}"));
        assertNull(BarSystem.windowPackage("Window{f2fedf4 u0 Splash Screen com.example}"));
        assertNull(BarSystem.windowPackage("Window{f2fedf4 u0 StatusBar}"));
        assertNull(BarSystem.windowPackage("null"));
    }
}
