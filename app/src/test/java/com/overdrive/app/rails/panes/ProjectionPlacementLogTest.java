package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.ProjectionApps;
import com.overdrive.rails.panes.PaneFit;
import com.overdrive.rails.panes.PanesContract;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.junit.Test;

/** projpane-diag: the receivers' placement lines and the pane's geometry copied into our log, capped and impersonal. */
public class ProjectionPlacementLogTest {
    /** BYD's Android Auto receiver, read by its tags. */
    private static final String BYD = String.join("\n",
            "--------- beginning of main",
            "12-09 17:01:02.100 D/AAPService(  812): Transport connected projectionMode：1,emulatedWidth:1920,emulatedHeight:906,naviBarHeight:90,statusBarHeight:84",
            "12-09 17:01:02.300 I/AHU.VIDEO(  812): surfaceChanged, layout changed false",
            "12-09 17:01:02.301 I/AHU.VIDEO(  812): surfaceChanged, format: 4;width=1920;height=906",
            "12-09 17:01:02.305 D/AHU.VIDEO(  812): updateSurface surface:Surface(name=null)/@0x6b2f1a,width=1920;height=906",
            "12-09 17:01:02.310 D/AHU.VIDEO(  812): Surface Rect(0, 0 - 1920, 906) becomes Rect(0, -87 - 1920, 993) for video Rect(0, 0 - 1920, 1080),viewport.height():1080,viewport.top:-87",
            "12-09 17:01:02.311 D/AHU.VIDEO(  812): layout margin lest:0,top:84,right:0,bottom:90",
            "12-09 17:01:02.900 I/AHU.VIDEO(  812): Received frame when shutting down, ignoring.",
            "12-09 17:01:03.000 D/AHU.VIDEO(  812): Configure codec: frame Rect(0, 0 - 1920, 1080)");

    private static final String GAL_CONFIG = "video config 0: codec 1920x1080 margins 0x174 density 240";

    /** Google's receiver's own process: tags not known here, a native and a framework line, and noise. */
    private static final String SINK = String.join("\n",
            "12-12 11:47:01.880 D/AAPService( 4321): Transport connected projectionMode：1,emulatedWidth:1920,emulatedHeight:906,naviBarHeight:90,statusBarHeight:84",
            "12-12 11:47:01.900 I/GalReceiver( 4321): " + GAL_CONFIG,
            "12-12 11:47:01.950 I/CarService( 4321): phone connected over USB",
            "12-12 11:47:02.070 D/AHU.VIDEO( 4321): Surface Rect(0, 0 - 1920, 1080) becomes Rect(0, -87 - 1920, 1167) for video Rect(0, 0 - 1920, 1080)",
            "12-12 11:47:02.080 I/AHU.VIDEO( 4321): surfaceChanged, format: 4;width=1920;height=1080",
            "12-12 11:47:02.090 D/MediaCodec( 4321): [c2.qti.avc.decoder] configured video/avc 1920x1080 on surface 0x7a1b2c3d4e",
            "12-12 11:47:02.100 W/Choreographer( 4321): Skipped 31 frames!  The application may be doing too much work on its main thread.");

    /** Lines about the video's size that also name a phone, a person, an account or a place: none may be copied. */
    private static final String PERSONAL = String.join("\n",
            "12-12 11:47:02.000 I/AHU.BT_CONNECTION( 4321): Pixel 8 Pro, video 1920x1080",
            "12-12 11:47:02.001 D/AAWService( 4321): phone name Sam's Pixel, display 1920x1080",
            "12-12 11:47:02.002 D/GalReceiver( 4321): connected to Galaxy S24 Ultra, video 1920x1080",
            "12-12 11:47:02.002 D/GalReceiver( 4321): Pixel 8 Pro video 1920x1080",
            "12-12 11:47:02.002 D/GalReceiver( 4321): Sam's iPhone video 1920x1080",
            "12-12 11:47:02.003 D/GalReceiver( 4321): device 02:1A:2B:3C:4D:5E video 1920x1080",
            "12-12 11:47:02.004 D/GalReceiver( 4321): signed in as driver.one@example.com, video 1920x1080",
            "12-12 11:47:02.005 D/GalReceiver( 4321): accountId 109876543210987654321 video 1920x1080",
            "12-12 11:47:02.006 D/GalReceiver( 4321): ssid OverDriveAP psk hunter22 video 1920x1080",
            "12-12 11:47:02.007 D/AHU.NAVIGATION( 4321): Turn left onto Main Street, image width=256 height=256",
            "12-12 11:47:02.008 D/GalReceiver( 4321): at lat 12.3456 lng 65.4321, display 1920x1080",
            "12-12 11:47:02.009 D/AAPService( 4321): mPhoneBtAddr:02:1A********4D:5E video 1920x1080",
            "12-12 11:47:02.010 D/GalReceiver( 4321): incoming +1 555 010 4477, video 1920x1080",
            "12-12 11:47:02.011 D/GalReceiver( 4321): now playing song Blue by artist Some Band, art 512x512");

    private static final ProjectionPlacementLog.Geometry GEOMETRY = new ProjectionPlacementLog.Geometry(7, 1920, 1080,
            240, 1150, 700, true, PaneFit.MODE_AUTO, PaneFit.KIND_SCALED, PanesContract.STATE_UNRESIZEABLE);

    private static final String WINDOW_10 = String.join("\n",
            "WINDOW MANAGER WINDOWS (dumpsys window windows)",
            "  Window #0 Window{8a4c3e1 u0 com.google.android.projection.sink/com.google.android.projection.sink.ui.AAPVideoActivity}:",
            "    mDisplayId=7 stackId=23 mSession=Session{3c9e2a7 4321:1000} mClient=android.os.BinderProxy@7f0d3a2",
            "    mOwnerUid=1000 mShowToOwnerOnly=true package=com.google.android.projection.sink appop=NONE",
            "    mAttrs={(0,0)(fillxfill) sim={adjust=pan} ty=BASE_APPLICATION fmt=TRANSPARENT wanim=0x10302fe",
            "      fl=LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SPLIT_TOUCH HARDWARE_ACCELERATED}",
            "    Requested w=1920 h=1080 mLayoutSeq=1024",
            "    mFullConfiguration={1.0 ?mcc?mnc [en_US] ldltr sw720dp w1280dp h720dp 240dpi lrg long land finger "
                    + "-keyb/v/h -nav/h winConfig={ mBounds=Rect(0, 0 - 1920, 1080) mAppBounds=Rect(0, 0 - 1920, 1080) "
                    + "mWindowingMode=fullscreen mDisplayWindowingMode=fullscreen mActivityType=standard "
                    + "mAlwaysOnTop=undefined mRotation=ROTATION_0} s.6}",
            "    mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false",
            "    Frames: containing=[0,0][1920,1080] parent=[0,0][1920,1080]",
            "        display=[0,0][1920,1080] overscan=[0,0][1920,1080]",
            "    mFrame=[0,0][1920,1080] last=[0,0][1920,1080]");

    @Test
    public void keepsBydsPlacementLines() {
        List<String> lines = ProjectionPlacementLog.select(BYD, null);
        assertEquals(6, lines.size());
        assertTrue(lines.get(0).contains("emulatedHeight:906"));
        // The surface's name says nothing and would read as a name: it goes, the line stays
        assertTrue(lines.get(2),
                lines.get(2).endsWith("updateSurface surface:Surface(…)/@0x6b2f1a,width=1920;height=906"));
        assertTrue(lines.get(3).contains("becomes Rect(0, -87 - 1920, 993)"));
        assertTrue(lines.get(4).contains("layout margin"));
        assertTrue(lines.get(5).contains("Configure codec"));
    }

    @Test
    public void readsTheReceiversOwnLines() {
        List<String> lines = ProjectionPlacementLog.select(null, SINK);
        assertEquals(5, lines.size());
        assertTrue(lines.get(0).contains("emulatedWidth:1920"));
        assertTrue(lines.get(1).endsWith("I/GalReceiver( 4321): " + GAL_CONFIG));
        assertTrue(lines.get(4), lines.get(4).endsWith("configured video/avc 1920x1080 on surface <id>"));
    }

    @Test
    public void onlyLinesAboutTheVideosSizeOrPlace() {
        assertTrue(ProjectionPlacementLog.placement("layout margin lest:0,top:84,right:0,bottom:90"));
        assertTrue(ProjectionPlacementLog.placement("statusBarHeight:84"));
        assertTrue(ProjectionPlacementLog.placement("Display device added: 1920 x 1080"));
        assertTrue(ProjectionPlacementLog.placement("Transport connected, renderFrame=Rect(0, 0 - 1920, 906)"));
        assertFalse(ProjectionPlacementLog.placement("surfaceChanged, layout changed false"));
        assertFalse(ProjectionPlacementLog.placement("Received frame when shutting down, ignoring."));
        assertFalse(ProjectionPlacementLog.placement("onVideoFocusRequest focus=1;reason=0"));
        // an object hash's digits are not a number
        assertFalse(ProjectionPlacementLog.placement("codecShouldBeRunning mState=2;mSurface=Surface@6b2f1a42"));
        assertFalse(ProjectionPlacementLog.placement("Skipped 31 frames!"));
    }

    @Test
    public void neverCopiesPersonalLines() {
        for (String raw : PERSONAL.split("\n")) {
            String msg = raw.substring(raw.indexOf("): ") + 3);
            // each is about the video's size, so it is the personal data that keeps it out
            assertTrue(msg, ProjectionPlacementLog.placement(msg));
        }
        assertTrue(ProjectionPlacementLog.select(null, PERSONAL).isEmpty());
        assertTrue(ProjectionPlacementLog.select(PERSONAL, null).isEmpty());
        List<String> lines = ProjectionPlacementLog.select(null, PERSONAL + "\n" + SINK);
        assertEquals(5, lines.size());
        String all = String.join("\n", lines).toLowerCase(Locale.ROOT);
        for (String s : new String[] {"pixel", "galaxy", "iphone", "sam's", "02:1a", "example.com", "1098765",
                "overdriveap", "hunter22", "main street", "65.4321", "4477", "some band"}) {
            assertFalse(s, all.contains(s));
        }
    }

    @Test
    public void replacesAddressesAndIds() {
        String dump = String.join("\n",
                "12-12 11:47:03.000 D/GalReceiver( 4321): stream 192.168.43.1:30515 video 1920x1080",
                "12-12 11:47:03.001 D/GalReceiver( 4321): peer fe80::1a2b:3c4d:5e6f video 1920x1080",
                "12-12 11:47:03.002 D/GalReceiver( 4321): config https://example.net/aa?x=1 video 1920x1080",
                "12-12 11:47:03.003 D/GalReceiver( 4321): session 123e4567-e89b-12d3-a456-42661417a0b0 video 1920x1080",
                "12-12 11:47:03.004 D/GalReceiver( 4321): instance 9f3a7c21d4 codec 1280x720 bitrate 8000000");
        List<String> lines = ProjectionPlacementLog.select(null, dump);
        assertEquals(5, lines.size());
        assertEquals("12-12 11:47:03.000 D/GalReceiver( 4321): stream <addr> video 1920x1080", lines.get(0));
        assertEquals("12-12 11:47:03.001 D/GalReceiver( 4321): peer <addr> video 1920x1080", lines.get(1));
        assertEquals("12-12 11:47:03.002 D/GalReceiver( 4321): config <addr> video 1920x1080", lines.get(2));
        assertEquals("12-12 11:47:03.003 D/GalReceiver( 4321): session <id> video 1920x1080", lines.get(3));
        assertEquals("12-12 11:47:03.004 D/GalReceiver( 4321): instance <id> codec 1280x720 bitrate <id>",
                lines.get(4));
    }

    @Test
    public void capsTheLinesAndTheirCharacters() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 100; i++) b.append(line(i, "Surface " + word(i) + " width=1920 height=1080")).append('\n');
        List<String> lines = ProjectionPlacementLog.select(null, b.toString());
        assertEquals(ProjectionPlacementLog.MAX_LINES, lines.size());
        assertTrue(lines.get(0).contains(word(60) + " "));
        assertTrue(lines.get(lines.size() - 1).contains(word(99) + " "));

        b.setLength(0);
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < 300; i++) pad.append('y');
        for (int i = 0; i < 100; i++) b.append(line(i, "Surface " + word(i) + " width=1920 " + pad)).append('\n');
        lines = ProjectionPlacementLog.select(null, b.toString());
        int chars = 0;
        for (String l : lines) {
            assertEquals(ProjectionPlacementLog.MAX_LINE + 1, l.length());
            assertTrue(l.endsWith("…"));
            chars += l.length();
        }
        assertTrue(chars <= ProjectionPlacementLog.MAX_CHARS);
        assertEquals(ProjectionPlacementLog.MAX_CHARS / (ProjectionPlacementLog.MAX_LINE + 1), lines.size());
        assertTrue(lines.get(lines.size() - 1).contains(word(99) + " "));
    }

    @Test
    public void aLinePerFrameCrowdsOutNothing() {
        StringBuilder b = new StringBuilder(line(0, "Configure codec: frame Rect(0, 0 - 1920, 1080)")).append('\n');
        for (int i = 1; i < 500; i++) b.append(line(i, "video frame " + i + " decoded 1920x1080")).append('\n');
        List<String> lines = ProjectionPlacementLog.select(null, b.toString());
        assertEquals(1 + ProjectionPlacementLog.MAX_SAME, lines.size());
        assertTrue(lines.get(0).contains("Configure codec"));
        assertTrue(lines.get(lines.size() - 1).contains("video frame 499 "));
    }

    @Test
    public void bothReadsMergeOnceInTimeOrder() {
        // BYD's receiver (pid 812) by its tags, with Google's (pid 4321) by both reads
        String tags = String.join("\n", BYD,
                "12-12 11:47:01.880 D/AAPService( 4321): Transport connected projectionMode：1,emulatedWidth:1920,emulatedHeight:906,naviBarHeight:90,statusBarHeight:84",
                "12-12 11:47:02.080 I/AHU.VIDEO( 4321): surfaceChanged, format: 4;width=1920;height=1080");
        List<String> lines = ProjectionPlacementLog.select(tags, SINK);
        assertEquals(6 + 5, lines.size());
        for (int i = 1; i < lines.size(); i++) {
            assertTrue(lines.get(i), lines.get(i - 1).substring(0, 18).compareTo(lines.get(i).substring(0, 18)) <= 0);
        }
        int surfaceChanged = 0;
        for (String l : lines) if (l.contains("( 4321): surfaceChanged")) surfaceChanged++;
        assertEquals(1, surfaceChanged);
    }

    @Test
    public void pidUnknownStillReadsBydsTags() {
        FakeDevice d = new FakeDevice();
        d.tags = BYD;
        d.window = WINDOW_10;
        List<String> out = ProjectionPlacementLog.report("left", ProjectionApps.ANDROID_AUTO_SINK, "4 s in", GEOMETRY,
                d);
        for (String c : d.commands) assertFalse(c, c.contains("--pid"));
        assertTrue(d.commands.contains("logcat -d -v time -s AHU.VIDEO:V AAPService:V AAPVideoActivity:V"));
        assertEquals("Pane left: Android Auto placement 4 s in: display 1920x1080@240, tile 1150x700, fixed size, "
                + "fit auto/scaled, unresizeable; window 1920x1080 at 0,0 (requested 1920x1080, app bounds 1920x1080 "
                + "at 0,0)", out.get(0));
        assertEquals("Pane left:   com.google.android.projection.sink, pid unknown (BYD's tags only): "
                + "6 placement lines", out.get(1));
        List<String> byd = ProjectionPlacementLog.select(BYD, null);
        assertEquals(byd.size() + 2, out.size());
        for (int i = 0; i < byd.size(); i++) assertEquals("Pane left:   " + byd.get(i), out.get(i + 2));
    }

    @Test
    public void pidKnownReadsItsOwnProcess() {
        FakeDevice d = new FakeDevice();
        d.pid = 4321;
        d.own = SINK;
        d.tags = "";
        d.window = WINDOW_10;
        List<String> out = ProjectionPlacementLog.report("left", ProjectionApps.ANDROID_AUTO_SINK, "15 s in", GEOMETRY,
                d);
        assertTrue(d.commands.contains("windows com.google.android.projection.sink/"
                + "com.google.android.projection.sink.ui.AAPVideoActivity"));
        assertTrue(d.commands.contains("logcat -d -v time --pid=4321 -t " + ProjectionPlacementLog.PID_TAIL));
        assertEquals("Pane left:   com.google.android.projection.sink pid 4321: 5 placement lines", out.get(1));
        assertEquals(7, out.size());
        assertTrue(out.get(3).endsWith("I/GalReceiver( 4321): " + GAL_CONFIG));
    }

    @Test
    public void carPlayKeepsItsPanelHeight() {
        FakeDevice d = new FakeDevice();
        d.pid = 2345;
        d.prop = "906\n";
        d.own = "12-12 11:50:00.000 D/CPT.VIDEO( 2345): updateSurface width=1920;height=906";
        List<String> out = ProjectionPlacementLog.report("right", ProjectionApps.CARPLAY, "4 s in", GEOMETRY, d);
        assertTrue(out.get(0), out.get(0).startsWith("Pane right: CarPlay placement 4 s in: display 1920x1080@240, "
                + "tile 1150x700, fixed size, fit auto/scaled, unresizeable, sys.carplay.real_height=906; "
                + "window unreadable"));
        for (String c : d.commands) assertFalse(c, c.contains(" -s "));
        assertEquals("Pane right:   com.byd.carplay.ui pid 2345: 1 placement line", out.get(1));
        assertEquals("Pane right:   12-12 11:50:00.000 D/CPT.VIDEO( 2345): updateSurface width=1920;height=906",
                out.get(2));
    }

    @Test
    public void diLink5sCarPlayNamesItsScreenAndReadsOnlyItsOwnProcess() {
        FakeDevice d = new FakeDevice();
        d.pid = 3456;
        d.own = "12-14 20:01:17.000 D/CarPlayVideo( 3456): surface 1920x1080";
        List<String> out = ProjectionPlacementLog.report("left", ProjectionApps.CARPLAY_DILINK5,
                "com.ts.carplay.app.VideoActivity", "4 s in", GEOMETRY, d);
        assertEquals("Pane left: CarPlay placement 4 s in: display 1920x1080@240, tile 1150x700, fixed size, "
                + "fit auto/scaled, unresizeable; screen com.ts.carplay.app.VideoActivity; window unreadable", out.get(0));
        // Not BYD's CarPlay or Android Auto: no BYD property, no BYD tags
        for (String c : d.commands) {
            assertFalse(c, c.startsWith("getprop "));
            assertFalse(c, c.contains(" -s "));
        }
        assertTrue(d.commands.contains("windows com.ts.carplay.app/com.ts.carplay.app.VideoActivity"));
        assertEquals("Pane left:   com.ts.carplay.app pid 3456: 1 placement line", out.get(1));
        assertEquals("Pane left:   12-14 20:01:17.000 D/CarPlayVideo( 3456): surface 1920x1080", out.get(2));
        // Its screen not named: its windows by package, and the line says so
        FakeDevice e = new FakeDevice();
        List<String> unnamed = ProjectionPlacementLog.report("left", ProjectionApps.CARPLAY_DILINK5, "4 s in", GEOMETRY, e);
        assertTrue(unnamed.get(0), unnamed.get(0).endsWith("; screen unknown; window unreadable"));
        assertTrue(e.commands.contains("windows com.ts.carplay.app"));
        assertEquals("Pane left:   com.ts.carplay.app, pid unknown: no placement lines", unnamed.get(1));
        // A receiver whose screen is known isn't named again
        FakeDevice f = new FakeDevice();
        List<String> known = ProjectionPlacementLog.report("left", ProjectionApps.ANDROID_AUTO_DILINK5,
                "com.ts.androidauto.app.display.AapActivity", "4 s in", GEOMETRY, f);
        assertFalse(known.get(0), known.get(0).contains("; screen "));
        assertTrue(f.commands.contains("windows com.ts.androidauto.app/com.ts.androidauto.app.display.AapActivity"));
    }

    @Test
    public void unreadableLogcatIsSaid() {
        FakeDevice d = new FakeDevice();
        d.pid = 4321;
        List<String> out = ProjectionPlacementLog.report("left", ProjectionApps.ANDROID_AUTO, "4 s in", GEOMETRY, d);
        assertEquals("Pane left:   com.byd.androidauto pid 4321 (its logcat unreadable) (BYD's tags unreadable): "
                + "no placement lines", out.get(1));
        assertEquals(2, out.size());
    }

    @Test
    public void theWindowAndroidMadeOfTheReceiver() {
        assertEquals("1920x1080 at 0,0 (requested 1920x1080, app bounds 1920x1080 at 0,0)",
                ProjectionPlacementLog.windowSize(WINDOW_10, 7));
        // Android 12: one "Frames:" line
        String twelve = String.join("\n",
                "  Window #3 Window{5e6f7a8 u0 com.google.android.projection.sink/com.google.android.projection.sink.ui.AAPVideoActivity}:",
                "    mDisplayId=9 rootTaskId=31 mSession=Session{a1b2c3 4321:u0a10123} mClient=android.os.BinderProxy@d4e5f6",
                "    Requested w=1920 h=1080 mLayoutSeq=311",
                "    mFullConfiguration={1.0 ?mcc?mnc [en_US] winConfig={ mBounds=Rect(0, 0 - 1920, 1080) "
                        + "mAppBounds=Rect(0, 0 - 1920, 1080) mMaxBounds=Rect(0, 0 - 1920, 1080) "
                        + "mRotation=ROTATION_0} s.4}",
                "    Frames: parent=[0,0][1920,1080] display=[0,0][1920,1080] frame=[0,0][1920,1080] last=[0,0][1920,1080]");
        assertEquals("1920x1080 at 0,0 (requested 1920x1080, app bounds 1920x1080 at 0,0)",
                ProjectionPlacementLog.windowSize(twelve, 9));
        // kept at its first size (size compatibility), scaled into the display
        String compat = String.join("\n",
                "  Window #0 Window{1b2c3d4 u0 com.byd.androidauto/com.google.android.projection.sink.ui.AAPVideoActivity}:",
                "    mDisplayId=7 stackId=24",
                "    Requested w=1920 h=1440 mLayoutSeq=88",
                "    mFullConfiguration={1.0 winConfig={ mBounds=Rect(240, 0 - 1680, 1080) mAppBounds=Rect(240, 0 - 1680, 1080)}}",
                "    mCompatFrame=[0,0][1920,1440]",
                "    mFrame=[240,0][1680,1080] last=[240,0][1680,1080]",
                "    mGlobalScale=0.75 mInvGlobalScale=1.3333334");
        assertEquals("1440x1080 at 240,0 (requested 1920x1440, app bounds 1440x1080 at 240,0, size compat 1920x1440 at "
                + "0,0, scale 0.75)", ProjectionPlacementLog.windowSize(compat, 7));
    }

    @Test
    public void theWindowOnThisDisplayOnly() {
        String two = String.join("\n",
                "  Window #0 Window{aaaa111 u0 com.byd.androidauto/com.google.android.projection.sink.ui.AAPVideoActivity}:",
                "    mDisplayId=0 stackId=2",
                "    mFrame=[0,0][1920,1080] last=[0,0][1920,1080]",
                "  Window #1 Window{bbbb222 u0 com.byd.androidauto/com.google.android.projection.sink.ui.AAPVideoActivity}:",
                "    mDisplayId=12 stackId=40",
                "    mFrame=[0,84][1920,990] last=[0,84][1920,990]");
        assertEquals("1920x906 at 0,84", ProjectionPlacementLog.windowSize(two, 12));
        assertEquals("not on this display (on display 0)", ProjectionPlacementLog.windowSize(two, 5));
        assertNull(ProjectionPlacementLog.windowSize("Bad window command, or no windows match: x", 7));
        assertNull(ProjectionPlacementLog.windowSize(null, 7));
    }

    @Test
    public void theGeometryLine() {
        assertEquals("1920x1080@240, tile 1150x700, fixed size, fit auto/scaled, unresizeable", GEOMETRY.toString());
        assertEquals("960x540@160, tile 960x540, fit unset/fill, reduced, parked",
                new ProjectionPlacementLog.Geometry(3, 960, 540, 160, 960, 540, false, PaneFit.MODE_UNSET,
                        PaneFit.KIND_FILL, PanesContract.STATE_REDUCED | PanesContract.STATE_PARKED
                                | PanesContract.STATE_FOCUSED).toString());
    }

    @Test
    public void pidofsOutput() {
        assertEquals(812, PaneTasks.firstPid("812\n"));
        assertEquals(812, PaneTasks.firstPid("812 1043\n"));
        assertEquals(-1, PaneTasks.firstPid(""));
        assertEquals(-1, PaneTasks.firstPid(null));
        assertEquals(-1, PaneTasks.firstPid("pidof: not found"));
        assertEquals(-1, PaneTasks.firstPid("0"));
        assertEquals(-1, PaneTasks.firstPid("12345678901"));
        assertEquals(-1, PaneTasks.firstPid("812x"));
    }

    @Test
    public void nothingFromNothing() {
        assertTrue(ProjectionPlacementLog.select(null, null).isEmpty());
        assertTrue(ProjectionPlacementLog.select("", "").isEmpty());
        assertTrue(ProjectionPlacementLog.select("not a logcat line width=1920", null).isEmpty());
    }

    /** A "-v time" line of AHU.VIDEO, i seconds in. */
    private static String line(int i, String msg) {
        return String.format(Locale.ROOT, "12-12 11:%02d:%02d.000 D/AHU.VIDEO( 4321): %s", i / 60, i % 60, msg);
    }

    /** A word of its own for i (so no two lines have one shape). */
    private static String word(int i) {
        return "q" + (char) ('a' + i / 26) + (char) ('a' + i % 26);
    }

    private static final class FakeDevice implements ProjectionPlacementLog.Device {
        final List<String> commands = new ArrayList<>();
        int pid = -1;
        String tags;
        String own;
        String window;
        String prop;

        @Override
        public String run(long timeoutMs, String... cmd) {
            assertTrue(timeoutMs <= 3_000L);
            String c = String.join(" ", cmd);
            commands.add(c);
            if (c.startsWith("getprop ")) return prop;
            if (c.contains("--pid=")) return own;
            if (c.contains(" -s ")) return tags;
            return null;
        }

        @Override
        public int pidOf(String pkg) {
            commands.add("pidOf " + pkg);
            return pid;
        }

        @Override
        public String windows(String name) {
            commands.add("windows " + name);
            return window;
        }
    }
}
