package com.overdrive.app.remoteaccess;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class KeyFobAutomationStateTest {
    private final KeyFobAutomationState state = new KeyFobAutomationState();
    private final KeyFobEventEvaluator evaluator =
            new KeyFobEventEvaluator(ProximityEvaluator.UnlockTrigger.NEAR, 7L);
    private long serial;

    private void read(String instance, long generation, long sequence, int mask, long eventAt,
                      long now, int power, int lock, boolean active, String reason) throws Exception {
        KeyFobEventEvaluator.Observation observation = KeyFobEventEvaluator.Observation.parse(
                new JSONObject().put("revision", 7L).put("instanceId", instance)
                        .put("sourceGeneration", generation).put("observationSequence", ++serial)
                        .put("eventSequence", sequence).put("rawMask", mask)
                        .put("eventObservedAtElapsedMs", eventAt)
                        .put("runtime", new JSONObject().put("active", active).put("registered", active)
                                .put("tableRegistered", active).put("reason", reason))
                        .put("scope", new JSONObject().put("power", power).put("driverLock", lock)
                                .put("observedAtElapsedMs", now)));
        state.bind(evaluator, 7L);
        state.observe(observation, evaluator.observe(observation, now, true), now);
    }

    private void near() throws Exception {
        read("a", 1, 1, 8, 100, 100, 0, 2, true, "listening");
        assertEquals("near", state.current(100));
    }

    @Test public void heartbeatDoesNotRenewNativeEvidence() throws Exception {
        near();
        read("a", 1, 1, 8, 100, 4100, 0, 2, true, "listening");
        assertEquals(5100L, state.expiresAt());
        assertEquals("near", state.current(5099));
        assertEquals("unknown", state.current(5100));
        assertFalse(state.sourceLost());
        read("a", 1, 1, 8, 100, 6000, 0, 2, true, "listening");
        assertEquals("unknown", state.current(6000));
    }

    @Test public void unlockedEntrySurvivesExpectedReceiverPauseButExpires() throws Exception {
        near();
        for (long now = 2100; now <= 14100; now += 2000) {
            read("a", 2, 0, -1, -1, now, 0, 1, false, "vehicle_not_locked");
            assertEquals("near", state.current(now));
        }
        assertEquals(15100L, state.expiresAt());
        assertEquals("unknown", state.current(15100));
        read("a", 2, 0, -1, -1, 16100, 0, 1, false, "vehicle_not_locked");
        assertEquals("unknown", state.current(16100));
        assertFalse(state.sourceLost());
    }

    @Test public void sourceRestartCannotBorrowEntryEvidence() throws Exception {
        near();
        read("b", 2, 0, -1, -1, 2100, 0, 1, false, "vehicle_not_locked");
        assertEquals("unknown", state.current(2100));
        assertTrue(state.sourceLost());
    }

    @Test public void collectorFailureAndRelockEndEntry() throws Exception {
        near();
        read("a", 2, 0, -1, -1, 2100, 0, 1, false, "vehicle_not_locked");
        read("a", 3, 0, -1, -1, 3100, 0, 1, false, "vehicle_not_locked");
        assertEquals("unknown", state.current(3100));
        read("a", 4, 1, 8, 4100, 4100, 0, 2, true, "listening");
        read("a", 5, 0, -1, -1, 6100, 0, 1, false, "vehicle_not_locked");
        read("a", 6, 0, -1, -1, 7100, 0, 2, true, "listening");
        assertEquals("unknown", state.current(7100));
    }

    @Test public void powerOnAndUnknownScopeClearEvidence() throws Exception {
        near();
        read("a", 2, 0, -1, -1, 2100, 2, 1, false, "vehicle_not_off");
        assertEquals("unknown", state.current(2100));
        read("a", 3, 1, 8, 3100, 3100, 0, 2, true, "listening");
        read("a", 4, 0, -1, -1, 4100, 0, -1, false, "vehicle_lock_unknown");
        assertEquals("unknown", state.current(4100));
    }

    @Test public void absenceRequiresRealFreshEventNotSeedOrSilence() throws Exception {
        near();
        evaluator.seedAbsence(200);
        read("a", 1, 1, 8, 100, 300, 0, 2, true, "listening");
        // The synthetic Away seed contradicts the last physical detection; do not expose it.
        assertEquals("unknown", state.current(300));
        read("a", 1, 2, 4, 500, 500, 0, 2, true, "listening");
        assertEquals("away", state.current(500));
        assertEquals("unknown", state.current(5500));
    }

    @Test public void invalidNativeMaskAndRevocationClearEvidence() throws Exception {
        near();
        read("a", 1, 2, 12, 200, 200, 0, 2, true, "listening");
        assertEquals("unknown", state.current(200));
        read("a", 1, 3, 8, 300, 300, 0, 2, true, "listening");
        assertEquals("near", state.current(300));
        state.clear();
        read("a", 1, 3, 8, 300, 400, 0, 2, true, "listening");
        assertEquals("unknown", state.current(400));
    }

    @Test public void postLockQuietDetectionDoesNotBecomeNearOnHeartbeat() throws Exception {
        near();
        evaluator.seedAbsence(200);
        state.confirmedLock(200, 15_000);
        read("a", 1, 2, 8, 300, 300, 0, 2, true, "listening");
        assertEquals("unknown", state.current(300));
        read("a", 1, 2, 8, 300, 400, 0, 2, true, "listening");
        assertEquals("unknown", state.current(400));
    }

    @Test public void quietSurvivesNewSequencesAndLapsesUntilDeadline() throws Exception {
        near();
        evaluator.seedAbsence(200, 10_000);
        state.confirmedLock(200, 10_000);
        read("a", 1, 2, 8, 300, 300, 0, 2, true, "listening");
        read("a", 1, 3, 8, 2300, 2300, 0, 2, true, "listening");
        assertEquals("unknown", state.current(2300));
        assertFalse(state.sourceLost());
        read("a", 1, 4, 8, 10199, 10199, 0, 2, true, "listening");
        assertEquals("unknown", state.current(10199));
        read("a", 1, 5, 8, 10200, 10200, 0, 2, true, "listening");
        assertEquals("near", state.current(10200));
    }

    @Test public void freshNativeAwayEndsQuietEarly() throws Exception {
        near();
        evaluator.seedAbsence(200, 10_000);
        state.confirmedLock(200, 10_000);
        read("a", 1, 2, 8, 300, 300, 0, 2, true, "listening");
        read("a", 1, 3, 4, 500, 500, 0, 2, true, "listening");
        assertEquals("away", state.current(500));
        read("a", 1, 4, 8, 600, 600, 0, 2, true, "listening");
        assertEquals("near", state.current(600));
    }

    @Test public void startupAndSettingsChangesHideWithoutSourceLoss() throws Exception {
        state.clear(); // A startup tick without eligible scope must not seed Unknown.
        assertFalse(state.sourceLost());
        near();
        state.bind(evaluator, 8L);
        assertEquals("unknown", state.current(200));
        assertFalse(state.sourceLost());
        read("a", 1, 2, 8, 300, 300, 0, 2, true, "listening");
        assertEquals("near", state.current(300));
        state.bind(new KeyFobEventEvaluator(ProximityEvaluator.UnlockTrigger.NEAR, 7L), 7L);
        assertEquals("unknown", state.current(400));
        assertFalse(state.sourceLost());
    }

}
