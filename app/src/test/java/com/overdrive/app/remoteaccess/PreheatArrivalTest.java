package com.overdrive.app.remoteaccess;

import org.junit.Test;
import static org.junit.Assert.*;

public class PreheatArrivalTest {
    private static final String PHONE = "AA:BB:CC:DD:EE:01";
    private static final long OFF = 0, SESSION = 12_000_000_000L;
    private static final ProximityEvaluator.Config CONFIG = new ProximityEvaluator.Config(-12, -24,
            30_000, 30_000, 5000, 2000, 2000, ProximityEvaluator.UnlockTrigger.NEAR);
    private final PreheatArrival arrival = new PreheatArrival(CONFIG);

    private boolean tick(long now, Integer rssi, boolean eligible, long session) throws Exception {
        return tick(arrival, now, rssi, eligible, session);
    }

    private static boolean tick(PreheatArrival tracker, long now, Integer rssi, boolean eligible,
            long session) throws Exception {
        boolean connected = rssi != null;
        BluetoothConnectionEvidence proof = BluetoothConnectionEvidence.parse(
                BluetoothConnectionEvidenceTest.packet(connected ? "connected" : "disconnected", now));
        ProximityEvaluator.Snapshot reading = tracker.observe(PHONE, rssi, now, connected, proof);
        assertFalse("Arrival history cannot qualify a peer for locking", reading.departureEligible);
        assertFalse(reading.lockCandidate);
        assertNotEquals(ProximityEvaluator.Event.DEPARTURE, reading.event);
        return PreheatArrival.canStart(reading, eligible, session, now, proof);
    }

    private void away(long start) throws Exception {
        for (long at = start; at <= start + 2000; at += 1000)
            assertFalse(tick(at, -55, true, OFF));
    }

    @Test public void onlyPendingPreheatReconnectsNeedFasterObservation() {
        assertTrue(PreheatArrival.watchConnection(SESSION, true, false, "attempt_accepted"));
        assertFalse(PreheatArrival.watchConnection(SESSION, true, true, "attempt_accepted"));
        assertFalse(PreheatArrival.watchConnection(SESSION, false, false, "attempt_accepted"));
        assertFalse(PreheatArrival.watchConnection(OFF, true, false, "attempt_accepted"));
        assertTrue(PreheatArrival.watchConnection(-1L, true, false, "attempt_accepted"));
        assertFalse(Sealion7Preheat.phoneEligible(1, -1L, true, null, true));
        assertFalse(Sealion7Preheat.phoneEligible(0, -1L, true, null, true));
        assertFalse(PreheatArrival.watchConnection(Sealion7Preheat.INDEPENDENT_OFF, true, false, "attempt_accepted"));
        assertFalse(PreheatArrival.watchConnection(-2, true, false, "attempt_accepted"));
        assertFalse(PreheatArrival.watchConnection(SESSION, true, false, "profile_busy"));
        assertFalse(PreheatArrival.watchConnection(SESSION, true, false, "connection_timeout"));
    }

    @Test public void actualOffDepartureSurvivesLongDisconnectionAndRemoteStart() throws Exception {
        away(1000);
        // Actual disconnected cadence is three seconds. The phone stays away through remote start.
        for (long at = 6000; at <= 66000; at += 3000)
            assertFalse(tick(at, null, true, at <= 12000 ? OFF : SESSION));
        assertFalse(tick(67000, -8, true, SESSION));
        assertFalse(tick(68000, -8, true, SESSION));
        assertTrue(tick(69000, -8, true, SESSION));
        assertFalse(tick(70000, -8, true, SESSION));
        assertFalse(tick(71000, -8, true, OFF));
    }

    @Test public void blockedArrivalIsConsumedUntilAnotherActualApproach() throws Exception {
        away(1000);
        assertFalse(tick(6000, -8, false, OFF));
        assertFalse(tick(7000, -8, false, OFF));
        assertFalse(tick(8000, -8, false, OFF));
        for (long at = 9000; at <= 15000; at += 1000)
            assertFalse(tick(at, -8, true, at <= 12000 ? OFF : SESSION));
        away(18000);
        assertFalse(tick(21000, -8, true, OFF));
        assertFalse(tick(22000, -8, true, OFF));
        assertTrue(tick(23000, -8, true, OFF));
        assertFalse(tick(24000, -8, true, OFF));
    }

    @Test public void endingHeatingCannotRetryAnArrivalBlockedDuringHeating() throws Exception {
        away(9000);
        assertFalse(tick(13000, -8, false, SESSION));
        assertFalse(tick(14000, -8, false, SESSION));
        assertFalse(tick(15000, -8, false, SESSION));
        for (long at = 16000; at <= 19000; at += 1000) assertFalse(tick(at, -8, true, OFF));
    }

    @Test public void indoorDropoutAndReconnectionAloneNeverArmEitherPath() throws Exception {
        for (long at = 1000; at <= 4000; at += 1000) assertFalse(tick(at, -8, true, OFF));
        assertFalse(tick(5000, -55, true, OFF)); // a single weak reading
        for (long at = 6000; at <= 15000; at += 3000) assertFalse(tick(at, null, true, SESSION));
        for (long at = 16000; at <= 23000; at += 1000)
            assertFalse(tick(at, -8, true, at <= 19000 ? SESSION : OFF));
        arrival.resetEvidence();
        for (long at = 24000; at <= 36000; at += 3000) assertFalse(tick(at, null, true, OFF));
        for (long at = 37000; at <= 40000; at += 1000) assertFalse(tick(at, -8, true, OFF));
    }

    @Test public void briefAwayDipCannotArmEvenAcrossDisconnection() throws Exception {
        ProximityEvaluator.Config fastArrival = new ProximityEvaluator.Config(-12, -24,
                6000, 2000, 5000, 2000, 1000, ProximityEvaluator.UnlockTrigger.NEAR);
        for (boolean disconnect : new boolean[] {false, true}) {
            PreheatArrival tracker = new PreheatArrival(fastArrival);
            long session = disconnect ? SESSION : OFF;
            for (long at = 13000; at <= 16000; at += 1000)
                assertFalse(tick(tracker, at, -8, true, session));
            // The median is Away on the last two readings, one second apart.
            for (long at = 17000; at <= 19000; at += 1000)
                assertFalse(tick(tracker, at, -55, true, session));
            assertFalse(tick(tracker, 20000, disconnect ? null : -8, true, session));
            for (long at = 21000; at <= 24000; at += 1000)
                assertFalse(tick(tracker, at, -8, true, session));
        }
    }

    @Test public void sustainedAwayThenNearCanArriveWithinFiveSeconds() throws Exception {
        ProximityEvaluator.Config fastArrival = new ProximityEvaluator.Config(-12, -24,
                30_000, 30_000, 5000, 2000, 1000, ProximityEvaluator.UnlockTrigger.NEAR);
        PreheatArrival tracker = new PreheatArrival(fastArrival);
        for (long at = 1000; at <= 3000; at += 1000)
            assertFalse(tick(tracker, at, -8, true, OFF));
        for (long at = 4000; at <= 7000; at += 1000)
            assertFalse(tick(tracker, at, -55, true, OFF));
        assertFalse(tick(tracker, 8000, -8, true, OFF));
        assertTrue(tick(tracker, 9000, -8, true, OFF));
        assertFalse(tick(tracker, 10000, -8, true, OFF));
    }

    @Test public void revokedProofAndNewSourceMustRequalify() throws Exception {
        away(1000);
        arrival.observe(PHONE, null, 4000, false, null);
        for (long at = 5000; at <= 8000; at += 1000) assertFalse(tick(at, -8, true, OFF));
        away(11000);
        arrival.resetEvidence();
        for (long at = 14000; at <= 17000; at += 1000) assertFalse(tick(at, -8, true, SESSION));
    }

    @Test public void nearCapturedBeforeRemoteStartCannotBeReplayedOnceHeatingBegins() throws Exception {
        away(3000);
        assertFalse(tick(10000, -8, true, OFF));
        assertFalse(tick(11000, -8, true, OFF));
        assertFalse(tick(12000, -8, true, SESSION));
        assertFalse(tick(13000, -8, true, SESSION));
    }

    @Test public void ordinaryFirstNearCanBeSuppressedWithoutDroppingItsDeparture() {
        ProximityEvaluator ordinary = new ProximityEvaluator(new ProximityEvaluator.Config(-12, -24,
                2000, 2000, 5000, ProximityEvaluator.UnlockTrigger.NEAR));
        for (long at = 1000; at < 3000; at += 1000) ordinary.observe(PHONE, -8, at, true, true);
        ProximityEvaluator.Snapshot near = ordinary.observe(PHONE, -8, 3000, true, true);
        assertTrue(near.arrivalCandidate);
        assertFalse(near.withoutArrival().arrivalCandidate);
        assertEquals(ProximityEvaluator.Event.NONE, near.withoutArrival().event);
        for (long at = 6000; at < 8000; at += 1000) ordinary.observe(PHONE, -55, at, true, true);
        ProximityEvaluator.Snapshot departure = ordinary.observe(PHONE, -55, 8000, true, true);
        assertTrue(departure.withoutArrival().lockCandidate);
        assertEquals(ProximityEvaluator.Event.DEPARTURE, departure.withoutArrival().event);
    }
}
