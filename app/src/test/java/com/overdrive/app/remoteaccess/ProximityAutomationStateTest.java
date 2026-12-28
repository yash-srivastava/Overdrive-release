package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import org.junit.Test;

/** Edge semantics independent of Android, engine and native Bluetooth readers. */
public class ProximityAutomationStateTest {
    @Test public void noAwayWithoutPriorNearVisitOrFullConsensus() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertNull(state.observe(false, false));
        assertNull(state.observe(false, true)); // starting with all phones away is not departure
        assertEquals("near", state.observe(true, false));
        assertNull(state.observe(true, false));
        assertEquals("unknown", state.observe(false, false)); // second phone is unknown
        assertNull(state.observe(false, false));
        assertEquals("away", state.observe(false, true));
        assertNull(state.observe(false, true)); // stable away must not flicker or refire
        assertEquals("near", state.observe(true, false));
        assertEquals("away", state.observe(false, true));
    }

    @Test public void multiplePhonesRequireFullAwayConsensus() {
        java.util.List<MultiPhoneProximityPolicy.Observation> phones = java.util.List.of(
                new MultiPhoneProximityPolicy.Observation(true, true, true,
                        ProximityEvaluator.State.AWAY, 1_000),
                new MultiPhoneProximityPolicy.Observation(true, true, true,
                        ProximityEvaluator.State.NEAR, 1_000));
        assertEquals(false, MultiPhoneProximityPolicy.allAway(phones, 1_000, 5_000));
        assertEquals(true, MultiPhoneProximityPolicy.anyConfirmedNear(phones, 1_000, 5_000));
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false));
        assertEquals("unknown", state.observe(false, false));
        phones = java.util.List.of(phones.get(0),
                new MultiPhoneProximityPolicy.Observation(true, true, true,
                        ProximityEvaluator.State.AWAY, 2_000));
        assertEquals(true, MultiPhoneProximityPolicy.allAway(phones, 2_000, 5_000));
        assertEquals("away", state.observe(false, true));
    }

    @Test public void drivingSafetyGateUsesPowerAndClassifiedMovement() {
        assertEquals(true, ProximityAutomationState.safeForPresence(0, "state_unknown"));
        assertEquals(true, ProximityAutomationState.safeForPresence(2, null));
        assertEquals(false, ProximityAutomationState.safeForPresence(2, "not_park"));
        assertEquals(false, ProximityAutomationState.safeForPresence(2, "moving"));
        assertEquals(false, ProximityAutomationState.safeForPresence(2, "speed_unknown"));
        assertEquals(false, ProximityAutomationState.safeForPresence(-1, null));
        assertEquals(false, ProximityAutomationState.safeForPresence(0, "moving"));
    }

    @Test public void movingHoldsStateAndDoesNotRearmAwayOrRepeatNearOnPark() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false));
        state.holdWhileMoving();
        assertNull(state.observe(true, false)); // Requalified parked Near must not re-fire.
        assertEquals("away", state.observe(false, true)); // Fresh Near rearmed departure.
        state.holdWhileMoving();
        assertEquals("unknown", state.observe(false, true)); // No stale Away episode survives motion.
    }

    @Test public void staleUnknownCannotTurnIntoAwayAfterCollectorRestart() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false));
        state.forgetVisit(); // Bluetooth off, dead phone, stale collector lease.
        assertEquals("unknown", state.observe(false, false));
        assertNull(state.observe(false, true)); // Restart reports all Away an hour later.
        assertEquals("near", state.observe(true, false));
        assertEquals("away", state.observe(false, true));
    }

    @Test public void rosterChangeWithSameNearDoesNotPublishUnknownNear() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false));
        state.forgetVisit(); // Invalidate the old roster's departure history only.
        assertNull(state.observe(true, false));
        assertEquals("away", state.observe(false, true));
    }

    @Test public void weakReadingInsideAwayKeepsAwayAndItsEpisode() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false, 0, NEVER));
        assertEquals("away", state.observe(false, true, 1_000, NEVER));
        assertNull(state.observe(false, false, 2_000, LEAVING)); // one sample above the away threshold
        assertNull(state.observe(false, true, 3_000, NEVER)); // the episode carries on, no second edge
        assertNull(state.observe(false, false, 3_000 + ProximityAutomationState.AWAY_HOLD_MS, LEAVING));
        assertEquals("near", state.observe(true, false, 20_000, NEVER));
    }

    @Test public void heldAwayEndsOnceTheHoldRunsOut() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false, 0, NEVER));
        assertEquals("away", state.observe(false, true, 1_000, NEVER));
        assertNull(state.observe(false, false, 1_000 + ProximityAutomationState.AWAY_HOLD_MS, LEAVING));
        assertEquals("unknown",
                state.observe(false, false, 1_001 + ProximityAutomationState.AWAY_HOLD_MS, LEAVING));
        assertNull(state.observe(false, true, 30_000, NEVER)); // a new Away needs a new Near
    }

    @Test public void returningPhoneOrDetectedKeyEndsAwayAtOnce() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false, 0, NEVER));
        assertEquals("away", state.observe(false, true, 1_000, NEVER));
        assertEquals("unknown", state.observe(false, false, 1_500, NEVER));
        assertNull(state.observe(false, true, 2_000, NEVER));
    }

    @Test public void forgottenVisitEndsTheHold() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false, 0, NEVER));
        assertEquals("away", state.observe(false, true, 1_000, NEVER));
        state.forgetVisit(); // stale lease, disabled, unsafe gate or roster change
        assertEquals("unknown", state.observe(false, false, 1_500, LEAVING));
    }

    @Test public void holdNeedsAnAwayAndIsAskedOnlyThen() {
        int[] asked = {0};
        java.util.function.BooleanSupplier counted = () -> { asked[0]++; return true; };
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false, 0, counted));
        assertEquals("unknown", state.observe(false, false, 500, counted)); // no Away to hold yet
        assertEquals(0, asked[0]);
        assertEquals("away", state.observe(false, true, 1_000, counted));
        assertEquals(0, asked[0]);
        assertNull(state.observe(false, false, 2_000, counted));
        assertEquals(1, asked[0]);
        assertEquals("unknown", state.observe(false, false, 2_000 + ProximityAutomationState.AWAY_HOLD_MS, counted));
        assertEquals(1, asked[0]); // past the hold it isn't asked
    }

    @Test public void confirmedAwayRestartsTheHold() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false, 0, NEVER));
        assertEquals("away", state.observe(false, true, 1_000, NEVER));
        assertNull(state.observe(false, false, 5_000, LEAVING));
        assertNull(state.observe(false, true, 9_000, NEVER));
        assertNull(state.observe(false, false, 9_000 + ProximityAutomationState.AWAY_HOLD_MS, LEAVING));
        assertEquals("unknown",
                state.observe(false, false, 9_001 + ProximityAutomationState.AWAY_HOLD_MS, LEAVING));
    }

    @Test public void twoArgumentObserveNeverHolds() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false));
        assertEquals("away", state.observe(false, true));
        assertEquals("unknown", state.observe(false, false));
    }

    @Test public void onlyALeavingReadingCountsAsDeparting() {
        // A weak sample while the median is still away, a missed read, a disconnection being confirmed.
        assertEquals(true, ProximityAutomationState.departing("AWAY", "within_hysteresis", "UNKNOWN", -30.0, -24));
        assertEquals(true, ProximityAutomationState.departing("UNKNOWN", "missing_signal", "UNKNOWN", null, -24));
        assertEquals(true, ProximityAutomationState.departing("TRANSITION", "stabilizing_away", "AWAY", -30.0, -24));
        assertEquals(true, ProximityAutomationState.departing("UNKNOWN", "confirming_disconnection", "UNKNOWN", null, -24));
        // Coming back (median above away, even short of Near), Near, stale or unproven: never.
        assertEquals(false, ProximityAutomationState.departing("AWAY", "within_hysteresis", "UNKNOWN", -20.0, -24));
        assertEquals(false, ProximityAutomationState.departing("AWAY", "within_hysteresis", "UNKNOWN", null, -24));
        assertEquals(false, ProximityAutomationState.departing("TRANSITION", "within_hysteresis", "UNKNOWN", -30.0, -24));
        assertEquals(false, ProximityAutomationState.departing("AWAY", "stabilizing_near", "NEAR", -30.0, -24));
        assertEquals(false, ProximityAutomationState.departing("NEAR", "stable_near", "UNKNOWN", -5.0, -24));
        assertEquals(false, ProximityAutomationState.departing("UNKNOWN", "stale", "UNKNOWN", null, -24));
        assertEquals(false, ProximityAutomationState.departing("UNKNOWN", "connection_proof_unavailable", "UNKNOWN", null, -24));
        assertEquals(false, ProximityAutomationState.departing(null, null, null, null, -24));
    }

    @Test public void walkAwayKeepsAwayThroughOneWeakSampleAndAMissedRead() throws Exception {
        Sim sim = new Sim(RemoteAccessSettings.defaults());
        long t = sim.visitThenLeave();
        assertEquals("away", sim.published);
        assertEquals("away", sim.step(t += 1_000, sim.away + 4)); // one sample between the thresholds
        assertEquals("away", sim.step(t += 1_000, sim.away - 16));
        assertEquals("away", sim.step(t += 1_000, null)); // a missed read
        for (int i = 0; i < 4; i++) assertEquals("away", sim.step(t += 1_000, sim.away - 16));
        assertEquals(true, sim.lastConfirmedAway); // re-confirmed without a new Near
    }

    @Test public void walkBackEndsAwayAtTheSecondWeakSampleEvenWithALongMedianWindow() throws Exception {
        Sim sim = new Sim(RemoteAccessSettings.defaults().put("windowMs", 20_000));
        long t = sim.visitThenLeave();
        assertEquals("away", sim.published);
        assertEquals("away", sim.step(t += 1_000, sim.away + 2));
        assertEquals("unknown", sim.step(t += 1_000, sim.away + 4)); // the median is still away here
        assertEquals("unknown", sim.step(t += 1_000, sim.away - 16)); // and the episode stays over
    }

    @Test public void twoMissedReadsInARowEndAway() throws Exception {
        Sim sim = new Sim(RemoteAccessSettings.defaults());
        long t = sim.visitThenLeave();
        assertEquals("away", sim.step(t += 1_000, null));
        assertEquals("unknown", sim.step(t += 1_000, null));
    }

    @Test public void reconnectingAfterADropEndsTheHold() {
        ProximityAutomationState.PhoneHold hold = new ProximityAutomationState.PhoneHold();
        hold.note(true, true, 0, -40, -24); // confirmed away by RSSI
        hold.note(false, false, 1_000, null, -24); // the link drops: being confirmed
        assertEquals(true, hold.leaving("UNKNOWN", "confirming_disconnection", "UNKNOWN", null, -24));
        hold.note(false, true, 3_000, -30, -24); // back in range, even below the away threshold
        assertEquals(false, hold.leaving("TRANSITION", "stabilizing_away", "AWAY", -30.0, -24));
        hold.note(true, false, 4_000, null, -24); // a later confirmed disconnection starts over
        hold.note(false, true, 7_000, null, -24); // reconnecting after it
        assertEquals(false, hold.leaving("UNKNOWN", "missing_signal", "UNKNOWN", null, -24));
    }

    @Test public void theSameSampleIsCountedOnce() {
        ProximityAutomationState.PhoneHold hold = new ProximityAutomationState.PhoneHold();
        hold.note(true, true, 0, -40, -24);
        hold.note(false, true, 1_000, -20, -24);
        hold.note(false, true, 1_000, -20, -24); // the 5 s tick re-reads the same sample
        assertEquals(true, hold.leaving("AWAY", "within_hysteresis", "UNKNOWN", -40.0, -24));
        hold.note(false, true, 2_000, -40, -24); // a sample at or below away resets the run
        hold.note(false, true, 3_000, -20, -24);
        assertEquals(true, hold.leaving("AWAY", "within_hysteresis", "UNKNOWN", -40.0, -24));
        hold.note(false, true, 4_000, -19, -24);
        assertEquals(false, hold.leaving("AWAY", "within_hysteresis", "UNKNOWN", -40.0, -24));
        hold.clear();
        hold.note(true, true, 5_000, -40, -24);
        assertEquals(true, hold.leaving("AWAY", "stable_away", "UNKNOWN", -40.0, -24));
    }

    /** The handler's presence update for one phone, on the real evaluator (legacy readings, no native proof). */
    private static final class Sim {
        final ProximityEvaluator evaluator;
        final int away, near;
        final ProximityAutomationState state = new ProximityAutomationState();
        final ProximityAutomationState.PhoneHold hold = new ProximityAutomationState.PhoneHold();
        String published = "unknown";
        boolean lastConfirmedAway;

        Sim(org.json.JSONObject settings) throws Exception {
            evaluator = new ProximityEvaluator(RemoteAccessSettings.evaluatorConfig(settings));
            away = settings.getInt("awayThreshold");
            near = settings.getInt("nearThreshold");
        }

        String step(long t, Integer rssi) {
            ProximityEvaluator.Snapshot s = evaluator.observe("AA:BB:CC:DD:EE:01", rssi, t, true, true);
            boolean confirmedAway = s.state == ProximityEvaluator.State.AWAY && s.departureEligible;
            boolean confirmedNear = s.state == ProximityEvaluator.State.NEAR && s.rawRssi != null;
            lastConfirmedAway = confirmedAway;
            hold.note(confirmedAway, true, t, s.rawRssi, away);
            String next = state.observe(confirmedNear, confirmedAway, t, () -> hold.leaving(s.state.name(),
                    s.reason, s.candidate.name(), s.departureMedianRssi, away));
            if (next != null) published = next;
            return published;
        }

        /** A confirmed Near visit, then readings well below the away threshold until Away. */
        long visitThenLeave() {
            long t = 0;
            for (int i = 0; i < 4; i++, t += 1_000) step(t, near + 4);
            assertEquals("near", published);
            for (int i = 0; i < 30 && !"away".equals(published); i++, t += 1_000) step(t, away - 16);
            return t - 1_000;
        }
    }

    @Test public void keysAllowAwayIsTheKeyHalfOfTheConsensus() {
        java.util.List<MultiPhoneProximityPolicy.Observation> allAway = java.util.List.of(
                new MultiPhoneProximityPolicy.Observation(true, true, true, ProximityEvaluator.State.AWAY, 1_000));
        for (int bits = 0; bits < 64; bits++) {
            boolean keyDetected = (bits & 1) != 0, keyInside = (bits & 2) != 0, priority = (bits & 4) != 0;
            boolean fobConfigured = (bits & 8) != 0, waits = (bits & 16) != 0, fobAway = (bits & 32) != 0;
            assertEquals("bits " + bits,
                    MultiPhoneProximityPolicy.consensus(true, keyDetected, keyInside, priority, fobConfigured,
                            waits, fobAway, allAway, 1_000, 5_000),
                    MultiPhoneProximityPolicy.keysAllowAway(keyDetected, keyInside, fobConfigured, waits, fobAway));
        }
    }

    private static final java.util.function.BooleanSupplier LEAVING = () -> true;
    private static final java.util.function.BooleanSupplier NEVER = () -> false;

    @Test public void resetCannotManufactureDeparture() {
        ProximityAutomationState state = new ProximityAutomationState();
        assertEquals("near", state.observe(true, false));
        state.reset();
        assertNull(state.observe(false, true));
        assertEquals("near", state.observe(true, false));
        assertEquals("away", state.observe(false, true));
    }
}
