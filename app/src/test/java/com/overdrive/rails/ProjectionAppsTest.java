package com.overdrive.rails;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** carplay: the phone projection decisions core's bar, the panes and the launcher share. */
public class ProjectionAppsTest {

    @Test
    public void projectionAppsAreBydsCarPlayAndAndroidAutoReceivers() {
        assertTrue(ProjectionApps.isProjection("com.byd.carplay.ui"));
        assertTrue(ProjectionApps.isProjection("com.byd.androidauto"));
        assertTrue(ProjectionApps.isProjection("com.google.android.projection.sink"));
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
        // CarPlay elsewhere (the cluster) or not running: nothing to hand over
        assertFalse(ProjectionApps.needsHandOver("com.overdrive.launcher", "com.google.android.apps.maps"));
        assertFalse(ProjectionApps.needsHandOver(null, "com.overdrive.launcher"));
    }

    @Test
    public void bandIsBydsBarOverAProjectionAppOnly() {
        // Glass 116 and Clear 104 over BYD's 90 px bar
        assertEquals(90, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 90));
        assertEquals(90, ProjectionApps.bandFor("com.byd.androidauto", 104, 90));
        assertEquals(116, ProjectionApps.bandFor("com.google.android.apps.maps", 116, 90));
        assertEquals(116, ProjectionApps.bandFor(null, 116, 90));
        // BYD's bar unknown, or not shorter than ours: our band stays
        assertEquals(116, ProjectionApps.bandFor("com.byd.carplay.ui", 116, 0));
        assertEquals(84, ProjectionApps.bandFor("com.byd.carplay.ui", 84, 90));
        assertEquals(90, ProjectionApps.bandFor("com.byd.carplay.ui", 90, 90));
    }

    @Test
    public void projectionDisplayIsKnownByItsPrefix() {
        assertTrue(ProjectionApps.isProjectionDisplay("OverDriveProjection-12-345678"));
        assertFalse(ProjectionApps.isProjectionDisplay("OverDrive pane S.0"));
        assertFalse(ProjectionApps.isProjectionDisplay("Built-in Screen"));
        assertFalse(ProjectionApps.isProjectionDisplay(null));
    }
}
