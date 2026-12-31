package com.overdrive.app.remoteaccess;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

/** Anonymized decision samples from #2565. Times are relative to switch-off. */
public class BleDepartureTest {
    private static final String PHONE = "AA:BB:CC:DD:EE:01";
    private static final long ZERO = 20_000;
    private static final int[][] EARLY = {
            {5100, -30}, {5894, -32}, {8020, -28}, {8929, -33}, {9936, -31}, {10931, -34},
            {11926, -30}, {12937, -29}, {13926, -32}, {14932, -34}, {15946, -35}, {16933, -36},
            {17933, -34}, {18945, -37}, {19932, -37}, {20933, -37}, {21945, -37}, {22942, -37}};
    private static final int[][] ADS = {
            {5633, -82}, {6134, -97}, {6650, -86}, {7414, -86}, {8000, -88}, {8514, -92},
            {9143, -89}, {9667, -96}, {10235, -103}, {10849, -99}, {11422, -102}, {12246, -101},
            {12902, -93}, {13685, -100}, {14241, -96}, {15142, -94}, {15719, -95}, {16258, -106},
            {16781, -92}, {17297, -101}, {18095, -98}, {18672, -98}, {19302, -98}, {22389, -100}};

    private static ProximityEvaluator start(int near, int away, int window, int dwell) {
        return new ProximityEvaluator(new ProximityEvaluator.Config(near, away, window, dwell,
                5_000, 2_000, 1_000, ProximityEvaluator.UnlockTrigger.AWAY_TO_NEAR), true, true);
    }

    private static ProximityEvaluator.Snapshot read(ProximityEvaluator evaluator, int time, Integer raw,
            long retreat) throws Exception {
        JSONObject packet = BluetoothConnectionEvidenceTest.packet(
                raw == null ? "disconnected" : "connected", ZERO + time);
        if (retreat >= 0) packet.put("bleRetreatAtElapsedMs", retreat);
        return evaluator.observe(PHONE, raw, ZERO + time, raw != null, true,
                BluetoothConnectionEvidence.parse(packet));
    }

    // Only feed advertisements that arrived during the actual scan. A delay simulates
    // Android registering the callback after the outward crossing.
    private static long recordedRetreat(int delay, int parked, String source, int omit) {
        DepartureWindow window = new DepartureWindow(PHONE, -32);
        long origin = ZERO + parked;
        for (long t = ZERO; t < origin + 5000 && parked > 0; t += 1000)
            assertFalse(window.connected(t, -29, true));
        int next = 0;
        long start = -1;
        for (int[] sample : EARLY) {
            while (next < ADS.length && ADS[next][0] <= sample[0]) {
                int[] ad = ADS[next++];
                if (start >= 0 && ad[0] >= start + delay && ad[0] != omit)
                    window.advertisement(source, origin + ad[0], ad[1]);
            }
            boolean active = window.connected(origin + sample[0], sample[1], true);
            if (start < 0 && active) start = sample[0];
            assertEquals(sample[0] >= 8929, active);
        }
        assertEquals(8929, start);
        long result = window.disconnected(origin + 23223);
        assertEquals(-1, window.disconnected(origin + 24607));
        return result;
    }

    @Test public void delayedRegistrationAndTimeParkedDoNotConsumeTheWalk() {
        for (int parked : new int[]{0, 60_000, 3_600_000}) {
            for (int delay = 0; delay <= 3000; delay += 100)
                assertEquals(ZERO + parked + 22389, recordedRetreat(delay, parked, PHONE, -1));
        }
        assertEquals(-1, recordedRetreat(0, 0, "AA:BB:CC:DD:EE:02", -1));
        assertEquals(-1, recordedRetreat(0, 0, PHONE, 22389));
        assertEquals(-1, recordedRetreat(8000, 0, PHONE, -1));
    }

    @Test public void scanIsBoundedAndNeedsANewOutwardCrossing() {
        DepartureWindow w = new DepartureWindow(PHONE, -32);
        for (int t = 0; t < 3_600_000; t += 1000)
            assertFalse(w.connected(t, -32 + t / 1000 % 4, true));
        for (int i = 0; i < 120; i++)
            assertEquals(i < 45, w.connected(3_600_000 + i * 1000, -36, true));
        assertFalse(w.connected(3_720_000, -29, true));
        assertTrue(w.connected(3_721_000, -33, true));
        assertFalse(w.connected(3_722_000, -25, true));
        assertFalse(w.connected(3_723_000, -29, true));
        assertFalse(w.connected(3_724_000, -33, true));
    }

    @Test public void aPhoneAtTheEdgeOfNearRarelyScansUntilItHasBeenBack() {
        DepartureWindow w = new DepartureWindow(PHONE, -32);
        int scans = 0;
        boolean on = false;
        for (int t = 0; t < 3_600_000; t += 1000) {
            boolean active = w.connected(t, t / 1000 % 8 < 4 ? -32 : -35, true);
            if (active && !on) scans++;
            on = active;
        }
        assertTrue("scans in an hour: " + scans, scans >= 3 && scans <= 9);
        for (int i = 0; i < 60; i++) assertFalse(w.connected(3_660_000 + i * 1000, -20, true));
        assertTrue(w.connected(3_720_000, -33, true));
    }

    @Test public void anUnreadablePowerNeitherEndsNorStartsAScan() {
        DepartureWindow w = new DepartureWindow(PHONE, -32);
        assertFalse(w.connected(0, -20, true));
        assertFalse(w.connected(1000, -34, false));
        assertTrue(w.connected(2000, -34, true));
        assertTrue(w.connected(3000, -35, false));
        assertTrue(w.connected(4000, -35, true));
    }

    @Test public void aWalkIsLoggedOnceWithoutAnAddress() {
        WalkTrace walk = new WalkTrace();
        for (int t = 0; t < 4; t++) assertNull(walk.note(t * 1000, true, -10 - t, t == 2 ? Integer.MIN_VALUE : 0));
        assertNull(walk.note(4500, null, null, 0));
        assertEquals("-5.0:-10 -4.0:-11 -3.0:-12? -2.0:-13", walk.note(5000, false, null, 0));
        assertNull(walk.note(8000, false, null, 0));
        for (int t = 9; t < 14; t++) assertNull(walk.note(t * 1000, true, -10, 2));
        assertNull("driving is never a walk", walk.note(60_000, false, null, 0));
    }

    @Test public void sustainedReturnLostSamplesAndResetEndTheScan() {
        DepartureWindow w = new DepartureWindow(PHONE, -32);
        assertFalse(w.connected(0, -30, true));
        assertTrue(w.connected(1000, -33, true));
        assertTrue(w.connected(2000, -32, true));
        assertFalse(w.connected(5000, -32, true));
        assertFalse(w.connected(70000, -30, true));
        assertTrue(w.connected(71000, -34, true));
        assertFalse(w.connected(78000, -35, true));
        assertFalse(w.connected(140000, -29, true));
        assertTrue(w.connected(141000, -35, true));
        w.reset();
        assertFalse(w.connected(142000, -37, true));
        assertEquals(-1, w.disconnected(143000));
    }

    @Test public void earlyDisconnectNeedsBothRadioTrendsAndFreshNativeAbsence() throws Exception {
        assertEquals(ZERO + 22389, recordedRetreat(500, 0, PHONE, -1));
        for (int window : new int[]{4000, 6000}) {
            for (int dwell : new int[]{2000, 4000}) {
                checkDisconnect(window, dwell);
            }
        }
    }

    private static void checkDisconnect(int window, int dwell) throws Exception {
        long valid = recordedRetreat(500, 0, PHONE, -1);
        for (long retreat : new long[]{-1, ZERO + 19302, ZERO + 24000, valid}) {
            ProximityEvaluator evaluator = start(-32, -38, window, dwell);
            assertFalse(read(evaluator, 1428, null, -1).lockCandidate);
            assertFalse(read(evaluator, 3441, null, -1).lockCandidate);
            assertFalse(read(evaluator, 4276, null, -1).lockCandidate);
            for (int[] sample : EARLY)
                assertFalse(read(evaluator, sample[0], sample[1], -1).lockCandidate);
            assertFalse(read(evaluator, 23223, null, retreat).lockCandidate);
            assertFalse(read(evaluator, 24607, null, -1).lockCandidate);
            boolean qualified = retreat == valid;
            assertEquals(qualified, read(evaluator, 25224, null, -1).lockCandidate);
            for (int at : new int[]{26596, 29602, 32604, 35525, 38241, 41242})
                assertEquals(qualified, read(evaluator, at, null, -1).lockCandidate);
        }
    }

    @Test public void otherPlatformsStillNeedAwayAndDisabledRuleIgnoresBle() throws Exception {
        for (boolean requireAway : new boolean[]{true, false}) {
            for (long evidence : new long[]{-1, recordedRetreat(0, 0, PHONE, -1)}) {
                ProximityEvaluator evaluator = new ProximityEvaluator(new ProximityEvaluator.Config(
                        -32, -38, 6000, 2000, 5000, 2000, 1000,
                        ProximityEvaluator.UnlockTrigger.AWAY_TO_NEAR), requireAway, !requireAway);
                for (int[] sample : EARLY) read(evaluator, sample[0], sample[1], -1);
                assertFalse(read(evaluator, 23223, null, evidence).lockCandidate);
                read(evaluator, 24607, null, -1);
                assertEquals(!requireAway, read(evaluator, 26596, null, -1).lockCandidate);
            }
        }
    }

    @Test public void returningToTheDoorCancelsEvidence() throws Exception {
        ProximityEvaluator evaluator = start(-32, -38, 6000, 4000);
        for (int[] sample : EARLY) read(evaluator, sample[0], sample[1], -1);
        read(evaluator, 23000, -25, -1);
        assertFalse(read(evaluator, 23223, null, recordedRetreat(500, 0, PHONE, -1)).lockCandidate);
        assertFalse(read(evaluator, 26596, null, -1).lockCandidate);
    }

    @Test public void weakTailNeedsARecentDropAndContinuousReception() {
        for (int drop : new int[]{-100, -102}) {
            AdvertisementRetreat retreat = new AdvertisementRetreat();
            retreat.sample(0, -89);
            retreat.sample(1000, drop);
            for (int t = 2000; t <= 5000; t += 1000) retreat.sample(t, -96);
            assertEquals(drop == -102 ? 5000 : -1, retreat.retreatAt(5100));
            for (int t = 10000; t <= 13000; t += 1000) retreat.sample(t, -100);
            assertEquals(-1, retreat.retreatAt(13100));
        }
    }

    @Test public void repeatedOrFlatAdvertisementsAndApproachAreInsufficient() {
        AdvertisementRetreat retreat = new AdvertisementRetreat();
        for (int t = 0; t <= 5000; t += 500) retreat.sample(t, -100);
        assertEquals(-1, retreat.retreatAt(5000));
        retreat.sample(5500, -80);
        for (int i = 0; i < 10; i++) retreat.sample(6000, -99);
        retreat.sample(8100, -100);
        assertEquals(-1, retreat.retreatAt(8200));
        retreat.sample(8300, -99);
        assertEquals(8300, retreat.retreatAt(8500));
        retreat.sample(8600, -74);
        assertEquals(-1, retreat.retreatAt(8900));
    }
}
