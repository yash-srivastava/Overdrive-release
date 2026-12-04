package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.panes.PanesContract;

import org.junit.Test;

public class PaneMapTest {
    private static final String MAP = PanesContract.APP_OVERDRIVE_MAP;

    @Test
    public void onlyTheBareNameIsOverDriveMap() {
        assertTrue(PaneMap.named(MAP, null));
        assertFalse(PaneMap.named(MAP, PaneMap.ACTIVITY));
        assertFalse(PaneMap.named(PaneMap.CORE, null));
        assertFalse(PaneMap.named(PaneMap.CORE, PaneMap.ACTIVITY));
        assertFalse(PaneMap.named(null, null));
    }

    @Test
    public void coreActivitiesAreNeverStartedByClassName() {
        assertTrue(PaneMap.allowed(MAP, null));
        assertTrue(PaneMap.allowed(PaneMap.CORE, null));
        assertFalse(PaneMap.allowed(MAP, "com.overdrive.app.DeterrentActivity"));
        assertFalse(PaneMap.allowed(PaneMap.CORE, PaneMap.ACTIVITY));
        assertFalse(PaneMap.allowed(PaneMap.CORE, "com.overdrive.app.navmap.RoadSenseClusterMapActivity"));
        // Other apps keep the contract's optional activity.
        assertTrue(PaneMap.allowed("com.example.nav", "com.example.nav.Main"));
        assertTrue(PaneMap.allowed("com.example.nav", null));
    }

    @Test
    public void thePaneMapIsReportedAsOverDriveMapAndRunsInOverDrive() {
        assertEquals(MAP, PaneMap.packageOf(PaneMap.CORE, PaneMap.ACTIVITY));
        assertEquals(PaneMap.CORE, PaneMap.packageOf(PaneMap.CORE, "com.overdrive.app.ui.MainActivity"));
        assertEquals(PaneMap.CORE, PaneMap.packageOf(PaneMap.CORE, "com.overdrive.app.navmap.RoadSenseMapActivity"));
        assertEquals("com.example.nav", PaneMap.packageOf("com.example.nav", PaneMap.ACTIVITY));
        assertNull(PaneMap.packageOf(null, null));
        assertEquals(PaneMap.CORE, PaneMap.processOf(MAP));
        assertEquals("com.example.nav", PaneMap.processOf("com.example.nav"));
    }

    @Test
    public void theNameIsAValidPaneApp() {
        assertTrue(new com.overdrive.rails.panes.PaneApp(MAP, null).valid());
    }
}
