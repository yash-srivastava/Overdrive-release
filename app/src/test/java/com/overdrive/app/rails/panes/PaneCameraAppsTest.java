package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * panecam: BYD's camera view never runs in a pane. On a Sealion 7 (2026-12-18) com.byd.avm put in a pane drew nothing,
 * ended by itself, was read as the pane's app leaving when BYD opened it on the head unit, and was started in the pane
 * again. Every way into a pane refuses it now: a start or a take-back, a screen opened for a start, a demote, and a
 * screen Android put on the head unit.
 */
public class PaneCameraAppsTest {

    @Test
    public void aStartOrATakeBackOfItIsRefusedBeforeAnythingRuns() throws IOException {
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/Pane.java");
        String launch = between(pane, "    void launch(PaneApp a) {", "\n    }\n");
        assertOrdered(launch, "CameraApps.isCameraApp(a.packageName)", "refuseCamera(a);", "APP_TAKE_BACK",
                "PaneTasks.start(");
        String refuse = between(pane, "    private void refuseCamera(PaneApp a) {", "\n    }\n");
        assertTrue(refuse.contains("set(PanesContract.PHASE_REFUSED, PanesContract.REASON_CAMERA_VIEW)"));
        // nothing starts or moves here, and nothing of it stays
        assertFalse(refuse.contains("PaneTasks.start("));
        assertFalse(refuse.contains("moveRoot("));
        assertTrue(refuse.contains("moveOthersOut(before, null)"));
    }

    @Test
    public void noScreenOfItMovesIntoAPane() throws IOException {
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/Pane.java");
        assertOrdered(between(pane, "    private boolean takeOpened(", "\n    }\n"), "cameraOnTop(r)",
                "PaneTasks.moveRoot(r.id, displayId)");
        String back = between(pane, "    private boolean takeBack(", "\n    }\n");
        assertOrdered(back, "CameraApps.isCameraApp(pkg)", "cameraOnTop(r)", "moveHere(r, false)");
        assertOrdered(between(pane, "    void demote(int task, String launcherPackage) {", "\n    }\n"),
                "cameraOnTop(r)", "moveHere(r, receiver)");
        assertOrdered(between(pane, "    void launchRefused(", "\n    }\n"), "CameraApps.isCameraApp(top.getPackageName())",
                "if (cameraOnTop(r))", "moveIn(r)");
    }

    @Test
    public void aCameraScreenOpenedInAPaneGoesToTheHeadUnitAndIsNeverStartedThere() throws IOException {
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/Pane.java");
        // the watchdog never names it the pane's app: it goes to the head unit, in front
        String watch = between(pane, "    void watch(@Nullable List<PaneTasks.Root> roots", "\n    }\n");
        assertOrdered(watch, "PaneTasks.Root top = topRoot(roots);", "if (top != null && cameraOnTop(top)) {",
                "evictCamera(top, now);", "state.phase = PanesContract.PHASE_RUNNING;");
        assertTrue(between(pane, "    private void evictCamera(", "\n    }\n")
                .contains("PaneTasks.moveRoot(r.id, Display.DEFAULT_DISPLAY)"));
        // and the self-heal has nothing of it to start
        assertTrue(between(pane, "    private Intent startIntent() {", "\n    }\n")
                .contains("if (pkg == null || CameraApps.isCameraApp(pkg)) return null;"));
    }

    @Test
    public void theHomeIsNeverFocusedOverTheCameraView() throws IOException {
        // focusing the home's task brings it in front (split screen asks for it once its pane opens)
        String host = read("app/src/main/java/com/overdrive/app/rails/panes/PaneHost.java");
        assertOrdered(between(host, "        public void focusHome(int task) {", "\n        }\n"),
                "if (cameraInFront(PaneTasks.roots()))", "return;", "PaneTasks.focusTask(");
    }

    @Test
    public void theSelfHealSeesItThroughTheSharedList() throws IOException {
        String priority = read("app/src/main/java/com/overdrive/app/priority/ReversePriority.java");
        assertTrue(priority.contains("return com.overdrive.rails.CameraApps.isCameraApp(pkg);"));
        String host = read("app/src/main/java/com/overdrive/app/rails/panes/PaneHost.java");
        assertTrue(between(host, "    private void followView(", "\n    }\n")
                .contains("com.overdrive.app.priority.ReversePriority.isCameraApp(f.top.getPackageName())"));
    }

    private static void assertOrdered(String text, String... parts) {
        int at = -1;
        for (String p : parts) {
            int i = text.indexOf(p, at + 1);
            assertTrue("missing or out of order: " + p, i > at);
            at = i;
        }
    }

    private static String between(String text, String start, String end) {
        int s = text.indexOf(start);
        assertTrue("missing: " + start, s >= 0);
        int e = text.indexOf(end, s + start.length());
        assertTrue("no end after: " + start, e > s);
        return text.substring(s, e);
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
