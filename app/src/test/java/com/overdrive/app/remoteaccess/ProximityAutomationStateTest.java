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
        assertEquals(true, ProximityAutomationState.departing("AWAY", "within_hysteresis", "UNKNOWN"));
        assertEquals(true, ProximityAutomationState.departing("AWAY", "missing_signal", "UNKNOWN"));
        assertEquals(true, ProximityAutomationState.departing("UNKNOWN", "confirming_disconnection", "UNKNOWN"));
        assertEquals(false, ProximityAutomationState.departing("AWAY", "stabilizing_near", "NEAR"));
        assertEquals(false, ProximityAutomationState.departing("NEAR", "stable_near", "UNKNOWN"));
        assertEquals(false, ProximityAutomationState.departing("UNKNOWN", "stale", "UNKNOWN"));
        assertEquals(false, ProximityAutomationState.departing("UNKNOWN", "connection_proof_unavailable", "UNKNOWN"));
        assertEquals(false, ProximityAutomationState.departing(null, null, null));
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
