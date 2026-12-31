package com.overdrive.app.proximity;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Back to monitoring after an event (or at the start), the camera drops to the monitor rate at once instead of at the
 * next 30 s profile check (2026-12-16 drive: 15 fps for 23 s after an event, about 60 s after ACC on).
 */
public class ProximityMonitorCameraRateTest {

    private static final String PGC =
            "app/src/main/java/com/overdrive/app/proximity/ProximityGuardController.java";
    private static final String RMM =
            "app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java";

    @Test
    public void enteringTheMonitorAsksForTheCameraProfile() throws Exception {
        String pgc = read(PGC);
        String entry = between(pgc, "logger.info(\"Entered MONITORING state", "case RECORDING:");
        assertTrue(entry.contains("applyMonitorProfile();"));
        assertTrue(entry.contains("requestCameraProfile();"));
        // The event entry snaps the camera up itself; only the monitor entry waits on the profile.
        String event = between(pgc, "logger.info(\"Entered RECORDING state\");", "case POST_RECORD:");
        assertFalse(event.contains("requestCameraProfile();"));
    }

    @Test
    public void theProfileRunsOnItsOwnThreadNotTheTriggerScheduler() throws Exception {
        // A profile change can call the vendor HAL inline, and a wedged HAL must not hold up the scheduler that
        // delivers the radar and blind-spot triggers, nor run under the controller's lock.
        String pgc = read(PGC);
        String request = between(pgc, "private void requestCameraProfile()", "\n    }\n");
        assertFalse(request.contains("scheduler"));
        String rmm = read(RMM);
        String wiring = between(rmm, "proximityController.setCameraProfileListener(", ";\n");
        assertTrue(wiring.contains("cameraProfileExecutor"));
        assertTrue(wiring.contains("reconcileCameraProfile"));
    }

    private static String between(String source, String start, String end) {
        int a = source.indexOf(start);
        assertTrue("missing " + start, a >= 0);
        int b = source.indexOf(end, a + start.length());
        assertTrue("missing " + end, b > a);
        return source.substring(a, b);
    }

    private static String read(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) p = java.nio.file.Paths.get("..").resolve(path);
        return new String(java.nio.file.Files.readAllBytes(p), "UTF-8");
    }
}
