package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.safekeep.util.NetRoute;

import org.json.JSONObject;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class GovernorBackpressureTest {

    private final SafeKeepConfig cfg = SafeKeepConfig.from(null);

    private static UploadSignals.Snap activeEvent() {
        UploadSignals.Snap s = new UploadSignals.Snap();
        s.eventActive = true;
        s.writing = true;
        return s;
    }

    @Test
    public void healthyEventHoldsMediaAtStartThenAllowsFreshUploads() {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        assertNull(governor.backpressure(cfg, s, 0, 1_000));
        for (int pclass = 1; pclass <= 2; pclass++) {
            assertEquals("event_recording", governor.backpressure(cfg, s, pclass, 10_999));
        }
        for (int pclass = 0; pclass <= 2; pclass++) {
            assertNull(governor.backpressure(cfg, s, pclass, 11_000));
        }
    }

    @Test
    public void eventEdgeAndWritingEdgeRenewTheStartupHold() {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        s.writing = false;
        assertEquals("event_recording", governor.backpressure(cfg, s, 1, 1_000));
        assertNull(governor.backpressure(cfg, s, 1, 11_000));
        s.writing = true;
        assertEquals("event_recording", governor.backpressure(cfg, s, 1, 12_000));
        assertNull(governor.backpressure(cfg, s, 1, 22_000));
        s.eventActive = false;
        assertNull(governor.backpressure(cfg, s, 1, 23_000));
        s.eventActive = true;
        assertEquals("event_recording", governor.backpressure(cfg, s, 1, 24_000));
    }

    @Test
    public void eventOnlyHoldClearsWhenAStartIsAbortedOrAnEventEndsEarly() {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        s.writing = false;
        assertEquals("event_recording", governor.recorderBackpressure(s, 2, true, 1_000));
        s.eventActive = false;
        assertNull(governor.recorderBackpressure(s, 2, true, 2_000));
        s.eventActive = true;
        s.writing = true;
        assertEquals("event_recording", governor.recorderBackpressure(s, 2, false, 3_000));
        s.eventActive = false;
        s.writing = false;
        s.recorderTransition = true;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, true, 4_000));
        s.recorderTransition = false;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, true, 13_999));
        assertNull(governor.recorderBackpressure(s, 2, true, 14_000));
    }

    @Test
    public void recorderSnapshotUsesRecordingLifecycleNotMotionCandidates() throws Exception {
        // Source contract: the GPU engine requires device services to construct.
        String signals = readSource("safekeep/UploadSignals.java");
        String sentry = readSource("surveillance/SurveillanceEngineGpu.java");
        assertTrue(signals.contains("s.eventActive = sentry != null && sentry.isRecordingOrStarting();"));
        assertFalse(signals.contains("sentry.hasActiveMotion()"));
        assertTrue(sentry.contains("volatile boolean recordingStartInFlight"));
        assertTrue(sentry.contains("boolean isRecordingOrStarting() {\n"
                + "        return recordingStartInFlight || recording;"));
        // Quiet-tier motion tracking remains independent of SafeKeep.
        assertTrue(sentry.contains("boolean hasActiveMotion() {\n"
                + "        return firstMotionTime != 0 || recording;"));
    }

    private static String readSource(String relativePath) throws Exception {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path file = dir.resolve("app/src/main/java/com/overdrive/app").resolve(relativePath);
            if (Files.isRegularFile(file)) {
                return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            }
            dir = dir.getParent();
        }
        throw new AssertionError("Missing source: " + relativePath);
    }

    @Test
    public void resumesWholeFileAndDigestReReadsWaitForEventEnd() {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        governor.recorderBackpressure(s, 1, false, 1_000);
        assertNull(governor.recorderBackpressure(s, 1, false, 11_000));
        assertEquals("event_recording", governor.recorderBackpressure(s, 1, true, 11_000));
        assertEquals("event_recording", governor.recorderBackpressure(s, 2, true, 61_000));
        assertNull(governor.recorderBackpressure(s, 0, true, 61_000));
        s.eventActive = false;
        assertNull(governor.recorderBackpressure(s, 2, true, 62_000));
    }

    @Test
    public void recorderLagPausesAllClassesAndRecoversDuringEvent() {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        // Event can be active before the encoder's writing flag goes up.
        s.writing = false;
        s.writerLagMs = 1_501;
        for (int pclass = 0; pclass <= 2; pclass++) {
            assertEquals("recorder_busy", governor.recorderBackpressure(s, pclass, false, 1_000));
        }
        s.writerLagMs = 0;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 1, false, 10_999));
        assertNull(governor.recorderBackpressure(s, 1, false, 11_000));
    }

    @Test
    public void queueBacklogAndBothRecorderDropCountersStillPauseUploads() {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        governor.recorderBackpressure(s, 2, false, 1_000);
        assertNull(governor.recorderBackpressure(s, 2, false, 11_000));
        s.queueDepth = 181;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, false, 12_000));
        s.queueDepth = 0;
        s.drops++;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, false, 13_000));
        s.oemDrops++;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, false, 14_000));
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, false, 23_999));
        assertNull(governor.recorderBackpressure(s, 2, false, 24_000));
    }

    @Test
    public void recorderTransitionsHoldEvenWithoutWritingOrAnActiveEvent() {
        Governor governor = new Governor();
        UploadSignals.Snap s = new UploadSignals.Snap();
        s.recorderTransition = true;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 0, false, 1_000));
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, false, 20_000));
        s.recorderTransition = false;
        assertEquals("recorder_busy", governor.recorderBackpressure(s, 2, false, 29_999));
        assertNull(governor.recorderBackpressure(s, 2, false, 30_000));
    }

    @Test
    public void recorderWaitsReplanPromptlyForTwoMinutesThenBackOff() {
        for (int idlePlans = 0; idlePlans <= 8; idlePlans++) {
            assertEquals(5_000L, Engine.planDelayMs(idlePlans, 1));
            assertEquals(5_000L, Engine.planDelayMs(idlePlans, Engine.RECORDER_RECHECKS));
        }
        for (int waits : new int[]{0, Engine.RECORDER_RECHECKS + 1}) {
            assertEquals(30_000L, Engine.planDelayMs(0, waits));
            assertEquals(60_000L, Engine.planDelayMs(1, waits));
            assertEquals(120_000L, Engine.planDelayMs(8, waits));
        }
        assertTrue(Engine.waitsOnRecorder("recorder_busy"));
        assertTrue(Engine.waitsOnRecorder("event_recording"));
        for (String reason : new String[]{null, "waiting_wifi", "backoff", "paused_by_user", "too_hot"}) {
            assertFalse(Engine.waitsOnRecorder(reason));
        }
    }

    @Test
    public void recorderRechecksKeepProtectionAndResumeWithoutIdleBackoff() {
        Governor governor = new Governor();
        UploadSignals.Snap s = new UploadSignals.Snap();
        s.recorderTransition = true;
        long now = 1_000;
        String reason = governor.recorderBackpressure(s, 2, false, now);
        assertEquals("recorder_busy", reason);
        // A recorder still busy at the next poll renews its recovery hold.
        now += Engine.planDelayMs(8, 1);
        reason = governor.recorderBackpressure(s, 2, false, now);
        assertEquals("recorder_busy", reason);
        s.recorderTransition = false;
        now += Engine.planDelayMs(8, 2);
        reason = governor.recorderBackpressure(s, 2, false, now);
        assertEquals("recorder_busy", reason);
        now += Engine.planDelayMs(8, 3);
        assertNull(governor.recorderBackpressure(s, 2, false, now));
    }

    @Test
    public void shortHoldsCanWaitInPlaceButRestrictedEventsAndTimeoutCannot() {
        UploadSignals.Snap s = activeEvent();
        assertTrue(Governor.canWaitForRecorder(s, 1, false, 10_999, 1_000));
        assertFalse(Governor.canWaitForRecorder(s, 1, true, 10_999, 1_000));
        assertTrue(Governor.canWaitForRecorder(s, 0, true, 10_999, 1_000));
        s.eventActive = false;
        s.recorderTransition = true;
        assertTrue(Governor.canWaitForRecorder(s, 2, true, 30_999, 1_000));
        assertFalse(Governor.canWaitForRecorder(s, 2, true, 31_000, 1_000));
    }

    @Test
    public void diskRateAccountsForEventBeforeWritingStarts() {
        UploadSignals.Snap s = new UploadSignals.Snap();
        assertEquals(8 * 1024 * 1024, Governor.diskRate(s));
        s.eventActive = true;
        assertEquals(2 * 1024 * 1024, Governor.diskRate(s));
        s.eventActive = false;
        s.writing = true;
        assertEquals(2 * 1024 * 1024, Governor.diskRate(s));
    }

    @Test
    public void liveViewAndInteractivePausesAreUnchanged() throws Exception {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        governor.backpressure(cfg, s, 0, 1_000);
        s.liveView = true;
        assertNull(governor.backpressure(cfg, s, 0, 11_000));
        assertEquals("live_view", governor.backpressure(cfg, s, 1, 11_000));

        SafeKeepConfig allowLive = SafeKeepConfig.from(new JSONObject().put(SafeKeepConfig.SECTION,
                new JSONObject().put("limits", new JSONObject().put("pauseForLiveView", false))));
        assertNull(governor.backpressure(allowLive, s, 1, 11_000));
        s.liveView = false;
        s.voiceBusy = true;
        assertNull(governor.backpressure(cfg, s, 0, 11_000));
        assertEquals("interactive", governor.backpressure(cfg, s, 2, 11_000));
    }

    @Test
    public void activeEventStillRestrictsNewWorkerDispatch() throws Exception {
        Governor governor = new Governor();
        UploadSignals.Snap s = activeEvent();
        Constructor<NetRoute.Snapshot> constructor = NetRoute.Snapshot.class.getDeclaredConstructor(
                NetRoute.Transport.class, String.class, String.class, boolean.class);
        constructor.setAccessible(true);
        s.net = constructor.newInstance(NetRoute.Transport.WIFI, "wlan0", "10.0.0.2", false);
        s.parked = true;
        assertEquals(1, governor.maxWorkers(cfg, s));
        s.eventActive = false;
        s.writing = false;
        assertEquals(2, governor.maxWorkers(cfg, s));
    }
}
