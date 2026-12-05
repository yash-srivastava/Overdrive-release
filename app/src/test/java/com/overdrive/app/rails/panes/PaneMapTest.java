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

    // ── panenav: nothing stays under a pane's app ────────────────────────────────────────────────────────────────

    private static java.util.List<String> under(String... topFirst) {
        return PaneTasks.under(java.util.Arrays.asList(topFirst), r -> r.startsWith("maps"));
    }

    @Test
    public void overDriveMapLeftUnderTheOwnersAppLeaves() {
        // The owner's Maps over OverDrive Map (a held start Android ran late, a demote over it): the map goes.
        assertEquals(java.util.Arrays.asList("odmap"), under("maps", "odmap"));
        // A task the app opened over itself stays, as do the app's own tasks; what is under the app goes.
        assertEquals(java.util.Arrays.asList("odmap", "music"), under("browser", "maps", "odmap", "maps2", "music"));
        // Without the app on the display nothing is judged: a start that went elsewhere, an app that opened another.
        assertTrue(under("odmap", "music").isEmpty());
        assertTrue(under("maps").isEmpty());
        assertTrue(under().isEmpty());
    }

    @Test
    public void aStartAndroidHeldBackIsAskedAgain() {
        assertTrue(PaneTasks.heldBack(PaneTasks.START_SWITCHES_CANCELED));
        assertEquals(100, PaneTasks.START_SWITCHES_CANCELED);
        // Started, brought forward, delivered: done. Refused: the pane says so.
        assertFalse(PaneTasks.heldBack(0));
        assertFalse(PaneTasks.heldBack(2));
        assertFalse(PaneTasks.heldBack(3));
        assertFalse(PaneTasks.heldBack(-94));
    }
}
