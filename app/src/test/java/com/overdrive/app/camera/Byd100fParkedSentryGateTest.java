package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import org.junit.Test;

/** #1911: BYD100F parked Surveillance keeps the camera closed unless the owner opts in. */
public class Byd100fParkedSentryGateTest {

    @Test
    public void otherHeadUnitsAreNeverGated() {
        for (boolean optIn : new boolean[] {false, true}) {
            for (boolean accOff : new boolean[] {false, true}) {
                assertTrue(Byd100fParkedSentryGate.allowsParkedCamera(false, optIn, accOff));
            }
        }
    }

    @Test
    public void drivingIsNeverGatedOnByd100f() {
        assertTrue(Byd100fParkedSentryGate.allowsParkedCamera(true, false, false));
        assertTrue(Byd100fParkedSentryGate.allowsParkedCamera(true, true, false));
    }

    @Test
    public void parkedOnByd100fNeedsTheOptIn() {
        assertFalse(Byd100fParkedSentryGate.allowsParkedCamera(true, false, true));
        assertTrue(Byd100fParkedSentryGate.allowsParkedCamera(true, true, true));
    }

    @Test
    public void blockIsLoggedOncePerParkedCycle() {
        Byd100fParkedSentryGate.OncePerCycle once = new Byd100fParkedSentryGate.OncePerCycle();
        assertTrue(once.first(7L));
        assertFalse(once.first(7L));
        assertFalse(once.first(7L));
        assertTrue(once.first(9L));
        assertFalse(once.first(9L));
    }

    @Test
    public void settingKeyAndLogLineAreStable() {
        assertEquals("byd100fParkedSentry", Byd100fParkedSentryGate.KEY_OPT_IN);
        assertEquals("Surveillance parked on BYD100F: camera not opened (opt-in off, #1911)",
                Byd100fParkedSentryGate.BLOCKED_LOG);
    }

    /** The gate must sit in the daemon on every parked arm path, not only in the UI. */
    @Test
    public void daemonGatesTheAccOffDispatchAndTheSingleEnablePath() throws Exception {
        String daemon = read("src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        assertEquals(2, count(daemon,
                "if (com.overdrive.app.camera.Byd100fParkedSentryGate.blocksParkedSurveillance()) {"));

        // enableSurveillanceForAccGeneration: after the master check, before any pipeline start.
        int enable = daemon.indexOf("private static boolean enableSurveillanceForAccGeneration(");
        int enableEnd = daemon.indexOf("private static long captureCurrentAccOffGenerationForSurveillance", enable);
        String body = daemon.substring(enable, enableEnd);
        int master = body.indexOf("master preference is disabled");
        int gate = body.indexOf("Byd100fParkedSentryGate.blocksParkedSurveillance()");
        int start = body.indexOf("pipeline.start(");
        assertTrue(master > 0 && gate > master && start > gate);

        // ACC OFF dispatch: after the master check, before the sentry pipeline start.
        int offMaster = daemon.indexOf("Surveillance NOT enabled in config — skipping auto-start on ACC OFF");
        int offGate = daemon.indexOf("Byd100fParkedSentryGate.blocksParkedSurveillance()", offMaster);
        int sentryStart = daemon.indexOf("Runnable startSentryPipeline", offMaster);
        assertTrue(offMaster > 0 && offGate > offMaster && sentryStart > offGate);

        String oem = read("src/main/java/com/overdrive/app/server/OemDashcamApiHandler.java");
        assertTrue(oem.contains(
                "if (!accOn && com.overdrive.app.camera.Byd100fParkedSentryGate.blocksParkedSurveillance()) {"));

        String recovery = read("src/main/java/com/overdrive/app/camera/Byd100fCameraRecovery.java");
        assertTrue(recovery.contains("Byd100fParkedSentryGate.allowsUnlockReopenNow()"));
    }

    /**
     * AccSentryDaemon: only the surveillance arm intent is gated. The parked holds, including the
     * 409 camera/ISP vote, stay exactly as in the owner's "Sentry off" baseline (#1911).
     */
    @Test
    public void accSentryDaemonGatesOnlyTheArmIntent() throws Exception {
        String daemon = read("src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        int intent = daemon.indexOf("private static Boolean desiredSurveillanceState(boolean parked)");
        int intentEnd = daemon.indexOf("private static boolean applySurveillanceIntentReconciliation(", intent);
        assertTrue(daemon.substring(intent, intentEnd).contains(
                "Byd100fParkedSentryGate.blocksParkedSurveillance()"));
        assertEquals(1, count(daemon, "Byd100fParkedSentryGate."));
        assertTrue(daemon.contains("SENTRY_ISP_NEED_409_SET, 1"));
    }

    @Test
    public void otherHeadUnitsDoNotReadTheSetting() throws Exception {
        String gate = read("src/main/java/com/overdrive/app/camera/Byd100fParkedSentryGate.java");
        int blocks = gate.indexOf("public static boolean blocksParkedSurveillance()");
        int platform = gate.indexOf("if (!DiLink100Platform.isByd100f()) return false;", blocks);
        int optIn = gate.indexOf("isOptedIn()", blocks);
        assertTrue(blocks > 0 && platform > blocks && optIn > platform);
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }
}
