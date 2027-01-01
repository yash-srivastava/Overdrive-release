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
    public void aPaneSaysWhyItsAppStaysAway() {
        // paneleft: taken back, no reason
        assertNull(PaneTasks.staysAway(0, false, 1, true, false, false));
        assertNull(PaneTasks.staysAway(49, true, 1, true, true, false));
        // Each refusal of takesBack names itself in the log
        assertEquals("it shows on the head unit", PaneTasks.staysAway(0, true, 1, true, false, false));
        assertEquals("another pane shows it", PaneTasks.staysAway(49, true, 1, true, true, true));
        assertEquals("on a display that is not a pane", PaneTasks.staysAway(7, false, 1, true, false, false));
        assertEquals("2 tasks in its root", PaneTasks.staysAway(0, false, 2, true, false, false));
        assertEquals("0 tasks in its root", PaneTasks.staysAway(49, false, 0, true, true, false));
        assertEquals("not an ordinary app's task", PaneTasks.staysAway(0, false, 1, false, false, false));
    }

    @Test
    public void whereAPanesAppWentReadsPlainly() {
        assertEquals("the head unit (in front)", PaneTasks.whereName(0, true, false, false));
        assertEquals("the head unit's background", PaneTasks.whereName(0, false, false, false));
        assertEquals("another pane (display 49, shown)", PaneTasks.whereName(49, true, true, true));
        assertEquals("another pane (display 49, hidden)", PaneTasks.whereName(49, false, true, false));
        assertEquals("display 7", PaneTasks.whereName(7, true, false, false));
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

    // ── mapcam: a hidden map draws nothing, so it never parks (panewake) ───────────────────────────────────────────

    @Test
    public void aHiddenMapThatKnowsItIsHiddenNeverParks() {
        // Other apps: two minutes, recording and a warm SoC included; one second only when hot while recording.
        assertEquals(120_000L, PaneMap.parkAfterMs(PanesContract.FIDELITY_FULL, false));
        assertEquals(120_000L, PaneMap.parkAfterMs(PanesContract.FIDELITY_REDUCED, false));
        assertEquals(1_000L, PaneMap.parkAfterMs(PanesContract.FIDELITY_MINIMAL, false));
        // OverDrive Map told it is hidden keeps its last frame whatever the pressure: parked, it took seconds to draw
        // again on the car, and the pane showed black meanwhile.
        for (int level = PanesContract.FIDELITY_FULL; level <= PanesContract.FIDELITY_MINIMAL; level++) {
            assertEquals(PaneMap.NEVER, PaneMap.parkAfterMs(level, true));
        }
        // the host's look over hours of hiding never reaches it
        long hiddenSince = 1_000L;
        long now = hiddenSince + 24L * 3_600_000L;
        assertFalse(now - hiddenSince >= PaneMap.parkAfterMs(PanesContract.FIDELITY_MINIMAL, true));
    }

    // ── panewake: a pane is never revealed on its display's backdrop alone ───────────────────────────────────────

    private static final int LAUNCH = PaneLayers.PROBE_LAUNCH;
    private static final int RESIZE = PaneLayers.PROBE_RESIZE;
    private static final int WAKE = PaneLayers.PROBE_WAKE;

    private static int look(int kind, long ageMs, int frames, long lastFrameAgo, long contentAge, boolean bare) {
        long start = 10_000L;
        long now = start + ageMs;
        return PaneLayers.verdict(kind, now, start, start + PaneLayers.Probe.deadlineMs(kind), frames,
                frames == 0 ? 0L : now - lastFrameAgo, contentAge < 0 ? 0L : now - contentAge, bare);
    }

    @Test
    public void aWokenPaneThatDrewNothingKeepsItsCoverPastTheDeadline() {
        // The car, 2026-12-16 17:18: "settled wake in 1546 ms after 1 frame(s) (no content yet)": the one frame
        // composed as the display woke, the backdrop alone. It is waited for now, not revealed as a black pane.
        assertEquals(PaneLayers.LOOK_AGAIN, look(WAKE, 1_000, 1, 990, -1, true));
        assertEquals(PaneLayers.AWAIT_DRAWING, look(WAKE, 1_500, 1, 1_490, -1, true));
        assertEquals(PaneLayers.AWAIT_DRAWING, look(WAKE, 9_000, 1, 8_990, -1, true));
        // nothing composed at all yet waits too
        assertEquals(PaneLayers.AWAIT_DRAWING, look(WAKE, 1_600, 0, 0, -1, true));
        // the longest wait ends it as things stand
        assertEquals(PaneLayers.SETTLE, look(WAKE, PaneLayers.AWAIT_MS, 1, 19_990, -1, true));
    }

    @Test
    public void aWokenPaneSettlesOnceItsAppDraws() {
        // its content back and quiet: settled, within the deadline or past it
        assertEquals(PaneLayers.SETTLE, look(WAKE, 400, 6, 60, 300, false));
        assertEquals(PaneLayers.LOOK_AGAIN, look(WAKE, 400, 6, 20, 300, false));
        assertEquals(PaneLayers.SETTLE, look(WAKE, 6_000, 3, 100, 120, false));
        // a dark app (the map at night, a black video) shows no content by the samples, yet isn't the backdrop: it
        // settles at the deadline as before
        assertEquals(PaneLayers.SETTLE, look(WAKE, 1_500, 9, 300, -1, false));
        // the first frame of the app after a wait: the look it brings settles
        assertEquals(PaneLayers.SETTLE, look(WAKE, 7_016, 2, 16, -1, false));
    }

    @Test
    public void aLaunchAndroidHeldBackIsCoveredUntilItsAppDraws() {
        // A start held back after HOME (or behind BYD's camera view) still had nothing at the 6 s deadline (the car,
        // 17:17:53, "settled launch in 6014 ms after 1 frame(s) (no content yet)"): covered, not revealed black.
        assertEquals(PaneLayers.LOOK_AGAIN, look(LAUNCH, 5_000, 1, 4_990, -1, true));
        assertEquals(PaneLayers.AWAIT_DRAWING, look(LAUNCH, 6_000, 1, 5_990, -1, true));
        // its starting window comes: settled
        assertEquals(PaneLayers.SETTLE, look(LAUNCH, 8_000, 2, 16, -1, false));
        assertEquals(PaneLayers.SETTLE, look(LAUNCH, 700, 3, 16, 200, false));
        // the old app's frame under a replacing launch is no backdrop: as before
        assertEquals(PaneLayers.SETTLE, look(LAUNCH, 6_000, 1, 5_990, -1, false));
        assertEquals(PaneLayers.SETTLE, look(LAUNCH, PaneLayers.AWAIT_MS + 1, 1, 6_000, -1, true));
    }

    @Test
    public void aResizeSettlesAsItStandsWhateverItShows() {
        assertEquals(PaneLayers.LOOK_AGAIN, look(RESIZE, 100, 1, 30, -1, true));
        assertEquals(PaneLayers.SETTLE, look(RESIZE, 100, 1, 70, -1, true));
        assertEquals(PaneLayers.SETTLE, look(RESIZE, 700, 0, 0, -1, true));
    }

    /** A 64x48 RGBA frame of {@code argb}, with {@code spots} {x, y, argb} pixels over it. */
    private static java.nio.ByteBuffer frame(int argb, int[]... spots) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(64 * 48 * 4);
        for (int i = 0; i < 64 * 48; i++) put(b, i * 4, argb);
        for (int[] s : spots) put(b, (s[1] * 64 + s[0]) * 4, s[2]);
        return b;
    }

    private static void put(java.nio.ByteBuffer b, int o, int argb) {
        b.put(o, (byte) (argb >> 16)).put(o + 1, (byte) (argb >> 8)).put(o + 2, (byte) argb).put(o + 3, (byte) 255);
    }

    @Test
    public void onlyAFrameOfTheBackdropItselfIsBare() {
        int clearNight = 0xFF14181B;
        // the backdrop alone, give or take the composition's rounding
        assertTrue(PaneLayers.backdropOnly(frame(clearNight), 64, 48, 64 * 4, 4, clearNight));
        assertTrue(PaneLayers.backdropOnly(frame(0xFF15191C), 64, 48, 64 * 4, 4, clearNight));
        // OverDrive Map at night: its land is a shade off the pane's colour (the car's colours, 2026-12-16)
        assertFalse(PaneLayers.backdropOnly(frame(0xFF0E1519), 64, 48, 64 * 4, 4, clearNight));
        // a black frame (a secure window, a video), and one sample of the app on the backdrop
        assertFalse(PaneLayers.backdropOnly(frame(0xFF000000), 64, 48, 64 * 4, 4, clearNight));
        assertFalse(PaneLayers.backdropOnly(frame(clearNight, new int[] {36, 27, 0xFF55E9C0}), 64, 48, 64 * 4, 4,
                clearNight));
        // a day pane's backdrop with the day map's land on it
        assertFalse(PaneLayers.backdropOnly(frame(0xFFF5F5F0), 64, 48, 64 * 4, 4, 0xFFE9ECEE));
        // nothing readable is never bare
        assertFalse(PaneLayers.backdropOnly(java.nio.ByteBuffer.allocate(0), 64, 48, 64 * 4, 4, clearNight));
    }

    /** A 64x48 frame of {@code rest} whose pixel rows above {@code y} are {@code top}. */
    private static java.nio.ByteBuffer topped(int top, int y, int rest) {
        java.nio.ByteBuffer b = frame(rest);
        for (int i = 0; i < 64 * y; i++) put(b, i * 4, top);
        return b;
    }

    @Test
    public void aPaneWhoseTopIsTheBackdropAloneShowsItsAppOnlyInPart() {
        int clearNight = 0xFF14181B;
        int map = 0xFF2E8B8B;
        // the top five of the eight sample rows the backdrop alone, the map under them: not bare, drawn in part
        java.nio.ByteBuffer part = topped(clearNight, 30, map);
        assertFalse(PaneLayers.backdropOnly(part, 64, 48, 64 * 4, 4, clearNight));
        int rows = PaneLayers.blankRows(part, 64, 48, 64 * 4, 4, clearNight);
        assertEquals(0x1F, rows);
        assertTrue(PaneLayers.partly(rows));
        assertEquals("bbbbb...", PaneLayers.rowsName(rows));
        // from the bottom edge too, and from a quarter of the pane on
        assertTrue(PaneLayers.partly(0xC0));
        assertTrue(PaneLayers.partly(0x03));
        assertFalse(PaneLayers.partly(0x01));
        // the backdrop alone is bare, not drawn in part; the whole picture isn't either
        assertEquals(0xFF, PaneLayers.blankRows(frame(clearNight), 64, 48, 64 * 4, 4, clearNight));
        assertFalse(PaneLayers.partly(0xFF));
        assertEquals(0, PaneLayers.blankRows(frame(map), 64, 48, 64 * 4, 4, clearNight));
        // both edges (a letterbox, a dialog in the middle) or rows inside: never
        assertFalse(PaneLayers.partly(0xC3));
        assertFalse(PaneLayers.partly(0x18));
        // black rows are told apart, never taken for the backdrop (a video, a dark screen of the app's own)
        int black = PaneLayers.blankRows(topped(0xFF000000, 30, map), 64, 48, 64 * 4, 4, clearNight);
        assertEquals(0x1F << 8, black);
        assertFalse(PaneLayers.partly(black));
        assertEquals("kkkkk...", PaneLayers.rowsName(black));
        // OverDrive Map's night land, a shade off the pane's colour, is its picture; nothing readable is nothing
        assertEquals(0, PaneLayers.blankRows(topped(0xFF0E1519, 30, map), 64, 48, 64 * 4, 4, clearNight));
        assertEquals(0, PaneLayers.blankRows(java.nio.ByteBuffer.allocate(0), 64, 48, 64 * 4, 4, clearNight));
    }

    @Test
    public void theMapHearsEachChangeAndAgainWhenItStartsAnew() {
        assertTrue(PaneMap.mustTell(null, -1, false, 85));
        assertTrue(PaneMap.mustTell(null, -1, true, 85));
        assertFalse(PaneMap.mustTell(Boolean.FALSE, 85, false, 85));
        assertFalse(PaneMap.mustTell(Boolean.TRUE, 85, true, 85));
        assertTrue(PaneMap.mustTell(Boolean.FALSE, 85, true, 85));
        assertTrue(PaneMap.mustTell(Boolean.TRUE, 85, false, 85));
        // the map started again in a new task: it defaults to shown, so it hears hidden again
        assertTrue(PaneMap.mustTell(Boolean.FALSE, 85, false, 135));
    }

    @Test
    public void theMapsVisibilityFollowsCoresWordForItsOwnDisplayOnly() {
        com.overdrive.app.navmap.MapPaneVisibility.State s = new com.overdrive.app.navmap.MapPaneVisibility.State();
        assertFalse(s.getHidden());
        // a word for another display (an old pane, a move meanwhile), or none, changes nothing
        assertFalse(s.core(5, false, 4, 1_000L));
        assertFalse(s.core(-1, false, 4, 1_000L));
        assertFalse(s.getHidden());
        assertTrue(s.core(4, false, 4, 2_000L));
        assertTrue(s.getHidden());
        assertEquals(4, s.getHiddenDisplay());
        assertEquals(2_000L, s.getHiddenAt());
        assertFalse(s.core(4, false, 4, 3_000L));
        assertEquals(2_000L, s.getHiddenAt());
        // started again on the same display (the screen came on, a wake before the word): still hidden
        assertFalse(s.shownBy(4, 4_000L, false));
        assertTrue(s.getHidden());
        // moved to another display (another pane, the head unit): shown there
        assertTrue(s.shownBy(6, 5_000L, false));
        assertFalse(s.getHidden());
        assertEquals(-1, s.getHiddenDisplay());
        // a touch always means shown
        assertTrue(s.core(6, false, 6, 6_000L));
        assertTrue(s.shownBy(6, 7_000L, true));
        assertFalse(s.getHidden());
        assertTrue(s.core(6, false, 6, 8_000L));
        assertTrue(s.core(6, true, 6, 9_000L));
        assertFalse(s.getHidden());
        assertEquals(8_000L, s.getHiddenAt());
    }

    @Test
    public void bydsCameraViewHidesTheMapsPaneWhateverBecameOfThePanesWord() {
        com.overdrive.app.navmap.MapPaneVisibility.State s = new com.overdrive.app.navmap.MapPaneVisibility.State();
        // The map started behind BYD's view: the pane's "hidden" came before its receiver; the priority word didn't.
        assertTrue(s.camera(true, 1_000L));
        assertTrue(s.getHidden());
        assertEquals(1_000L, s.getHiddenAt());
        // a start on its display doesn't show it while the view is up
        assertFalse(s.shownBy(4, 2_000L, false));
        assertTrue(s.getHidden());
        // the pane's own word comes too: still hidden; the view closes: the pane's word decides
        assertFalse(s.core(4, false, 4, 3_000L));
        assertFalse(s.camera(false, 4_000L));
        assertTrue(s.getHidden());
        // the next view, over a pane already hidden by its word; the pane in view again means the view went too
        // (the priority word's "over" comes after a short hold)
        assertFalse(s.camera(true, 5_000L));
        assertTrue(s.core(4, true, 4, 6_000L));
        assertFalse(s.getHidden());
        assertFalse(s.getBehindCamera());
        // the priority word over: shown at once, the pane's word lost or not
        assertTrue(s.camera(true, 7_000L));
        assertTrue(s.camera(false, 8_000L));
        assertFalse(s.getHidden());
        // a touch means the owner sees it
        assertTrue(s.camera(true, 9_000L));
        assertTrue(s.shownBy(4, 10_000L, true));
        assertFalse(s.getHidden());
    }

    @Test
    public void theMapsPaneFollowsThePriorityWordFromItsStart() throws Exception {
        String map = read("app/src/main/java/com/overdrive/app/navmap/RoadSenseMapActivity.kt");
        String register = body(map, "private fun registerPaneVisibility()");
        // the value as the process knows it now, before any change is heard
        assertTrue(register.contains("paneBehindCamera(com.overdrive.app.priority.PriorityClient.reverse())"));
        assertTrue(register.contains("PriorityClient.addListener(cameraWord)"));
        assertTrue(body(map, "private fun paneBehindCamera(").contains("onPaneShownChanged("));
    }

    @Test
    public void theStartsMainThreadStallsAddUpLateBeats() {
        com.overdrive.app.navmap.MapPaneVisibility.MainThreadStalls m =
                new com.overdrive.app.navmap.MapPaneVisibility.MainThreadStalls(50L, 16L);
        long due = m.start(1_000L);
        assertEquals(1_050L, due);
        due = m.beat(1_060L); // 10 ms late: within the slack
        assertEquals(1_110L, due);
        assertEquals(0L, m.getStalledMs());
        due = m.beat(1_510L); // the thread stood still 400 ms
        due = m.beat(due + 120L);
        m.beat(due + 2L);
        assertEquals(520L, m.getStalledMs());
        assertEquals(400L, m.getLongestMs());
    }

    @Test
    public void theMapsSensorAndGpsBinderCallsNeverRunOnTheMainThread() throws Exception {
        // A cold map start stood the main thread (and the cluster HUD's window on it) still for seconds on the car.
        String map = read("app/src/main/java/com/overdrive/app/navmap/RoadSenseMapActivity.kt");
        for (String call : new String[] {"registerListener(", "unregisterListener(", "requestLocationUpdates(",
                "removeUpdates(", "isProviderEnabled(", "ImuSource.resolve("}) {
            int at = -1;
            while ((at = map.indexOf(call, at + 1)) >= 0) {
                String fn = enclosingFunction(map, at);
                assertTrue(call + " in " + fn, fn.equals("registerGyro") || fn.equals("subscribeDirectGps")
                        || fn.equals("stopGyroFusion") || fn.equals("stopDirectGps"));
            }
        }
        // and those run on the tap's and the subscription's own threads
        assertTrue(map.contains("h.post { if (gen == gyroGen) registerGyro(app, h, gen) }"));
        assertTrue(map.contains("h.post { if (gen == gpsGen) subscribeDirectGps(app, t.looper, gen) }"));
        String stopGyro = body(map, "private fun stopGyroFusion()");
        assertTrue(stopGyro.indexOf("h?.post {") < stopGyro.indexOf("unregisterListener("));
        String stopGps = body(map, "private fun stopDirectGps()");
        assertTrue(stopGps.indexOf("h?.post {") < stopGps.indexOf("removeUpdates("));
    }

    @Test
    public void theTileCacheLimitIsSetBeforeTheMapsFirstRequest() throws Exception {
        String map = read("app/src/main/java/com/overdrive/app/navmap/RoadSenseMapActivity.kt");
        String create = body(map, "override fun onCreate(savedInstanceState: Bundle?)");
        int limit = create.indexOf("MapTilePrefetcher.configureAmbientCache(applicationContext)");
        assertTrue(limit > create.indexOf("MapLibre.getInstance(this)"));
        assertTrue(limit < create.indexOf("setContentView("));
        assertTrue(limit < create.indexOf("mapView.getMapAsync"));
    }

    @Test
    public void aHiddenPaneMapDrawsNothingAndOnlyTheShellDaemonMayHideIt() throws Exception {
        String map = read("app/src/main/java/com/overdrive/app/navmap/RoadSenseMapActivity.kt");
        assertTrue(body(map, "private fun startMotionFollow()").contains("if (drawingPaused) return"));
        assertTrue(body(map, "private fun followIdleCamera(").contains("if (drawingPaused) return"));
        assertTrue(body(map, "private fun startIdleFollow()").contains("paneShown.hidden"));
        String register = body(map, "private fun registerPaneVisibility()");
        assertTrue(register.contains("MapPaneVisibility.SENDER_PERMISSION, mainHandler)"));
        assertEquals("android.permission.DUMP", com.overdrive.app.navmap.MapPaneVisibility.SENDER_PERMISSION);
        // the word goes to OverDrive's registered receiver only: nothing starts for it
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/PaneMap.java");
        String intent = pane.substring(pane.indexOf("static android.content.Intent shownIntent("));
        assertTrue(intent.contains(".setPackage(CORE)"));
        assertTrue(intent.contains("FLAG_RECEIVER_REGISTERED_ONLY"));
    }

    @Test
    public void aRefusedScreenIsThePanesOwnByTaskOrPackage() {
        // its task, as when Android took the app's whole task to the head unit (launchToSide)
        assertTrue(PaneTasks.refusedOwn(42, 42, "com.waze", "com.waze", "com.waze"));
        // a new task of its own package (an activity of the app started in a task of its own)
        assertTrue(PaneTasks.refusedOwn(57, 42, "com.waze", "com.waze", "com.waze"));
        // the app's task with another app's screen on top (a chooser in its task): its base is the pane's app
        assertTrue(PaneTasks.refusedOwn(57, 42, "com.waze", "android", "com.waze"));
        // another app opened from it (a browser for a link) is not
        assertFalse(PaneTasks.refusedOwn(57, 42, "com.waze", "com.android.chrome", "com.android.chrome"));
        assertFalse(PaneTasks.refusedOwn(57, 42, null, "com.waze", "com.waze"));
        assertFalse(PaneTasks.refusedOwn(57, -1, "com.waze", null, null));
    }

    @Test
    public void aRefusedScreenComesBackOnlyForTheAppThePaneRuns() {
        int running = PanesContract.PHASE_RUNNING;
        assertNull(PaneTasks.refusedStays(false, running, true, true, 0, 8));
        assertNull(PaneTasks.refusedStays(false, PanesContract.PHASE_LAUNCHING, true, true, 0, 8));
        // the watchdog already saw it leave a moment before the notice
        assertNull(PaneTasks.refusedStays(false, PanesContract.PHASE_MOVED, true, true, 7, 8));
        assertEquals("another app", PaneTasks.refusedStays(false, running, true, false, 0, 8));
        assertEquals("a phone projection app", PaneTasks.refusedStays(true, running, true, true, 0, 8));
        assertEquals("Full screen was asked",
                PaneTasks.refusedStays(false, PanesContract.PHASE_PROMOTED, true, true, 0, 8));
        assertEquals("the pane holds no app", PaneTasks.refusedStays(false, running, false, true, 0, 8));
        assertEquals("the pane's app is not running here",
                PaneTasks.refusedStays(false, PanesContract.PHASE_ENDED, true, true, 0, 8));
        // an app that keeps opening there stays there, never a tug of war
        assertEquals("it came back 8 times this minute", PaneTasks.refusedStays(false, running, true, true, 8, 8));
    }

    @Test
    public void aRefusedScreenRightAfterTheDriversTapOrTypingIsTheDriversDoing() {
        long now = 100_000L;
        long w = Pane.USER_ACTION_MS;
        // a tap in the pane just before (an edit in Waze opening its next screen)
        assertEquals("after a tap in the pane 420 ms before", PaneTasks.refusedCause(now - 420, 0L, now, w));
        assertEquals("after a tap in the pane 3000 ms before", PaneTasks.refusedCause(now - w, 0L, now, w));
        // typing with the keyboard up, the last tap long ago (a search sent from the keyboard)
        assertEquals("while its keyboard was up", PaneTasks.refusedCause(now - 20_000, now - 800, now, w));
        // the tap wins when both are recent
        assertEquals("after a tap in the pane 10 ms before", PaneTasks.refusedCause(now - 10, now - 5, now, w));
        // nothing recent, or never: the app opened it by itself
        assertNull(PaneTasks.refusedCause(now - w - 1, now - w - 1, now, w));
        assertNull(PaneTasks.refusedCause(0L, 0L, now, w));
        // a stamp after now (another clock) is not a tap
        assertNull(PaneTasks.refusedCause(now + 50, 0L, now, w));
    }

    @Test
    public void screensTheDriverOpensComeBackUnderACapOfTheirOwn() throws Exception {
        int running = PanesContract.PHASE_RUNNING;
        // editing opens screen after screen: well past the 8 an app opening them by itself gets
        assertNull(PaneTasks.refusedStays(false, running, true, true, 39, 40));
        assertEquals("it came back 40 times this minute", PaneTasks.refusedStays(false, running, true, true, 40, 40));
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/Pane.java");
        String refused = pane.substring(pane.indexOf("void launchRefused("));
        refused = refused.substring(0, refused.indexOf("\n    }\n"));
        assertTrue(refused.contains("PaneTasks.refusedCause(touchedAt, imeAt, now, USER_ACTION_MS)"));
        assertTrue(refused.contains("byUser ? refusedUserTakes : refusedTakes, byUser ? REFUSED_USER_TAKES : REFUSED_TAKES"));
        assertTrue(pane.contains("private static final int REFUSED_USER_TAKES = 40;"));
        assertTrue(pane.contains("private static final int REFUSED_TAKES = 8;"));
        // a touch sent into the pane stamps the time; the watchdog stamps the keyboard while the pane has it
        String touch = pane.substring(pane.indexOf("void touch(TouchBatch b)"));
        touch = touch.substring(0, touch.indexOf("\n    }\n"));
        assertTrue(touch.contains("touchedAt = SystemClock.uptimeMillis();"));
        assertTrue(pane.contains("if (focused && imeHeight > 0) imeAt = now;"));
        // the minute's reset clears both counts
        assertTrue(refused.contains("refusedUserTakes = 0;"));
    }

    @Test
    public void thePaneWaitsForTheRefusedNoticeBeforeCallingItsAppGoneFullScreen() throws Exception {
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/Pane.java");
        // the stand-in on a task move stamps the wait; the watchdog holds the "moved" call while it runs
        String onHeadUnit = pane.substring(pane.indexOf("void taskOnHeadUnit(int task)"));
        onHeadUnit = onHeadUnit.substring(0, onHeadUnit.indexOf("\n    }\n"));
        assertTrue(onHeadUnit.contains("refusedWaitUntil = now + REFUSED_WAIT_MS"));
        int hold = pane.indexOf("now < refusedWaitUntil");
        int moved = pane.indexOf("state.phase = PanesContract.PHASE_MOVED;");
        assertTrue(hold > 0 && moved > hold);
        // the refused task is moved in as the app this pane holds: no new app, no lost launch state
        String refused = pane.substring(pane.indexOf("void launchRefused("));
        refused = refused.substring(0, refused.indexOf("\n    }\n"));
        assertTrue(refused.contains("moveIn(r)"));
        assertFalse(refused.contains("moveHere("));
        assertFalse(refused.contains("newApp()"));
        String moves = read("app/src/main/java/com/overdrive/app/rails/panes/PaneTaskMoves.java");
        assertTrue(moves.contains("TRANSACTION_onActivityLaunchOnSecondaryDisplayFailed"));
    }

    /** The name of the function (Kotlin {@code fun}) whose body holds index {@code at}. */
    private static String enclosingFunction(String src, int at) {
        int fun = src.lastIndexOf(" fun ", at);
        int open = src.indexOf('(', fun);
        String name = src.substring(fun + 5, open).trim();
        return name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : name;
    }

    /** The source from {@code signature} to the next function at the same indent. */
    private static String body(String src, String signature) {
        int at = src.indexOf(signature);
        assertTrue(signature, at >= 0);
        int next = src.indexOf("\n    private fun ", at + signature.length());
        int next2 = src.indexOf("\n    override fun ", at + signature.length());
        int end = next < 0 ? next2 : next2 < 0 ? next : Math.min(next, next2);
        return src.substring(at, end < 0 ? src.length() : end);
    }

    // ── panesecure: a secure window on a pane's display ────────────────────────────────────────────────────────

    private static String window(String title, int display, String flags, String visibility, boolean surface) {
        return "  Window #2 Window{a1b2c3 u0 " + title + "}:\n"
                + "    mDisplayId=" + display + " stackId=12 mSession=Session{1 2:u0a10123} mClient=android.os.BinderProxy@1\n"
                + "    mOwnerUid=10123 mShowToOwnerOnly=true package=com.example.tv appop=NONE\n"
                + "    mAttrs={(0,0)(fillxfill) sim={adjust=resize} ty=BASE_APPLICATION fmt=TRANSLUCENT wanim=0x1030465\n"
                + "      fl=" + flags + "\n"
                + "      pfl=FORCE_DRAW_STATUS_BAR_BACKGROUND}\n"
                + "    Requested w=1038 h=846 mLayoutSeq=320\n"
                + "    mHasSurface=" + surface + " isReadyForDisplay()=true mWindowRemovalAllowed=false\n"
                + visibility + "\n";
    }

    private static final String SHOWN = "    mViewVisibility=0x0 mHaveFrame=true mObscured=false";
    private static final String GONE = "    mViewVisibility=0x8 mHaveFrame=true mObscured=false";
    private static final String PLAYER = "com.example.tv/com.example.tv.PlayerActivity";
    private static final String SECURE_FLAGS = "LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SECURE SPLIT_TOUCH HARDWARE_ACCELERATED";
    private static final String PLAIN_FLAGS = "LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SPLIT_TOUCH HARDWARE_ACCELERATED";

    @Test
    public void aShownSecureWindowOnThePanesDisplayIsFound() {
        assertEquals(PLAYER, PaneWindows.secureOn(window(PLAYER, 7, SECURE_FLAGS, SHOWN, true), 7));
    }

    @Test
    public void secureWindowsElsewhereHiddenOrWithoutSurfaceAreNot() {
        assertNull("on the head unit", PaneWindows.secureOn(window(PLAYER, 0, SECURE_FLAGS, SHOWN, true), 7));
        assertNull("hidden view", PaneWindows.secureOn(window(PLAYER, 7, SECURE_FLAGS, GONE, true), 7));
        assertNull("no surface", PaneWindows.secureOn(window(PLAYER, 7, SECURE_FLAGS, SHOWN, false), 7));
        assertNull("not secure", PaneWindows.secureOn(window(PLAYER, 7, PLAIN_FLAGS, SHOWN, true), 7));
        assertNull("no dump", PaneWindows.secureOn(null, 7));
        // Android 11's own word on visibility wins over the view's
        assertNull("isVisible=false", PaneWindows.secureOn(window(PLAYER, 7, SECURE_FLAGS, SHOWN + "\n    isVisible=false", true), 7));
    }

    @Test
    public void aLaterSecureWindowIsFoundAfterAPlainOne() {
        String browse = "com.example.tv/com.example.tv.BrowseActivity";
        String dump = "WINDOW MANAGER WINDOWS (dumpsys window windows)\n"
                + window(browse, 7, PLAIN_FLAGS, SHOWN, true) + window(PLAYER, 7, SECURE_FLAGS, SHOWN, true);
        assertEquals(PLAYER, PaneWindows.secureOn(dump, 7));
        // Only the params' own flags line counts, not a later one that names SECURE
        String later = window(browse, 7, PLAIN_FLAGS, SHOWN, true).replace("    Requested w=",
                "      fl=SECURE\n    Requested w=");
        assertNull(PaneWindows.secureOn(later, 7));
    }


    // ── panesecuremirror ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void secureMirrorModesReadTheSwitchLeniently() {
        assertEquals(PaneSecureMirror.MODE_AUTO, PaneSecureMirror.mode(null));
        assertEquals(PaneSecureMirror.MODE_AUTO, PaneSecureMirror.mode(""));
        assertEquals(PaneSecureMirror.MODE_AUTO, PaneSecureMirror.mode("auto"));
        assertEquals(PaneSecureMirror.MODE_AUTO, PaneSecureMirror.mode("whatever"));
        assertEquals(PaneSecureMirror.MODE_ALWAYS, PaneSecureMirror.mode(" Always "));
        assertEquals(PaneSecureMirror.MODE_ALWAYS, PaneSecureMirror.mode("1"));
        assertEquals(PaneSecureMirror.MODE_OFF, PaneSecureMirror.mode("off"));
        assertEquals(PaneSecureMirror.MODE_OFF, PaneSecureMirror.mode("0"));
    }

    @Test
    public void secureMirrorOnlyOnAndroid10And11() {
        assertFalse(PaneSecureMirror.supported(28));
        assertTrue(PaneSecureMirror.supported(29));
        assertTrue(PaneSecureMirror.supported(30));
        assertFalse(PaneSecureMirror.supported(31)); // Android 12: only the system may make a secure display
    }

    @Test
    public void autoMirrorsOnlyARunningSecureAppPaneDrawingIntoItsOutput() {
        String auto = PaneSecureMirror.MODE_AUTO;
        // a secure window in a running app pane: mirrored
        assertTrue(PaneSecureMirror.wanted(auto, 29, true, true, false, false, false, false, false, false));
        // no secure window: as before
        assertFalse(PaneSecureMirror.wanted(auto, 29, false, true, false, false, false, false, false, false));
        // not running, a projection receiver, parked, standing in, a probe watching: never
        assertFalse(PaneSecureMirror.wanted(auto, 29, true, false, false, false, false, false, false, false));
        assertFalse(PaneSecureMirror.wanted(auto, 29, true, true, true, false, false, false, false, false));
        assertFalse(PaneSecureMirror.wanted(auto, 29, true, true, false, true, false, false, false, false));
        assertFalse(PaneSecureMirror.wanted(auto, 29, true, true, false, false, true, false, false, false));
        assertFalse(PaneSecureMirror.wanted(auto, 29, true, true, false, false, false, true, false, false));
        // failed before for this app (or Android refused): the full-screen offer instead
        assertFalse(PaneSecureMirror.wanted(auto, 29, true, true, false, false, false, false, true, false));
        // Android 12
        assertFalse(PaneSecureMirror.wanted(auto, 31, true, true, false, false, false, false, false, false));
        // panecopy: never where panes are copied into their layers: the mirror draws straight into one
        assertFalse(PaneSecureMirror.wanted(auto, 29, true, true, false, false, false, false, false, true));
    }

    @Test
    public void alwaysMirrorsEveryRunningAppPaneAndOffNone() {
        assertTrue(PaneSecureMirror.wanted(PaneSecureMirror.MODE_ALWAYS, 30, false, true, false, false, false, false, false, false));
        assertFalse(PaneSecureMirror.wanted(PaneSecureMirror.MODE_ALWAYS, 30, false, true, false, true, false, false, false, false));
        assertFalse(PaneSecureMirror.wanted(PaneSecureMirror.MODE_OFF, 30, true, true, false, false, false, false, false, false));
    }

    @Test
    public void theMirrorProjectsTheWholeLayerStackOntoTheWholeOutput() {
        org.junit.Assert.assertArrayEquals(new int[] {0, 0, 1038, 846, 0, 0, 1038, 846},
                PaneSecureMirror.projection(1038, 846, 1038, 846));
        // a fixed-size app: the head unit's size into its output of that size (the launcher scales the layer)
        org.junit.Assert.assertArrayEquals(new int[] {0, 0, 1920, 990, 0, 0, 1920, 990},
                PaneSecureMirror.projection(1920, 990, 1920, 990));
        // the frame check reads a small frame of the same shape
        org.junit.Assert.assertArrayEquals(new int[] {0, 0, 1038, 846, 0, 0, 256, 209},
                PaneSecureMirror.projection(1038, 846, PaneSecureMirror.checkSize(1038, 846)[0],
                        PaneSecureMirror.checkSize(1038, 846)[1]));
        org.junit.Assert.assertArrayEquals(new int[] {0, 0, 1, 1, 0, 0, 1, 1}, PaneSecureMirror.projection(0, 0, 0, 0));
    }

    @Test
    public void litShareReadsABlackFrameAsZeroAndAPictureAsLit() {
        int w = 16, h = 16, stride = w * 4;
        java.nio.ByteBuffer black = java.nio.ByteBuffer.allocate(stride * h);
        assertEquals(0f, PaneSecureMirror.litShare(black, w, h, stride, 4), 0.001f);
        java.nio.ByteBuffer half = java.nio.ByteBuffer.allocate(stride * h);
        for (int y = 0; y < h / 2; y++) {
            for (int x = 0; x < w; x++) {
                int o = y * stride + x * 4;
                half.put(o, (byte) 200).put(o + 1, (byte) 120).put(o + 2, (byte) 40).put(o + 3, (byte) 255);
            }
        }
        assertEquals(50f, PaneSecureMirror.litShare(half, w, h, stride, 4), 0.001f);
        // the dark background of a video app (rgb 16,18,24) isn't lit
        java.nio.ByteBuffer dark = java.nio.ByteBuffer.allocate(stride * h);
        for (int o = 0; o < stride * h; o += 4) dark.put(o, (byte) 16).put(o + 1, (byte) 18).put(o + 2, (byte) 24);
        assertEquals(0f, PaneSecureMirror.litShare(dark, w, h, stride, 4), 0.001f);
    }

    private static String read(String relative) throws Exception {
        java.nio.file.Path path = java.nio.file.Paths.get(System.getProperty("user.dir"), relative);
        if (!java.nio.file.Files.exists(path)) path = java.nio.file.Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        return new String(java.nio.file.Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
    }
}
