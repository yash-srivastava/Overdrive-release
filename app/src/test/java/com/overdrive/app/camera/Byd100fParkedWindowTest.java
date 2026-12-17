package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.Test;

/** #1911: parked Sentry on BYD100F streams only in the first 4 min after switch-off. */
public class Byd100fParkedWindowTest {

    private static final long W = Byd100fParkedWindow.WINDOW_MS;
    private static final long OFF = 1_000_000L;
    private static final String BOOT = "0123abcd-0123-4567-89ab-0123456789ab";
    private static final String OTHER_BOOT = "ffffffff-0123-4567-89ab-0123456789ab";

    @Test
    public void windowIsFourMinutes() {
        assertEquals(240_000L, W);
    }

    @Test
    public void capOpensUntilFourMinutesAfterTheAccOffEdgeThenEnds() {
        assertEquals(Byd100fParkedWindow.OPEN,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, OFF, OFF));
        assertEquals(Byd100fParkedWindow.OPEN,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, OFF, OFF + W - 1L));
        assertEquals(Byd100fParkedWindow.ENDED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, OFF, OFF + W));
        assertEquals(Byd100fParkedWindow.ENDED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, OFF, OFF + 6 * W));
        assertTrue(Byd100fParkedWindow.closes(Byd100fParkedWindow.ENDED));
        assertFalse(Byd100fParkedWindow.closes(Byd100fParkedWindow.OPEN));
        assertFalse(Byd100fParkedWindow.closes(Byd100fParkedWindow.NOT_GATED));
    }

    @Test
    public void capEndsBeforeTheCarsPowerDownSeenInTheFieldLogs() {
        // 12 Dec log: events 3/5 at 5:21 and 6:09 after switch-off. Both are after the window.
        long earliestPowerDownMs = 5L * 60_000L + 21_000L;
        assertTrue(W < earliestPowerDownMs);
        assertEquals(Byd100fParkedWindow.ENDED, Byd100fParkedWindow.decision(true, Boolean.TRUE,
                true, OFF, OFF + earliestPowerDownMs));
    }

    @Test
    public void nothingChangesAtAccOnWithTheOptInOffOrOnOtherHeadUnits() {
        long late = OFF + 10 * W;
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(true, Boolean.FALSE, true, OFF, late));
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(true, null, true, 0L, late));
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, false, OFF, late));
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(false, Boolean.TRUE, true, OFF, late));
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(false, Boolean.TRUE, true, 0L, late));
    }

    @Test
    public void parkedWithoutAKnownEdgeFailsClosed() {
        assertEquals(Byd100fParkedWindow.EDGE_UNKNOWN,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, 0L, OFF));
        // An edge in the future is not trusted either.
        assertEquals(Byd100fParkedWindow.EDGE_UNKNOWN,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, OFF + 1L, OFF));
        assertTrue(Byd100fParkedWindow.closes(Byd100fParkedWindow.EDGE_UNKNOWN));
        assertEquals(Byd100fParkedWindow.EDGE_UNKNOWN_LOG,
                Byd100fParkedWindow.closeLog(Byd100fParkedWindow.EDGE_UNKNOWN));
        assertEquals(Byd100fParkedWindow.WINDOW_END_LOG,
                Byd100fParkedWindow.closeLog(Byd100fParkedWindow.ENDED));
    }

    @Test
    public void anAccOnNotAdmittedYetNeverStartsTheHold() {
        // AccMonitor saw ACC ON after the switch-off: no hold (it would never end).
        assertTrue(Byd100fParkedWindow.accOnSinceSwitchOff(OFF + W + 5L, OFF, OFF));
        // Restarted daemon, edge unknown, ACC ON seen: same.
        assertTrue(Byd100fParkedWindow.accOnSinceSwitchOff(OFF, 0L, 0L));
        // The ACC ON that ended the drive before this switch-off: hold allowed.
        assertFalse(Byd100fParkedWindow.accOnSinceSwitchOff(OFF - 60_000L, OFF, OFF));
        // AccMonitor saw ON then OFF again (its own OFF edge is newer): hold allowed.
        assertFalse(Byd100fParkedWindow.accOnSinceSwitchOff(OFF - 5L, 0L, OFF));
        assertFalse(Byd100fParkedWindow.accOnSinceSwitchOff(0L, 0L, 0L));
    }

    @Test
    public void remainingCountsDownFromTheEdge() {
        assertEquals(W, Byd100fParkedWindow.remainingMs(OFF, OFF));
        assertEquals(W - 90_000L, Byd100fParkedWindow.remainingMs(OFF, OFF + 90_000L));
        assertEquals(0L, Byd100fParkedWindow.remainingMs(OFF, OFF + W + 5L));
        assertEquals(0L, Byd100fParkedWindow.remainingMs(0L, OFF));
    }

    @Test
    public void onlyAGenuineOnToOffTransitionStartsAWindow() {
        // ACC ON (FALSE) -> parked: the admission time, or the source edge when earlier.
        assertEquals(OFF, Byd100fParkedWindow.admittedOffEdge(Boolean.FALSE, true, OFF, 0L));
        assertEquals(OFF - 800L,
                Byd100fParkedWindow.admittedOffEdge(Boolean.FALSE, true, OFF, OFF - 800L));
        // A source edge later than the admission would lengthen the window: ignored.
        assertEquals(OFF, Byd100fParkedWindow.admittedOffEdge(Boolean.FALSE, true, OFF, OFF + 5L));
        // First report of a new process while parked: unknown.
        assertEquals(0L, Byd100fParkedWindow.admittedOffEdge(null, true, OFF, OFF));
        // ACC ON clears it.
        assertEquals(0L, Byd100fParkedWindow.admittedOffEdge(Boolean.TRUE, false, OFF, 0L));
        assertEquals(0L, Byd100fParkedWindow.admittedOffEdge(null, false, OFF, 0L));
    }

    @Test
    public void inProcessEdgeWinsOverAnyRecord() {
        assertEquals(OFF, Byd100fParkedWindow.resolveOffEdge(OFF, BOOT, OFF - 50_000L, BOOT,
                OFF + 1L));
    }

    @Test
    public void restartInsideTheWindowOpensOnlyForTheRemainder() {
        long restartAt = OFF + 100_000L;  // daemon restarted 100 s after switch-off
        long edge = Byd100fParkedWindow.resolveOffEdge(0L, BOOT, OFF, BOOT, restartAt);
        assertEquals(OFF, edge);
        assertEquals(Byd100fParkedWindow.OPEN,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, edge, restartAt));
        assertEquals(W - 100_000L, Byd100fParkedWindow.remainingMs(edge, restartAt));
        assertEquals(Byd100fParkedWindow.ENDED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, edge, OFF + W));
    }

    @Test
    public void restartAfterTheWindowDoesNotOpen() {
        long restartAt = OFF + 27L * 60_000L;  // 12 Dec log: restart 27 min after switch-off
        long edge = Byd100fParkedWindow.resolveOffEdge(0L, BOOT, OFF, BOOT, restartAt);
        assertEquals(Byd100fParkedWindow.ENDED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, edge, restartAt));
    }

    @Test
    public void restartWithoutAUsableRecordDoesNotOpen() {
        long now = OFF + 10_000L;
        // No record, another boot, unknown boot, a future edge or a missing value: unknown.
        assertEquals(0L, Byd100fParkedWindow.resolveOffEdge(0L, null, -1L, BOOT, now));
        assertEquals(0L, Byd100fParkedWindow.resolveOffEdge(0L, OTHER_BOOT, OFF, BOOT, now));
        assertEquals(0L, Byd100fParkedWindow.resolveOffEdge(0L, BOOT, OFF, null, now));
        assertEquals(0L, Byd100fParkedWindow.resolveOffEdge(0L, BOOT, now + 1L, BOOT, now));
        assertEquals(0L, Byd100fParkedWindow.resolveOffEdge(0L, BOOT, -1L, BOOT, now));
        assertEquals(Byd100fParkedWindow.EDGE_UNKNOWN,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, 0L, now));
    }

    @Test
    public void aStaleRecordFromAnEarlierCycleOnlyShortensTheWindow() {
        // The record still holds the 14:41 switch-off; the car was switched off again at 15:13
        // while the daemon was down. The older edge closes at once, never later than the real one.
        long staleEdge = OFF;
        long realEdge = OFF + 32L * 60_000L;
        long now = realEdge + 30_000L;
        long edge = Byd100fParkedWindow.resolveOffEdge(0L, BOOT, staleEdge, BOOT, now);
        assertEquals(Byd100fParkedWindow.ENDED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, edge, now));
    }

    @Test
    public void recordRoundTripsTheEdgeUnderItsOwnHeader() throws Exception {
        File dir = Files.createTempDirectory("byd100f-window").toFile();
        File f = new File(dir, Byd100fParkedWindow.FILE_NAME);
        Byd100fPowerDownMarker record =
                new Byd100fPowerDownMarker(f, Byd100fParkedWindow.HEADER);
        assertEquals(-1L, record.readValue());
        assertTrue(record.write(BOOT, OFF));
        assertEquals(BOOT, record.readBootId());
        assertEquals(OFF, record.readValue());
        // The power-down marker format does not accept it, and vice versa.
        assertEquals(null, new Byd100fPowerDownMarker(f).readBootId());
        File pd = new File(dir, Byd100fPowerDownMarker.FILE_NAME);
        assertTrue(new Byd100fPowerDownMarker(pd).write(BOOT, 7L));
        assertEquals(-1L, new Byd100fPowerDownMarker(pd, Byd100fParkedWindow.HEADER).readValue());
        assertEquals(7L, new Byd100fPowerDownMarker(pd).readValue());
        assertTrue(record.clear());
        assertTrue(new Byd100fPowerDownMarker(pd).clear());
        assertTrue(dir.delete());
    }

    @Test
    public void windowIsWiredIntoTheColdOpenTheWatchdogAndTheNoVideoEvent() throws Exception {
        String gpu = new String(Files.readAllBytes(new File(root(),
                "app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        int start = gpu.indexOf("private void startCamera() throws Exception {");
        int gate = gpu.indexOf("Byd100fCameraRecovery.parkedWindowNow(nowElapsed);", start);
        assertTrue(gate > start
                && gate < gpu.indexOf("AvcHalWarmup.warmupBeforeColdOpen(", start));
        assertTrue(gpu.contains("if (byd100fRecovery) byd100fParkedWindowTick(nowElapsed);"));
        int note = gpu.indexOf("private void noteByd100fNoVideoEvent(int eventType) {");
        int close = gpu.indexOf("handler.post(() -> closeForParkedPowerDown(openSeq));", note);
        assertTrue(close > note && close < gpu.indexOf("POWER_DOWN_VERIFY_MS", note));
    }

    private static File root() {
        File dir = new File("").getAbsoluteFile();
        while (dir != null && !new File(dir, "app/src/main").isDirectory()) {
            dir = dir.getParentFile();
        }
        return dir;
    }

    @Test
    public void firstParkedNoVideoEventClosesAtOnceWithTheOptIn() {
        assertEquals(Byd100fCameraRecovery.NO_VIDEO_CLOSE_NOW,
                Byd100fCameraRecovery.noVideoAction(true, false, true));
    }

    @Test
    public void withoutTheOptInTheFrameCheckIsKept() {
        assertEquals(Byd100fCameraRecovery.NO_VIDEO_VERIFY,
                Byd100fCameraRecovery.noVideoAction(true, false, false));
    }

    @Test
    public void noVideoEventsAtAccOnOrAfterThePowerDownDoNothingHere() {
        assertEquals(Byd100fCameraRecovery.NO_VIDEO_IGNORE,
                Byd100fCameraRecovery.noVideoAction(false, false, true));
        assertEquals(Byd100fCameraRecovery.NO_VIDEO_IGNORE,
                Byd100fCameraRecovery.noVideoAction(false, false, false));
        assertEquals(Byd100fCameraRecovery.NO_VIDEO_IGNORE,
                Byd100fCameraRecovery.noVideoAction(true, true, true));
    }

    // --- #1911 test switch: byd100fParkedNoTimeLimit lifts the 4-min cap ---

    @Test
    public void testSwitchKeyName() {
        assertEquals("byd100fParkedNoTimeLimit", Byd100fParkedSentryGate.KEY_NO_TIME_LIMIT);
        assertEquals("BYD100F parked test: 4-minute limit lifted (#1911)",
                Byd100fParkedWindow.NO_LIMIT_LOG);
    }

    @Test
    public void testSwitchOnLiftsTheCapPastFourMinutes() {
        for (long now : new long[] {OFF, OFF + W - 1L, OFF + W, OFF + 6 * W, OFF + 100 * W}) {
            int d = Byd100fParkedWindow.decision(true, Boolean.TRUE, true, true, OFF, now);
            assertEquals(Byd100fParkedWindow.LIFTED, d);
            assertFalse(Byd100fParkedWindow.closes(d));
        }
    }

    @Test
    public void testSwitchOnAlsoSkipsTheUnknownEdgeFailClose() {
        // No window to time, so a daemon restarted while parked is not closed by the cap.
        assertEquals(Byd100fParkedWindow.LIFTED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, true, 0L, OFF));
        assertEquals(Byd100fParkedWindow.LIFTED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, true, OFF + 1L, OFF));
    }

    @Test
    public void testSwitchOffIsTodaysCapExactly() {
        long[] edges = {0L, OFF, OFF + 1L};
        long[] nows = {OFF, OFF + W - 1L, OFF + W, OFF + 6 * W};
        Boolean[] accs = {Boolean.TRUE, Boolean.FALSE, null};
        for (boolean applies : new boolean[] {true, false}) {
            for (Boolean acc : accs) {
                for (boolean optIn : new boolean[] {true, false}) {
                    for (long edge : edges) {
                        for (long now : nows) {
                            assertEquals(
                                    Byd100fParkedWindow.decision(applies, acc, optIn, edge, now),
                                    Byd100fParkedWindow.decision(applies, acc, optIn, false,
                                            edge, now));
                        }
                    }
                }
            }
        }
        assertEquals(Byd100fParkedWindow.ENDED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, true, false, OFF, OFF + W));
    }

    @Test
    public void testSwitchHasNoEffectWithoutTheOptIn() {
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(true, Boolean.TRUE, false, true, OFF, OFF + 6 * W));
    }

    @Test
    public void testSwitchHasNoEffectOnOtherHeadUnitsOrAtAccOn() {
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(false, Boolean.TRUE, true, true, OFF, OFF + 6 * W));
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(true, Boolean.FALSE, true, true, OFF, OFF + 6 * W));
        assertEquals(Byd100fParkedWindow.NOT_GATED,
                Byd100fParkedWindow.decision(true, null, true, true, OFF, OFF + 6 * W));
    }

    @Test
    public void testSwitchKeepsTheImmediateCloseAtTheFirstParkedEvent() {
        // The switch only touches the window: event 3/5 parked with the opt-in still closes now.
        assertEquals(Byd100fCameraRecovery.NO_VIDEO_CLOSE_NOW,
                Byd100fCameraRecovery.noVideoAction(true, false, true));
    }
}
