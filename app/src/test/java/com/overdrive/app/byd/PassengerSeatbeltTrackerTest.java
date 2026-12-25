package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PassengerSeatbeltTrackerTest {
    private static final int UNKNOWN = BydVehicleData.UNAVAILABLE;

    @Test
    public void emptySeatAtStartupNeverPublishesBuckled() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertReading(tracker.resolveGetter(1, UNKNOWN, 100L), 1, UNKNOWN, false, false);
        assertReading(tracker.resolveGetter(1, UNKNOWN, 600L), 1, UNKNOWN, false, false);
        assertEquals("AWAITING_CONFIRMED_UNBUCKLED", tracker.diagnosticState());
    }

    @Test
    public void closedDoorUnbuckledArmsWhenOccupancyIsUnavailable() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertTrue(tracker.onPassengerDoorState(true));
        assertReading(tracker.resolveGetter(1, UNKNOWN, 100L), 1, UNKNOWN, false, false);
        assertReading(tracker.resolveGetter(0, UNKNOWN, 200L), 0, 0, false, false);
        assertTrue(tracker.onPassengerDoorState(false));

        // Exact regression sequence: this trim has no occupancy reading, but after the door closes
        // a real unbuckled 0 must still arm the following buckle transition.
        assertReading(tracker.resolveGetter(0, UNKNOWN, 300L), 0, 0, true, false);
        assertReading(tracker.resolveGetter(1, UNKNOWN, 400L), 1, 1, true, false);
        assertEquals("TRACKING", tracker.diagnosticState());
    }

    @Test
    public void confirmedEmptySeatDoesNotArmUnavailableFallback() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertReading(tracker.resolveGetter(0, 0, 100L), 0, 0, false, false);
        assertReading(tracker.resolveGetter(1, 0, 200L), 1, UNKNOWN, false, false);
        assertEquals("AWAITING_CONFIRMED_UNBUCKLED", tracker.diagnosticState());
    }

    @Test
    public void confirmedOccupiedUnbucklePreservesRealBuckleTransitions() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertReading(tracker.resolveGetter(0, 1, 100L), 0, 0, true, false);
        assertReading(tracker.resolveGetter(1, 1, 200L), 1, 1, true, false);
        assertReading(tracker.resolveGetter(0, 1, 300L), 0, 0, true, false);

        // Door-open and confirmed-empty evidence both revoke trust for the next passenger.
        assertTrue(tracker.onPassengerDoorState(true));
        assertReading(tracker.resolveGetter(1, UNKNOWN, 400L), 1, UNKNOWN, false, false);
        assertTrue(tracker.onPassengerDoorState(false));
        assertReading(tracker.resolveGetter(0, 1, 500L), 0, 0, true, false);
        assertReading(tracker.resolveGetter(1, 0, 600L), 1, UNKNOWN, false, false);
    }

    @Test
    public void typedCallbackTemporarilyOverridesLaggingGetter() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertTrue(tracker.recordCallback(1, 1_000L).publishable());
        assertReading(tracker.resolveGetter(0, UNKNOWN, 1_100L), 1, 1, true, true);
        assertReading(tracker.resolveGetter(1, UNKNOWN, 1_200L), 1, 1, true, true);

        // Once the getter converges, a later real unbuckle is no longer masked.
        assertReading(tracker.resolveGetter(0, UNKNOWN, 1_300L), 0, 0, true, false);
    }

    @Test
    public void callbackOverrideExpiresIfGetterNeverConverges() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertTrue(tracker.recordCallback(1, 1_000L).publishable());
        assertReading(tracker.resolveGetter(0, UNKNOWN, 2_000L), 1, 1, true, true);
        assertReading(
                tracker.resolveGetter(
                        0,
                        UNKNOWN,
                        1_000L + PassengerSeatbeltTracker.CALLBACK_OVERRIDE_MS + 1L),
                0, 0, true, false);
    }

    @Test
    public void doorOpenClearsAStaleCallbackOverride() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertTrue(tracker.recordCallback(1, 1_000L).publishable());
        assertTrue(tracker.onPassengerDoorState(true));
        assertReading(tracker.resolveGetter(1, UNKNOWN, 1_100L), 1, UNKNOWN, false, false);
        assertFalse(tracker.onPassengerDoorState(true));
    }

    @Test
    public void dedicatedEmptySeatReadsUnknownUntilAnObservedUnbuckleThenBuckle() {
        // #1868 parked test on a DiLink 5 Sealion 7, no occupancy sensor: the dedicated getter
        // reads 1 with the seat empty, also across a door open/close, then 0 -> 1 once someone
        // sits down and buckles.
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertReading(tracker.resolveDedicated(1, UNKNOWN, 100L), 1, UNKNOWN, false, false);
        assertTrue(tracker.onPassengerDoorState(true));
        assertReading(tracker.resolveDedicated(1, UNKNOWN, 200L), 1, UNKNOWN, false, false);
        assertTrue(tracker.onPassengerDoorState(false));
        assertReading(tracker.resolveDedicated(1, UNKNOWN, 300L), 1, UNKNOWN, false, false);

        assertTrue(tracker.onPassengerDoorState(true));
        assertReading(tracker.resolveDedicated(0, UNKNOWN, 400L), 0, 0, false, false);
        assertTrue(tracker.onPassengerDoorState(false));
        assertReading(tracker.resolveDedicated(0, UNKNOWN, 500L), 0, 0, true, false);
        assertReading(tracker.resolveDedicated(1, UNKNOWN, 600L), 1, 1, true, false);

        // The passenger leaves: the door opens and the empty-seat 1 is unknown again.
        assertTrue(tracker.onPassengerDoorState(true));
        assertReading(tracker.resolveDedicated(1, UNKNOWN, 700L), 1, UNKNOWN, false, false);
        assertTrue(tracker.onPassengerDoorState(false));
        assertReading(tracker.resolveDedicated(1, UNKNOWN, 800L), 1, UNKNOWN, false, false);
    }

    @Test
    public void dedicatedConfirmedEmptySeatIsNeverBuckledOrUnbuckled() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertReading(tracker.resolveDedicated(0, 1, 100L), 0, 0, true, false);
        assertReading(tracker.resolveDedicated(1, 1, 200L), 1, 1, true, false);
        // The occupancy sensor now says empty: the belt is not applicable, whatever it reads.
        assertReading(tracker.resolveDedicated(1, 0, 300L), 1, UNKNOWN, false, false);
        assertReading(tracker.resolveDedicated(0, 0, 400L), 0, UNKNOWN, false, false);
        // Trust was revoked: a later 1 needs a fresh 0 with the seat not confirmed empty.
        assertReading(tracker.resolveDedicated(1, UNKNOWN, 500L), 1, UNKNOWN, false, false);
        assertReading(tracker.resolveDedicated(0, UNKNOWN, 600L), 0, 0, true, false);
        assertReading(tracker.resolveDedicated(1, UNKNOWN, 700L), 1, 1, true, false);
    }

    @Test
    public void dedicatedConfirmedEmptyOverridesATypedCallback() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertTrue(tracker.recordCallback(1, 1_000L).publishable());
        assertReading(tracker.resolveDedicated(1, 0, 1_100L), 1, UNKNOWN, false, true);
    }

    @Test
    public void rapidAlternationQuarantinesCallbackAndPollingUntilQuiet() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();

        assertTrue(tracker.recordCallback(1, 1_000L).publishable());
        assertTrue(tracker.recordCallback(0, 1_400L).publishable());
        assertTrue(tracker.recordCallback(1, 1_800L).publishable());
        assertFalse(tracker.recordCallback(0, 2_200L).publishable());
        assertEquals("CALLBACK_QUARANTINED", tracker.diagnosticState());
        assertReading(tracker.resolveDedicated(0, UNKNOWN, 2_300L),
                UNKNOWN, UNKNOWN, false, false);
        assertFalse(tracker.recordCallback(1, 2_600L).publishable());
        assertFalse(tracker.recordCallback(1, 2_700L).publishable());
        assertReading(tracker.resolveGetter(1, UNKNOWN, 4_600L),
                UNKNOWN, UNKNOWN, false, false);

        // No stale callback can arm a buckle after the source becomes quiet.
        assertReading(tracker.resolveGetter(1, UNKNOWN, 4_601L), 1, UNKNOWN, false, false);
        assertReading(tracker.resolveGetter(0, UNKNOWN, 4_700L), 0, 0, true, false);
        assertTrue(tracker.recordCallback(1, 4_800L).publishable());
        assertReading(tracker.resolveGetter(0, UNKNOWN, 4_900L), 1, 1, true, true);
    }

    @Test
    public void sparseChangesAndDuplicateCallbacksDoNotTriggerQuarantine() {
        PassengerSeatbeltTracker tracker = new PassengerSeatbeltTracker();
        assertTrue(tracker.recordCallback(0, 100L).publishable());
        for (long time = 200L; time <= 2_000L; time += 200L) {
            assertTrue(tracker.recordCallback(0, time).publishable());
        }
        assertTrue(tracker.recordCallback(1, 2_100L).publishable());
        assertTrue(tracker.recordCallback(0, 4_200L).publishable());
        assertTrue(tracker.recordCallback(1, 6_300L).publishable());
        assertEquals("TRACKING", tracker.diagnosticState());
    }

    private static void assertReading(
            PassengerSeatbeltTracker.Reading reading,
            int beltState,
            int automationState,
            boolean buckledGetterTrusted,
            boolean callbackAuthoritative) {
        assertEquals(beltState, reading.beltState);
        assertEquals(automationState, reading.automationState);
        assertEquals(buckledGetterTrusted, reading.buckledGetterTrusted);
        assertEquals(callbackAuthoritative, reading.callbackAuthoritative);
    }
}
