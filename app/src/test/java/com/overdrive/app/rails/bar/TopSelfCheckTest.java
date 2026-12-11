package com.overdrive.app.rails.bar;

import static com.overdrive.app.rails.bar.TopDumpsTest.fixture;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.BarContract;

import org.junit.Test;

/** The top band's self-check: this Android, the status bar's frame, our window's trust, a known pull-down window. */
public class TopSelfCheckTest {

    @Test
    public void sdkSupport_android10To13() {
        assertEquals(BarContract.TOP_SDK, TopSelfCheck.sdkSupport(28));
        for (int sdk = 29; sdk <= 33; sdk++) assertEquals("sdk " + sdk, BarContract.TOP_OK, TopSelfCheck.sdkSupport(sdk));
        assertEquals(BarContract.TOP_SDK, TopSelfCheck.sdkSupport(34));
    }

    @Test
    public void frameCheck_exactlyTheStatusBarsFrame() {
        assertEquals(BarContract.TOP_OK,
                TopSelfCheck.frameCheck(TopDumps.rect(0, 0, 1920, 84), TopDumps.rect(0, 0, 1920, 84)));
        assertEquals(BarContract.TOP_NO_FRAME,
                TopSelfCheck.frameCheck(TopDumps.rect(0, 0, 1920, 84), TopDumps.rect(0, 0, 1920, 85)));
        assertEquals(BarContract.TOP_NO_FRAME,
                TopSelfCheck.frameCheck(TopDumps.rect(0, 0, 1920, 84), TopDumps.rect(1, 0, 1920, 84)));
        assertEquals(BarContract.TOP_NO_FRAME,
                TopSelfCheck.frameCheck(TopDumps.rect(0, 0, 0, 0), TopDumps.rect(0, 0, 0, 0)));
        assertEquals(BarContract.TOP_NO_FRAME, TopSelfCheck.frameCheck(null, TopDumps.rect(0, 0, 1920, 84)));
    }

    @Test
    public void pullDownWindow_perCar() {
        assertEquals("StatusBar", TopSelfCheck.pullDownWindow(fixture("a10-statusbar-closed.txt")));
        assertEquals("NotificationShade", TopSelfCheck.pullDownWindow(fixture("a13-windows.txt")));
        assertEquals("BydQSBar", TopSelfCheck.pullDownWindow(fixture("dilink3-windows.txt")));
        assertNull(TopSelfCheck.pullDownWindow(fixture("dilink3-vrassistant-shown-synthetic.txt")));
        assertNull(TopSelfCheck.pullDownWindow(""));
    }

    @Test
    public void trusted_android13SurfaceViewLayer() {
        assertTrue(TopSelfCheck.trusted(fixture("a13-input-trusted-synthetic.txt"), "OverDriveTopProbe-top"));
        // As added: the window's own layer is trusted (its type), its SurfaceView's BLAST layer is not.
        assertFalse(TopSelfCheck.trusted(fixture("a13-input-untrusted.txt"), "OverDriveTopProbe-top"));
    }

    @Test
    public void trusted_notTheSensorsWindow() {
        // Android 13 on the emulator: the band, its SurfaceView's layer trusted, and the fullscreen sensor (an
        // ordinary window of the same uid, invisible and untouchable) whose title starts with the band's.
        String dump = "    Windows:\n"
                + "      0: name='SurfaceView[OverDriveBarTop](BLAST)#212', id=212, displayId=0,"
                + " inputConfig=NO_INPUT_CHANNEL | TRUSTED_OVERLAY, alpha=1.00, frame=[0,0][1920,36]\n"
                + "      1: name='8d1c0f2 OverDriveBarTop', id=209, displayId=0, inputConfig=NOT_FOCUSABLE | TRUSTED_OVERLAY,"
                + " alpha=1.00, frame=[0,0][1920,36]\n"
                + "      6: name='77a1b3e OverDriveBarTopSensor', id=207, displayId=0,"
                + " inputConfig=NOT_FOCUSABLE | NOT_TOUCHABLE, alpha=0.00, frame=[0,0][1,1]\n";
        assertTrue(TopSelfCheck.trusted(dump, "OverDriveBarTop"));
        assertFalse(TopSelfCheck.trusted(dump.replace("NO_INPUT_CHANNEL | TRUSTED_OVERLAY", "NO_INPUT_CHANNEL"),
                "OverDriveBarTop"));
    }

    @Test
    public void trusted_needsAnEntry() {
        assertFalse(TopSelfCheck.trusted(fixture("a13-input-trusted-synthetic.txt"), "OverDriveBarTop"));
        assertFalse(TopSelfCheck.trusted("", "OverDriveBarTop"));
    }

    @Test
    public void trusted_android12Field() {
        // Android 12's dump says trustedOverlay=true|false per window.
        String s12 = "    Windows:\n"
                + "      0: name='SurfaceView - OverDriveBarTop#12', displayId=0, flags=0x00000000, frame=[0,0][1920,84],"
                + " trustedOverlay=true, hasToken=false\n"
                + "      1: name='a1b2c3 OverDriveBarTop', displayId=0, frame=[0,0][1920,84], trustedOverlay=true,"
                + " hasToken=true\n";
        assertTrue(TopSelfCheck.trusted(s12, "OverDriveBarTop"));
        assertFalse(TopSelfCheck.trusted(s12.replaceFirst("trustedOverlay=true", "trustedOverlay=false"),
                "OverDriveBarTop"));
    }
}
