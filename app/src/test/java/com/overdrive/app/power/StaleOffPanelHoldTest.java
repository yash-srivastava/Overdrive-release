package com.overdrive.app.power;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** #1831: the panel stays lit when sentry reads OFF with the car plainly on, and only then. */
public class StaleOffPanelHoldTest {

    private static final long ARMED_14_MIN = 14 * 60_000L;
    private static final long NO_RECENT_WAKE = 5 * 60_000L;
    private static final String RMM_PATH = "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java";

    @Test
    public void theReportedNightHoldsOnTheSecondHeartbeatAfterSwitchOn() {
        StaleOffPanelHold hold = new StaleOffPanelHold();
        // Parked: 12.8 V, MCU asleep.
        assertFalse(hold.observe(true, ARMED_14_MIN, 12.8, 0, NO_RECENT_WAKE));
        // Switched on: 13.4 V and the MCU awake on its own, two heartbeats in a row.
        assertFalse(hold.observe(true, ARMED_14_MIN, 13.4, 1, NO_RECENT_WAKE));
        assertTrue(hold.observe(true, ARMED_14_MIN + 30_000L, 13.4, 1, NO_RECENT_WAKE));
        assertTrue(hold.isHolding());
    }

    @Test
    public void neitherSignAloneIsEnough() {
        StaleOffPanelHold rail = new StaleOffPanelHold();
        assertFalse(rail.observe(true, ARMED_14_MIN, 13.4, 0, NO_RECENT_WAKE));
        assertFalse(rail.observe(true, ARMED_14_MIN, 13.4, 0, NO_RECENT_WAKE));
        StaleOffPanelHold mcu = new StaleOffPanelHold();
        assertFalse(mcu.observe(true, ARMED_14_MIN, 12.6, 1, NO_RECENT_WAKE));
        assertFalse(mcu.observe(true, ARMED_14_MIN, 12.6, 1, NO_RECENT_WAKE));
    }

    @Test
    public void sentrysOwnWakeAndAFreshParkDoNotCount() {
        // The MCU is awake because sentry just woke it.
        assertFalse(StaleOffPanelHold.evidence(ARMED_14_MIN, 13.4, 1, 30_000L));
        // Just switched off: the rail and MCU are still up.
        assertFalse(StaleOffPanelHold.evidence(60_000L, 13.4, 1, NO_RECENT_WAKE));
        assertTrue(StaleOffPanelHold.evidence(
                StaleOffPanelHold.MIN_SENTRY_AGE_MS, 13.0, 1, StaleOffPanelHold.OWN_WAKE_GRACE_MS));
    }

    @Test
    public void missingReadingsAreNoEvidence() {
        assertFalse(StaleOffPanelHold.evidence(ARMED_14_MIN, null, 1, NO_RECENT_WAKE));
        assertFalse(StaleOffPanelHold.evidence(ARMED_14_MIN, 13.4, null, NO_RECENT_WAKE));
        assertFalse(StaleOffPanelHold.evidence(ARMED_14_MIN, 13.4, -1, NO_RECENT_WAKE));
    }

    @Test
    public void theHoldEndsAfterTwoQuietHeartbeatsOrOnLeavingSentry() {
        StaleOffPanelHold hold = held();
        // One missing reading doesn't drop it.
        assertTrue(hold.observe(true, ARMED_14_MIN, null, null, NO_RECENT_WAKE));
        assertTrue(hold.observe(true, ARMED_14_MIN, 13.4, 1, NO_RECENT_WAKE));
        // Switched off again: two quiet heartbeats end it.
        assertTrue(hold.observe(true, ARMED_14_MIN, 12.6, 0, NO_RECENT_WAKE));
        assertFalse(hold.observe(true, ARMED_14_MIN, 12.6, 0, NO_RECENT_WAKE));

        StaleOffPanelHold left = held();
        assertFalse(left.observe(false, ARMED_14_MIN, 13.4, 1, NO_RECENT_WAKE));
        assertFalse(left.isHolding());
    }

    @Test
    public void daemonWiresTheHoldIntoTheLegacyPanelPathOnly() throws Exception {
        String d = read(RMM_PATH);
        // Every sentry wake is time-stamped.
        int wake = d.indexOf("pmWakeUp3ArgMethod.invoke(pm, android.os.SystemClock.uptimeMillis(), reasonID, \"ACC_ON\");");
        assertTrue(d.indexOf("lastSentryWakeElapsedMs = android.os.SystemClock.elapsedRealtime();", wake) > wake);
        // Evaluated on the legacy 30 s heartbeat, not on the DiLink 5 one.
        String legacy = between(d, "private static synchronized void startAccStateHeartbeat()",
                "private static synchronized void startDiLink5AccStateHeartbeat()");
        assertTrue(legacy.contains("evaluateStaleOffPanelHold();"));
        String evaluator = between(d, "private static void evaluateStaleOffPanelHold()",
                "private static synchronized void startAccStateHeartbeat()");
        assertTrue(evaluator.contains("!latest.sentryMode || isDilink4CameraMode() || isDilink5CameraMode()"));
        assertTrue(evaluator.contains("boundedDiagnosticHardwareLane.invoke("));
        // It only keeps the panel on; it never publishes an ACC edge.
        assertFalse(evaluator.contains("applyHeartbeatPowerLevel"));
        assertFalse(evaluator.contains("applyValidatedPowerEvent"));
        // The legacy darkening branch respects the hold.
        assertTrue(d.contains(
                "if (!isScreenDeterrentActive() && !isCameraPipelineActive() && !staleOffHold) {"));
    }

    private static StaleOffPanelHold held() {
        StaleOffPanelHold hold = new StaleOffPanelHold();
        hold.observe(true, ARMED_14_MIN, 13.4, 1, NO_RECENT_WAKE);
        assertTrue(hold.observe(true, ARMED_14_MIN, 13.4, 1, NO_RECENT_WAKE));
        return hold;
    }

    private static String between(String s, String start, String end) {
        int a = s.indexOf(start);
        assertTrue("missing " + start, a >= 0);
        int b = s.indexOf(end, a + start.length());
        assertTrue("missing " + end, b > a);
        return s.substring(a, b);
    }

    private static String read(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) p = java.nio.file.Paths.get("..").resolve(path);
        return new String(java.nio.file.Files.readAllBytes(p), "UTF-8");
    }
}
