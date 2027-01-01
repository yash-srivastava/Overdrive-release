package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * OverDrive starts BYD's camera app (com.byd.avc) itself only parked: in R, N or D no {@code am start}, whether the
 * probe found it absent or couldn't tell; in P or with ACC off it does, as before. Bringing a running one to the front
 * only with ACC off; never anything over BYD's camera view. And every start and force-stop in {@link AvcHalWarmup}
 * asks first.
 */
public class AvcHalWarmupLaunchGateTest {
    private static final int P = GearMonitor.GEAR_P;
    private static final int D = GearMonitor.GEAR_D;
    private static final int[] DRIVING = {GearMonitor.GEAR_R, GearMonitor.GEAR_N, D, GearMonitor.GEAR_M,
            GearMonitor.GEAR_S};
    private static final String[] DRIVING_NAMES = {"R", "N", "D", "M", "S"};

    private static AvcLaunchGate.Car accOn(int gear) {
        return new AvcLaunchGate.Car(false, gear, Boolean.FALSE);
    }

    private static AvcLaunchGate.Car accOff(int gear) {
        return new AvcLaunchGate.Car(true, gear, Boolean.FALSE);
    }

    /** The probe found com.byd.avc absent, or couldn't tell: both are "not running" to the cold open. */
    private static final boolean ABSENT_OR_UNKNOWN = true;
    private static final boolean RUNNING = false;

    // ── The cold open ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void inRNOrDTheColdOpenRunsNoAmStartWhetherTheProbeSaidAbsentOrUnknown() {
        for (int i = 0; i < DRIVING.length; i++) {
            AvcLaunchGate.ColdOpen c = AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, false, accOn(DRIVING[i]));
            assertFalse(DRIVING_NAMES[i], c.start);
            assertFalse(c.bringToFront);
            assertEquals("the car is in " + DRIVING_NAMES[i], c.refusal);
            assertFalse(c.recoveryRefused);
        }
    }

    @Test
    public void parkedOrWithAccOffTheColdOpenRunsAmStart() {
        AvcLaunchGate.ColdOpen inP = AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, false, accOn(P));
        assertTrue(inP.start);
        assertFalse(inP.bringToFront);
        assertNull(inP.refusal);
        // ACC off is parked whatever gear was last read (the gear monitor stops with ACC).
        assertTrue(AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, false, accOff(-1)).start);
        assertTrue(AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, false, accOff(D)).start);
    }

    @Test
    public void aRunningAppIsLeftAlone() {
        for (int gear : new int[]{P, D, -1}) {
            AvcLaunchGate.ColdOpen c = AvcLaunchGate.coldOpen(RUNNING, false, accOn(gear));
            assertFalse(c.start);
            assertNull(c.refusal);
        }
        assertFalse(AvcLaunchGate.coldOpen(RUNNING, false, accOff(P)).start);
    }

    @Test
    public void theGearUnknownWithAccOnStartsNothing() {
        AvcLaunchGate.ColdOpen c = AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, false, accOn(-1));
        assertFalse(c.start);
        assertEquals("the gear is unknown and ACC is on", c.refusal);
        assertFalse(AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, false, accOn(Integer.MIN_VALUE)).start);
    }

    // ── The frame-dead recovery ("bringing com.byd.avc to the front") ───────────────────────────────────────────

    @Test
    public void theRecoveryBringsItToTheFrontOnlyWithAccOff() {
        AvcLaunchGate.ColdOpen off = AvcLaunchGate.coldOpen(RUNNING, true, accOff(P));
        assertTrue(off.start);
        assertTrue(off.bringToFront);

        for (int gear : new int[]{P, D, -1}) {
            AvcLaunchGate.ColdOpen on = AvcLaunchGate.coldOpen(RUNNING, true, accOn(gear));
            assertFalse("ACC on, gear " + gear, on.start);
            assertEquals("ACC is on", on.refusal);
            assertTrue(on.recoveryRefused);
        }
        // Absent with ACC on: in P a plain cold-open start (not the recovery), in D none.
        AvcLaunchGate.ColdOpen absentInP = AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, true, accOn(P));
        assertTrue(absentInP.start);
        assertFalse(absentInP.bringToFront);
        AvcLaunchGate.ColdOpen absentInD = AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, true, accOn(D));
        assertFalse(absentInD.start);
        assertEquals("the car is in D", absentInD.refusal);
    }

    // ── Keep-alive, force-restart, BYD's view ────────────────────────────────────────────────────────────────────

    @Test
    public void theKeepAliveAndTheForceRestartOnlyParked() {
        for (AvcLaunchGate.Kind kind : new AvcLaunchGate.Kind[]{AvcLaunchGate.Kind.KEEP_ALIVE,
                AvcLaunchGate.Kind.FORCE_RESTART}) {
            for (int i = 0; i < DRIVING.length; i++) {
                assertEquals(kind + " " + DRIVING_NAMES[i], "the car is in " + DRIVING_NAMES[i],
                        AvcLaunchGate.refusal(kind, accOn(DRIVING[i])));
            }
            assertNull(AvcLaunchGate.refusal(kind, accOn(P)));
            assertNull(AvcLaunchGate.refusal(kind, accOff(-1)));
            assertEquals("the gear is unknown and ACC is on", AvcLaunchGate.refusal(kind, accOn(-1)));
            // A top activity that can't be read stops nothing by itself.
            assertNull(AvcLaunchGate.refusal(kind, new AvcLaunchGate.Car(false, P, null)));
        }
    }

    @Test
    public void nothingOverBydsCameraView() {
        AvcLaunchGate.Car viewUp = new AvcLaunchGate.Car(true, P, Boolean.TRUE);
        for (AvcLaunchGate.Kind kind : AvcLaunchGate.Kind.values()) {
            assertEquals(kind.name(), "BYD's camera view is up", AvcLaunchGate.refusal(kind, viewUp));
        }
        assertFalse(AvcLaunchGate.coldOpen(ABSENT_OR_UNKNOWN, false, viewUp).start);
        assertFalse(AvcLaunchGate.coldOpen(RUNNING, true, viewUp).start);
    }

    // ── The HAL settle wait (#2898) ──────────────────────────────────────────────────────────────────────────────

    @Test
    public void onlyDriveModesOwnStartShortensTheSettleWait() {
        long full = 4_000L; // AvcHalWarmup.HAL_WARMUP_DELAY_MS
        // Drive start, nothing started here, BYD's view known down, ACC on long enough: the camera opens at once.
        assertEquals(0L, AvcHalWarmup.settleWaitMs(true, false, Boolean.FALSE, false, full));
        assertEquals(0L, AvcHalWarmup.settleWaitMs(true, false, Boolean.FALSE, false, 60_000L));
        // ACC came on 1.5 s ago: only the rest of the wait.
        assertEquals(2_500L, AvcHalWarmup.settleWaitMs(true, false, Boolean.FALSE, false, 1_500L));
        // Any other cold open, a start here, BYD's view up or unreadable, BYD100F, or no real ACC-on edge: full wait.
        assertEquals(full, AvcHalWarmup.settleWaitMs(false, false, Boolean.FALSE, false, 60_000L));
        assertEquals(full, AvcHalWarmup.settleWaitMs(true, true, Boolean.FALSE, false, 60_000L));
        assertEquals(full, AvcHalWarmup.settleWaitMs(true, false, Boolean.TRUE, false, 60_000L));
        assertEquals(full, AvcHalWarmup.settleWaitMs(true, false, null, false, 60_000L));
        assertEquals(full, AvcHalWarmup.settleWaitMs(true, false, Boolean.FALSE, true, 60_000L));
        assertEquals(full, AvcHalWarmup.settleWaitMs(true, false, Boolean.FALSE, false, -1L));
    }

    @Test
    public void theAccTermCountsOnlyARealOffToOnEdge() throws IOException {
        assertEquals(-1L, AvcHalWarmup.accOnForMs(true, 0L, 10_000L)); // first ON report: no edge
        assertEquals(-1L, AvcHalWarmup.accOnForMs(false, 5_000L, 10_000L));
        assertEquals(5_000L, AvcHalWarmup.accOnForMs(true, 5_000L, 10_000L));
        String acc = read("app/src/main/java/com/overdrive/app/monitor/AccMonitor.java");
        assertTrue(acc.contains("if (isAccOn && previousEdgeState == 0) lastAccOffToOnEdgeElapsedMs"));
    }

    @Test
    public void theSettleCheckSitsBetweenTheLaunchDecisionAndTheWait() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/camera/AvcHalWarmup.java");
        assertOrdered(method(src, "public boolean warmupAndWait(\n            java.util.function.BooleanSupplier stillRequired, boolean driveStart)",
                        "\n    private static boolean isWarmupStillRequired("),
                "final AvcLaunchGate.Car car = AvcLaunchGate.Car.now();",
                "AvcLaunchGate.coldOpen(",
                "launched = launchAvc();",
                "AVC warmup owner retired after launch decision",
                "final long settleMs = settleWaitMs(driveStart, launchAttempted, car.viewUp,",
                "lastWarmupCompletedNanos = System.nanoTime();",
                "return true;",
                "Thread.sleep(settleMs)");
        // Only Drive mode's start passes the flag; every other cold open keeps the full wait.
        String rmm = read("app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java");
        assertTrue(rmm.contains("avcWarmup.warmupAndWait(stillRequired, mode == Mode.DRIVE_MODE)"));
        assertTrue(src.contains("return COLD_OPEN_WARMUP.warmupAndWait(stillRequired);"));
    }

    // ── Every start and force-stop asks first ────────────────────────────────────────────────────────────────────

    @Test
    public void everyAmStartAndForceStopInAvcHalWarmupAsksTheGateFirst() throws IOException {
        String src = read("app/src/main/java/com/overdrive/app/camera/AvcHalWarmup.java");
        // No new way to start or stop it without a gate below.
        assertEquals(3, count(src, "Runtime.getRuntime().exec(avcLaunchCmd())"));
        assertEquals(2, count(src, "\"am force-stop com.byd.avc\""));
        assertEquals(3, count(src, "launchAvc()") - count(src, "private boolean launchAvc()"));
        assertFalse("the old parked test is gone (P with ACC on no longer brings it forward)",
                src.contains("isParkedForRecoveryLaunch"));

        assertOrdered(method(src, "public boolean warmupAndWait(\n            java.util.function.BooleanSupplier stillRequired)",
                        "\n    private static boolean isWarmupStillRequired("),
                "AvcProbeResult beforeLaunch = probeAvcProcess();",
                "AvcLaunchGate.coldOpen(",
                "beforeLaunch.state != AvcProbeState.RUNNING",
                "boolean launchAttempted = start.start;",
                "if (launchAttempted) {",
                "launched = launchAvc();",
                "forceRestartAvc(stillRequired)");
        assertOrdered(method(src, "private void startKeepAliveWorkerLocked",
                        "\n    private void scheduleKeepAliveHandoffLocked"),
                "confirmAvcAbsent(probe)",
                "AvcLaunchGate.refusal(AvcLaunchGate.Kind.KEEP_ALIVE",
                "continue;",
                "boolean launched = launchAvc();");
        assertOrdered(method(src, "private boolean forceRestartAvc(", "\n    /**\n     * Static counterpart"),
                "AvcLaunchGate.refusal(AvcLaunchGate.Kind.FORCE_RESTART",
                "return false;",
                "\"am force-stop com.byd.avc\"",
                "launchAvc();  // restart");
        assertOrdered(method(src, "private static void forceRestartAvcStatic(",
                        "\n    // ==================== AVC PROCESS PROBE"),
                "AvcLaunchGate.refusal(AvcLaunchGate.Kind.FORCE_RESTART",
                "return;",
                "\"am force-stop com.byd.avc\"",
                "exec(avcLaunchCmd())");
        assertOrdered(method(src, "public static boolean ensureAvcAlive() {", "\n    private static void terminateProcess("),
                "confirmAvcAbsent(probe)",
                "AvcLaunchGate.refusal(AvcLaunchGate.Kind.KEEP_ALIVE",
                "return false;",
                "exec(avcLaunchCmd())");
        assertOrdered(method(src, "private static boolean isRecoveryLaunchDue(", "\n    /** WARMUP_LANE. The marker"),
                "return AvcLaunchGate.accKnownOff();");
    }

    // ── Source helpers ───────────────────────────────────────────────────────────────────────────────────────────

    private static String method(String source, String start, String end) {
        int from = source.indexOf(start);
        int to = source.indexOf(end, from);
        assertTrue("method start not found: " + start, from >= 0);
        assertTrue("method end not found: " + end, to > from);
        return source.substring(from, to);
    }

    private static void assertOrdered(String source, String... needles) {
        int cursor = -1;
        for (String needle : needles) {
            int next = source.indexOf(needle, cursor + 1);
            assertTrue("missing or out of order: " + needle, next > cursor);
            cursor = next;
        }
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
