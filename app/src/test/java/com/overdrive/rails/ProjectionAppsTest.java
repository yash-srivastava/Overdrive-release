package com.overdrive.rails;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** carplay: the phone projection decisions core's bar, the panes and the launcher share. */
public class ProjectionAppsTest {

    @Test
    public void projectionAppsAreBydsCarPlayAndAndroidAutoReceivers() {
        assertTrue(ProjectionApps.isProjection("com.byd.carplay.ui"));
        assertTrue(ProjectionApps.isProjection("com.byd.androidauto"));
        assertTrue(ProjectionApps.isProjection("com.google.android.projection.sink"));
        // DiLink 5's own Android Auto receiver (it ran in a pane as an ordinary app)
        assertTrue(ProjectionApps.isProjection("com.ts.androidauto.app"));
        assertFalse(ProjectionApps.isProjection("com.google.android.apps.maps"));
        assertFalse(ProjectionApps.isProjection("com.byd.carplay"));
        assertFalse(ProjectionApps.isProjection(""));
        assertFalse(ProjectionApps.isProjection(null));
    }

    @Test
    public void onlyLeavingCarPlayForAnotherAppHandsItsScreenOver() {
        assertTrue(ProjectionApps.needsHandOver("com.byd.carplay.ui", "com.overdrive.launcher"));
        assertTrue(ProjectionApps.needsHandOver("com.byd.carplay.ui", "com.google.android.apps.maps"));
        assertTrue(ProjectionApps.needsHandOver("com.byd.carplay.ui", null));
        // Tapping CarPlay itself keeps it
        assertFalse(ProjectionApps.needsHandOver("com.byd.carplay.ui", "com.byd.carplay.ui"));
        // Android Auto gives its screen back by itself when it stops
        assertFalse(ProjectionApps.needsHandOver("com.byd.androidauto", "com.overdrive.launcher"));
        assertFalse(ProjectionApps.needsHandOver("com.ts.androidauto.app", "com.overdrive.launcher"));
        // CarPlay elsewhere (the cluster) or not running: nothing to hand over
        assertFalse(ProjectionApps.needsHandOver("com.overdrive.launcher", "com.google.android.apps.maps"));
        assertFalse(ProjectionApps.needsHandOver(null, "com.overdrive.launcher"));
    }

    @Test
    public void bandIsBydsBarOverAProjectionAppOnly() {
        // Glass 116 and Clear 104 over BYD's 90 px bar
        assertEquals(90, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 90));
        assertEquals(90, ProjectionApps.bandFor("com.byd.androidauto", 104, 90));
        assertEquals(90, ProjectionApps.bandFor("com.ts.androidauto.app", 104, 90));
        assertEquals(116, ProjectionApps.bandFor("com.google.android.apps.maps", 116, 90));
        assertEquals(116, ProjectionApps.bandFor(null, 116, 90));
        // BYD's bar unknown, or not shorter than ours: our band stays
        assertEquals(116, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 0));
        assertEquals(84, ProjectionApps.bandFor("com.byd.carplay.ui", 84, 90));
        assertEquals(90, ProjectionApps.bandFor("com.byd.carplay.ui", 90, 90));
    }

    // ── projbands: BYD's receivers' strips ─────────────────────────────────────────────────────────────────────

    @Test
    public void stripsAreKnownForBydsCarPlayAndAndroidAutoOnly() {
        assertTrue(ProjectionApps.knownBands("com.byd.carplay.ui"));
        assertTrue(ProjectionApps.knownBands("com.byd.androidauto"));
        assertTrue(ProjectionApps.knownBands("com.google.android.projection.sink"));
        // DiLink 5's receivers: no code of theirs shows their layout
        assertFalse(ProjectionApps.knownBands("com.ts.androidauto.app"));
        assertFalse(ProjectionApps.knownBands("com.ts.carplay.app"));
        assertFalse(ProjectionApps.knownBands("com.google.android.apps.maps"));
        assertFalse(ProjectionApps.knownBands(null));
    }

    @Test
    public void onlyTheVideoScreenLaysThePictureOutBetweenTheStrips() {
        assertTrue(ProjectionApps.bandedScreen("com.byd.carplay.ui", "com.byd.carplay.ui",
                "com.byd.carplay.ui.VideoActivity"));
        assertTrue(ProjectionApps.bandedScreen("com.byd.androidauto", "com.byd.androidauto",
                "com.google.android.projection.sink.ui.AAPVideoActivity"));
        String sink = "com.google.android.projection.sink";
        assertTrue(ProjectionApps.bandedScreen(sink, sink, "com.google.android.projection.sink.ui.AAPVideoActivity"));
        // Their floating connect and device dialogs, another app on top, nothing known on top
        assertFalse(ProjectionApps.bandedScreen("com.byd.carplay.ui", "com.byd.carplay.ui",
                "com.byd.carplay.ui.MainActivity"));
        assertFalse(ProjectionApps.bandedScreen("com.byd.androidauto", "com.byd.androidauto",
                "com.google.android.projection.sink.ui.AAPActivity"));
        assertFalse(ProjectionApps.bandedScreen("com.byd.carplay.ui", "com.example.other",
                "com.byd.carplay.ui.VideoActivity"));
        assertFalse(ProjectionApps.bandedScreen("com.byd.carplay.ui", "com.byd.carplay.ui", null));
        // DiLink 5's screens, known or not, keep today's fit
        assertFalse(ProjectionApps.bandedScreen("com.ts.androidauto.app", "com.ts.androidauto.app",
                "com.ts.androidauto.app.display.AapActivity"));
        assertFalse(ProjectionApps.bandedScreen("com.ts.carplay.app", "com.ts.carplay.app",
                "com.ts.carplay.app.MainActivity"));
        assertFalse(ProjectionApps.bandedScreen(null, null, null));
    }

    @Test
    public void overAKnownReceiverTheBandIsExactlyItsBottomStrip() {
        // The car: navigation_bar_height 90, whatever our band (Glass 116, Clear 104, smaller 84) and BYD's bar measure
        assertEquals(90, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 90, 90));
        assertEquals(90, ProjectionApps.bandFor("com.byd.androidauto", 104, 0, 90));
        assertEquals(90, ProjectionApps.bandFor("com.google.android.projection.sink", 84, 96, 90));
        assertEquals(72, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 90, 72));
        // The strip unknown: BYD's bar's height, as before
        assertEquals(90, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 90, 0));
        assertEquals(116, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 0, 0));
        // DiLink 5's receivers keep BYD's bar's height; any other app our band
        assertEquals(96, ProjectionApps.bandFor("com.ts.androidauto.app", 104, 96, 90));
        assertEquals(116, ProjectionApps.bandFor("com.google.android.apps.maps", 116, 90, 90));
        assertEquals(116, ProjectionApps.bandFor(null, 116, 90, 90));
        // The three-argument form is the strip unknown
        assertEquals(ProjectionApps.bandFor("com.byd.carplay.ui", 116, 90, 0),
                ProjectionApps.bandFor("com.byd.carplay.ui", 116, 90));
    }

    @Test
    public void aKnownReceiversWindowKeepsTheWholeDisplay() {
        // BYD's 90 px bar lying in the 90 px strip under ours (parked, or shown in cover mode): kept, nothing more
        assertEquals(90, ProjectionApps.receiverMargin(90, 90, true));
        // Not yet parked (hidden by policy meanwhile), or the receiver hides it itself: nothing kept, the window whole
        assertEquals(0, ProjectionApps.receiverMargin(90, 90, false));
        // BYD's bar of another height, of none known, or another window: nothing kept, whatever lies there
        assertEquals(0, ProjectionApps.receiverMargin(90, 96, true));
        assertEquals(0, ProjectionApps.receiverMargin(90, 84, true));
        assertEquals(0, ProjectionApps.receiverMargin(90, 0, true));
        assertEquals(0, ProjectionApps.receiverMargin(0, 0, true));
        // It parks only where it is exactly the strip's height
        assertEquals(90, ProjectionApps.receiverParkBand(90, 90));
        assertEquals(72, ProjectionApps.receiverParkBand(72, 72));
        assertEquals(0, ProjectionApps.receiverParkBand(90, 96));
        assertEquals(0, ProjectionApps.receiverParkBand(90, 84));
        assertEquals(0, ProjectionApps.receiverParkBand(0, 90));
    }

    @Test
    public void ourBandCoversBydsOwnBarWhereThatStaysShownAndIsTaller() {
        // Hidden or parked by us (0 shown): exactly the strip
        assertEquals(90, ProjectionApps.receiverBand(90, 0, 116));
        // Cover mode, or a bottom window that isn't a navigation bar: shown whatever we do; a taller one is covered whole
        assertEquals(96, ProjectionApps.receiverBand(90, 96, 116));
        assertEquals(90, ProjectionApps.receiverBand(90, 84, 116));
        // never taller than our own band for it; the strip unknown: nothing
        assertEquals(116, ProjectionApps.receiverBand(90, 300, 116));
        assertEquals(90, ProjectionApps.receiverBand(90, 96, 84));
        assertEquals(0, ProjectionApps.receiverBand(0, 96, 116));
    }

    @Test
    public void frameworkStripsUnreadableOffAHeadUnitAreZero() {
        // No framework resources on the JVM: 0, which every caller takes as "not known"
        assertEquals(0, ProjectionApps.frameworkPx(ProjectionApps.STATUS_BAR_HEIGHT, 240));
        assertEquals(0, ProjectionApps.frameworkPx(ProjectionApps.NAVIGATION_BAR_HEIGHT, 0));
    }

    // ── projpane: phone projection in panes (experimental) ──────────────────────────────────────────────────────

    @Test
    public void onlySplitScreenSizedPanesOfferPhoneProjection() {
        // The Seal's 1920 px: split screen's panes (890 px on the emulator, 46 %) and Clear's drive pane (995 px)
        assertTrue(ProjectionApps.fitsPane(890, 1920));
        assertTrue(ProjectionApps.fitsPane(995, 1920));
        assertTrue(ProjectionApps.fitsPane(864, 1920)); // exactly 45 %
        // The floating pane at its default scale (806 px) and smaller tiles do not
        assertFalse(ProjectionApps.fitsPane(863, 1920));
        assertFalse(ProjectionApps.fitsPane(806, 1920));
        // Unknown sizes never fit
        assertFalse(ProjectionApps.fitsPane(0, 1920));
        assertFalse(ProjectionApps.fitsPane(890, 0));
    }

    @Test
    public void eachReceiverIsKnownByItsOwnScreen() {
        assertEquals("com.byd.carplay.ui.VideoActivity", ProjectionApps.screenOf("com.byd.carplay.ui"));
        assertEquals("com.google.android.projection.sink.ui.AAPVideoActivity", ProjectionApps.screenOf("com.byd.androidauto"));
        assertEquals("com.google.android.projection.sink.ui.AAPVideoActivity",
                ProjectionApps.screenOf("com.google.android.projection.sink"));
        // DiLink 5's: its launcher entry is its video screen (the pane's start ran it there)
        assertEquals("com.ts.androidauto.app.display.AapActivity", ProjectionApps.screenOf("com.ts.androidauto.app"));
        assertNull(ProjectionApps.screenOf("com.google.android.apps.maps"));
        assertNull(ProjectionApps.screenOf(null));
    }

    @Test
    public void diLink5sCarPlayIsAProjectionAppKnownByAnyOfItsOwnActivities() {
        assertTrue(ProjectionApps.isProjection("com.ts.carplay.app"));
        assertTrue(ProjectionApps.isCarPlay("com.ts.carplay.app"));
        assertTrue(ProjectionApps.isCarPlay("com.byd.carplay.ui"));
        assertFalse(ProjectionApps.isCarPlay("com.ts.androidauto.app"));
        assertFalse(ProjectionApps.isCarPlay("com.byd.androidauto"));
        assertFalse(ProjectionApps.isCarPlay(null));
        // Its screen's name isn't known: any activity of its own package is its screen
        assertNull(ProjectionApps.screenOf("com.ts.carplay.app"));
        assertTrue(ProjectionApps.isScreen("com.ts.carplay.app", "com.ts.carplay.app", "com.ts.carplay.app.MainActivity"));
        assertFalse(ProjectionApps.isScreen("com.ts.carplay.app", "com.ts.androidauto.app",
                "com.ts.androidauto.app.display.AapActivity"));
        assertFalse(ProjectionApps.isScreen("com.ts.carplay.app", "com.ts.carplay.app", null));
        assertFalse(ProjectionApps.isScreen("com.ts.carplay.app", "com.ts.carplay.app", ""));
        // The others: only the screen they name, in their own package
        assertTrue(ProjectionApps.isScreen("com.byd.carplay.ui", "com.byd.carplay.ui", "com.byd.carplay.ui.VideoActivity"));
        assertFalse(ProjectionApps.isScreen("com.byd.carplay.ui", "com.byd.carplay.ui", "com.byd.carplay.ui.MainActivity"));
        assertTrue(ProjectionApps.isScreen("com.byd.androidauto", "com.byd.androidauto",
                "com.google.android.projection.sink.ui.AAPVideoActivity"));
        assertTrue(ProjectionApps.isScreen("com.ts.androidauto.app", "com.ts.androidauto.app",
                "com.ts.androidauto.app.display.AapActivity"));
        assertFalse(ProjectionApps.isScreen("com.ts.androidauto.app", "com.ts.androidauto.app",
                "com.ts.androidauto.app.SettingsActivity"));
        assertFalse(ProjectionApps.isScreen("com.byd.carplay.ui", "com.example.other", "com.byd.carplay.ui.VideoActivity"));
        // Not a receiver: never
        assertFalse(ProjectionApps.isScreen("com.google.android.apps.maps", "com.google.android.apps.maps",
                "com.google.android.maps.MapsActivity"));
        assertFalse(ProjectionApps.isScreen(null, null, "com.ts.carplay.app.MainActivity"));
        // BYD's hand-over is for BYD's CarPlay only; BYD's bar height over it, as over the others
        assertFalse(ProjectionApps.needsHandOver("com.ts.carplay.app", "com.overdrive.launcher"));
        assertEquals(90, ProjectionApps.bandFor("com.ts.carplay.app", 104, 90));
    }

    @Test
    public void aPaneTakesPhoneProjectionOnlyAsTheOwnersExperimentWideLandscapeAndOffTheCluster() {
        int ok = com.overdrive.rails.panes.PanesContract.APP_PROJECTION_OK;
        int none = com.overdrive.rails.panes.PanesContract.REASON_NONE;
        assertEquals(none, ProjectionApps.paneRefusal(ok, 890, 1920, false, false));
        // Setting off (or a launcher that doesn't know the flag): "runs full screen", as before
        assertEquals(com.overdrive.rails.panes.PanesContract.REASON_DISPLAY_DENIED,
                ProjectionApps.paneRefusal(0, 890, 1920, false, false));
        assertEquals(com.overdrive.rails.panes.PanesContract.REASON_PROJECTION_SMALL,
                ProjectionApps.paneRefusal(ok, 806, 1920, false, false));
        assertEquals(com.overdrive.rails.panes.PanesContract.REASON_PROJECTION_CLUSTER,
                ProjectionApps.paneRefusal(ok, 890, 1920, false, true));
        // Upright: its screen would turn the head unit to landscape as it resumed; said before "too narrow", as an
        // upright screen's split panes are (turning it widens them)
        assertEquals(com.overdrive.rails.panes.PanesContract.REASON_PROJECTION_UPRIGHT,
                ProjectionApps.paneRefusal(ok, 890, 1920, true, false));
        assertEquals(com.overdrive.rails.panes.PanesContract.REASON_PROJECTION_UPRIGHT,
                ProjectionApps.paneRefusal(ok, 500, 1920, true, false));
    }

    @Test
    public void uprightIsBydsPhysicalOrientationElseTheScreensShape() {
        // BYD's reading wins, as the receivers read it (1 and 3 upright)
        assertTrue(ProjectionApps.upright(1, 1920, 1080));
        assertTrue(ProjectionApps.upright(3, 1920, 1080));
        assertFalse(ProjectionApps.upright(0, 1080, 1920));
        assertFalse(ProjectionApps.upright(2, 1080, 1920));
        // Without it (not BYD firmware, or an unknown value): display 0 taller than wide
        assertTrue(ProjectionApps.upright(null, 1080, 1920));
        assertFalse(ProjectionApps.upright(null, 1920, 1080));
        assertFalse(ProjectionApps.upright(7, 1920, 1080));
        assertFalse(ProjectionApps.upright(null, 0, 0));
    }

    @Test
    public void projectionDisplayIsKnownByItsPrefix() {
        assertTrue(ProjectionApps.isProjectionDisplay("OverDriveProjection-12-345678"));
        assertFalse(ProjectionApps.isProjectionDisplay("OverDrive pane S.0"));
        assertFalse(ProjectionApps.isProjectionDisplay("Built-in Screen"));
        assertFalse(ProjectionApps.isProjectionDisplay(null));
    }
}
