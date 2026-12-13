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

    // ── paneapps: log_QD45TYB6 (Fotoo, Google Maps in two layouts) ───────────────────────────────────────────────

    private static boolean opened(int display, int tasks, boolean standard, boolean holdsApp, int top, int paneTask,
            Integer... before) {
        return PaneTasks.openedForStart(display, tasks, standard, holdsApp, top, paneTask,
                new java.util.HashSet<>(java.util.Arrays.asList(before)));
    }

    @Test
    public void theScreenAnEntryOpensOnTheHeadUnitForThePanesStartComesToThePane() {
        // Fotoo's splash opened its slideshow in a new task on the head unit (266), one the start made
        assertTrue(opened(0, 1, true, true, 266, -1));
        assertTrue(opened(0, 1, true, true, 266, 265, 120));
        // or took the splash's own task there with it: the task the pane learned for this start
        assertTrue(opened(0, 1, true, true, 265, 265));
        assertTrue(opened(0, 1, true, true, 265, 265, 265));
        // The app's task the owner had on the head unit before the start is not the start's
        assertFalse(opened(0, 1, true, true, 120, 265, 120));
        assertFalse(opened(0, 1, true, true, 120, -1, 120));
        // Never another app's, a home, a root of several tasks, or a root on another display (a pane, the cluster)
        assertFalse(opened(0, 1, true, false, 266, -1));
        assertFalse(opened(0, 1, false, true, 266, -1));
        assertFalse(opened(0, 2, true, true, 266, -1));
        assertFalse(opened(0, 0, true, true, -1, -1));
        assertFalse(opened(49, 1, true, true, 266, -1));
        assertFalse(opened(7, 1, true, true, 266, 266));
    }

    @Test
    public void aShownPaneTakesItsAppBackOnlyWhereNothingShowsIt() {
        // Google Maps in the head unit's background (the park layout's pane replaced it): the drive layout's pane takes it
        assertTrue(PaneTasks.takesBack(0, false, 1, true, false, false));
        // In the park layout's pane, hidden now that the drive layout shows: likewise
        assertTrue(PaneTasks.takesBack(49, true, 1, true, true, false));
        // Never from the head unit's front, a pane that shows, the cluster or another display
        assertFalse(PaneTasks.takesBack(0, true, 1, true, false, false));
        assertFalse(PaneTasks.takesBack(49, true, 1, true, true, true));
        assertFalse(PaneTasks.takesBack(7, false, 1, true, false, false));
        assertFalse(PaneTasks.takesBack(7, true, 1, true, false, false));
        // Only the app's one task, an ordinary app's (a home stack never moves)
        assertFalse(PaneTasks.takesBack(0, false, 2, true, false, false));
        assertFalse(PaneTasks.takesBack(0, false, 1, false, false, false));
        assertFalse(PaneTasks.takesBack(49, false, 0, true, true, false));
    }

    @Test
    public void askingForTheAppBackIsItsOwnFlag() {
        assertEquals(2, PanesContract.APP_TAKE_BACK);
        assertEquals(0, PanesContract.APP_TAKE_BACK & PanesContract.APP_PROJECTION_OK);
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

    @Test
    public void thePaneMapsSurfaceRebuildNeverWaitsOnTheMainThread() throws Exception {
        // From the main thread MapLibre's resize waits for a whole frame; the pane map shares that thread with the
        // cluster HUD, so the rebuild hands the size to the render thread instead.
        String map = read("app/src/main/java/com/overdrive/app/navmap/RoadSenseMapActivity.kt");
        int at = map.indexOf("private val glSurfaceRebuild = Runnable {");
        assertTrue(at > 0);
        String body = map.substring(at, map.indexOf("private fun installGlSurfaceRebuild()", at));
        int queued = body.indexOf("mapView.queueEvent {");
        int call = body.indexOf(".surfaceChanged(sv.holder, format, w, h)");
        assertTrue(queued > 0 && call > queued);
        assertEquals(1, body.split("surfaceChanged\\(", -1).length - 1);
    }

    private static String read(String relative) throws Exception {
        java.nio.file.Path path = java.nio.file.Paths.get(System.getProperty("user.dir"), relative);
        if (!java.nio.file.Files.exists(path)) path = java.nio.file.Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        return new String(java.nio.file.Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
    }
}
