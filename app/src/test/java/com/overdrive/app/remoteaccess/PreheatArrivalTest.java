package com.overdrive.app.remoteaccess;

import org.junit.Test;
import static org.junit.Assert.*;

public class PreheatArrivalTest {
    private static final String PHONE = "AA:BB:CC:DD:EE:01";
    private static final long SESSION = 1_000_000_000L;
    // The owner's ordinary setting permits first Near, preconditioning still needs prior absence.
    private final PreheatArrival arrival = new PreheatArrival(new ProximityEvaluator.Config(-12, -24,
            2000, 2000, 5000, ProximityEvaluator.UnlockTrigger.NEAR));

    private boolean observe(long session, long now, Integer rssi) throws Exception {
        boolean connected = rssi != null;
        BluetoothConnectionEvidence proof = BluetoothConnectionEvidence.parse(
                BluetoothConnectionEvidenceTest.packet(connected ? "connected" : "disconnected", now));
        return arrival.observe(session, PHONE, rssi, now, connected, true, proof).arrivalCandidate;
    }

    @Test public void stationaryNearNeverQualifiesAcrossStartupAndFailedReads() throws Exception {
        for (long at : new long[]{1100, 2100, 3100}) assertFalse(observe(SESSION, at, -8));
        assertFalse(observe(-1, 3200, null));
        for (long at : new long[]{3300, 4300, 5300}) assertFalse(observe(SESSION, at, -8));
        arrival.resetEvidence();
        for (long at : new long[]{6300, 7300, 8300}) assertFalse(observe(SESSION, at, -8));
    }

    @Test public void confirmedAwayThenNearQualifiesOnlyInItsOwnSession() throws Exception {
        for (long at : new long[]{1100, 2100, 3100}) assertFalse(observe(SESSION, at, -55));
        assertFalse(observe(SESSION, 6100, -8));
        assertFalse(observe(SESSION, 7100, -8));
        assertTrue(observe(SESSION, 8100, -8));
        long next = 9_000_000_000L;
        for (long at : new long[]{9100, 10100, 11100}) assertFalse(observe(next, at, -8));
    }

    @Test public void alreadyDisconnectedAtStartCanQualifyAfterConfirmedNativeAbsence() throws Exception {
        assertFalse(observe(SESSION, 900, null));
        assertFalse(observe(SESSION, 1000, null));
        assertFalse(observe(SESSION, 1100, null));
        assertFalse(observe(SESSION, 3100, null));
        assertFalse(observe(SESSION, 4100, -8));
        assertFalse(observe(SESSION, 5100, -8));
        assertTrue(observe(SESSION, 6100, -8));
    }

    @Test public void preSessionAndUnconfirmedDisconnectsNeverArmArrival() throws Exception {
        assertFalse(observe(SESSION, 100, null));
        assertFalse(observe(SESSION, 1000, null));
        assertFalse(observe(SESSION, 1100, null));
        for (long at : new long[]{2100, 3100, 4100}) assertFalse(observe(SESSION, at, -8));
    }
}
