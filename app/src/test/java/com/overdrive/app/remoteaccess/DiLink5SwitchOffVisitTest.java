package com.overdrive.app.remoteaccess;

import org.junit.Test;

import static org.junit.Assert.*;
import static com.overdrive.app.remoteaccess.ProximityEvaluator.Event.*;

public class DiLink5SwitchOffVisitTest {
    private static final String MODE = "00000000-0000-0000-0000-000000000001";
    private static final String PHONE = "AA:BB:CC:DD:EE:01";
    private static final long OFF = 10_000;
    private static final class Walk {
        final DiLink5SwitchOffVisit visit = new DiLink5SwitchOffVisit();
        final ProximityEvaluator evaluator;
        String mode = MODE;
        long revision = 1;

        Walk(boolean strict) {
            evaluator = new ProximityEvaluator(new ProximityEvaluator.Config(-15, -26, 6_000, 2_000,
                    5_000, 2_000, 1_000, ProximityEvaluator.UnlockTrigger.AWAY_TO_NEAR), strict);
        }

        ProximityEvaluator.Snapshot read(long delta, Integer raw) throws Exception {
            return read(delta, raw, delta);
        }

        ProximityEvaluator.Snapshot read(long delta, Integer raw, long proofAt) throws Exception {
            boolean on = delta < 0;
            BluetoothConnectionEvidence proof = delta == 2788 ? null : BluetoothConnectionEvidence.parse(
                    BluetoothConnectionEvidenceTest.packet(raw == null ? "disconnected" : "connected",
                            OFF + proofAt).put("connectionModeGeneration", mode));
            return visit.observe(evaluator, PHONE, raw, OFF + delta, on ? 2 : 0, !on, !on,
                    raw != null, proof, mode, revision);
        }

        void restart() throws Exception {
            for (int[] row : new int[][]{{-9071,0},{-8004,0},{-7079,-1},{-6005,-1},{-5072,-2},{-3951,-4}})
                assertFalse(read(row[0], row[1]).lockCandidate);
            evaluator.reset(); // the relay revokes an unknown native reading
            assertFalse(read(2788, null).lockCandidate);
            assertFalse(read(6455, null).lockCandidate);
            assertEquals(evaluator.requiresAwayBeforeDisconnect(), visit.awaitingDeparture());
        }
    }

    @Test public void reconstructedSwitchOffWalkFrom2565DepartsOnFreshConnectedAwayOnly() throws Exception {
        for (boolean strict : new boolean[]{true, false}) {
            Walk walk = new Walk(strict);
            walk.restart();
            walk.evaluator.reset(); // a status poll revoked the missing signal
            int departures = 0;
            for (int[] row : new int[][]{
                    {9055,-30},{10349,-37},{12511,-35},{14041,-34},{15033,-37},{16044,-38},
                    {17243,-37},{18044,-31},{20041,-29},{21439,-30},{22061,-27},{23417,-37},
                    {24053,-38},{25021,-36},{26032,-35},{27008,-35},{27985,-35},{28981,-38},
                    {30001,-37},{30995,-38},{31985,-38},{33003,-38},{33993,-38},{34989,-38},
                    {36002,-38},{36996,-38},{38001,-38},{39107,-38}}) {
                ProximityEvaluator.Snapshot s = walk.read(row[0], row[1]);
                if (s.event == DEPARTURE) departures++;
                assertEquals(row[0] >= 12511, s.lockCandidate);
                assertEquals(strict && row[0] < 12511, walk.visit.awaitingDeparture());
            }
            assertEquals(1, departures);
            assertFalse(walk.read(40004, null).lockCandidate);
            assertTrue(walk.read(43388, null).lockCandidate);
        }
    }

    @Test public void radioLossCannotLockAndStrongDropLocksOnlyWithoutTheAwayRequirement() throws Exception {
        for (boolean strict : new boolean[]{true, false}) {
            for (boolean reconnect : new boolean[]{true, false}) {
                Walk walk = new Walk(strict);
                walk.restart();
                if (reconnect) {
                    walk.read(9055, -8);
                    walk.read(10349, -10);
                }
                for (int at = 11500; at <= 70000; at += 2500)
                    assertEquals(!strict && reconnect && at >= 14000, walk.read(at, null).lockCandidate);
            }
        }
    }

    @Test public void expiredVisitCannotMakeARestartedPhoneAbsentForAnotherPhonesLock() throws Exception {
        for (boolean strict : new boolean[]{true, false}) {
            Walk walk = new Walk(strict);
            walk.restart();
            walk.evaluator.reset();
            for (int at = 9000; at <= 80000; at += 2500) {
                assertFalse(walk.read(at, null).lockCandidate);
                assertEquals(strict, walk.visit.awaitingDeparture());
            }
            // Fresh Away can satisfy the roster but expired Near cannot trigger a new lock.
            for (int at = 81000; at <= 85000; at += 1000)
                assertFalse(walk.read(at, -38).lockCandidate);
            assertFalse(walk.visit.awaitingDeparture());
        }
    }

    @Test public void stalePairDuplicateProofAndScopeChangesCannotSeedVisit() throws Exception {
        for (String change : new String[]{"stale", "duplicate", "revision", "mode", "expiry"}) {
            Walk walk = new Walk(true);
            walk.read(-5000, -8);
            walk.read(-4000, -10, change.equals("duplicate") ? -5000 : -4000);
            if (change.equals("revision")) walk.revision++;
            if (change.equals("mode")) walk.mode = "00000000-0000-0000-0000-000000000002";
            walk.read(change.equals("stale") ? 30000 : 2788, null);
            int start = change.equals("expiry") ? 62000 : 34000;
            for (int at = start; at <= start + 5000; at += 1000)
                assertFalse(change, walk.read(at, -38).lockCandidate);
        }
    }
}
