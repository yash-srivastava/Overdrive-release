package com.overdrive.app.remoteaccess;

import org.json.JSONObject;
import org.junit.Test;

import static com.overdrive.app.remoteaccess.ProximityEvaluator.Event.*;
import static org.junit.Assert.*;

/** Anonymized decision samples from #2565. Times are relative to door close or switch-off. */
public class WalkAwayEvidenceTest {
    private static final String PHONE = "AA:BB:CC:DD:EE:01";
    private static final long ZERO = 20_000;
    private static final int[][] RECOVERY = {
            {-8452, -22}, {-8233, -21}, {-7536, -24}, {-6684, -20}, {-5590, -9}, {-4706, -13},
            {-3588, -8}, {-2669, -6}, {-1591, -11}, {-706, -8}, {300, -20}, {1301, -20},
            {2318, -22}, {3332, -24}, {4578, -26}, {5303, -26}, {6680, -23}, {7302, -23},
            {8676, -25}, {9306, -25}, {10685, -25}, {11306, -26}, {12684, -27}, {13310, -26},
            {14724, -28}, {15311, -29}, {16685, -31}, {17323, -31}, {18692, -34}, {19318, -36},
            {20694, -36}, {21321, -36}, {22698, -35}, {23322, -37}, {24713, -34}, {25326, -34},
            {26696, -36}, {27325, -36}, {28699, -36}, {29329, -31}, {30704, -31}, {31328, -31},
            {32704, -31}, {33333, -31}, {34727, -31}, {35333, -31}, {36343, -31}};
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

    @Test public void reboundFinishesOnlyOnConfirmedDisconnectAndKeepsAnyPriorEpisode() throws Exception {
        for (int window : new int[]{4000, 6000}) {
            for (int dwell : new int[]{2000, 4000}) {
                ProximityEvaluator evaluator = start(-26, -35, window, dwell);
                long episode = 0;
                for (int[] sample : RECOVERY) {
                    ProximityEvaluator.Snapshot s = read(evaluator, sample[0], sample[1], -1);
                    if (s.event == DEPARTURE) episode = s.episodeId;
                    if (sample[0] >= 29329) assertFalse(s.lockCandidate);
                }
                if (dwell == 4000) assertEquals(0, episode);
                else assertTrue(episode > 0);
                assertFalse(read(evaluator, 37333, null, -1).lockCandidate);
                assertFalse(read(evaluator, 37570, null, -1).lockCandidate);
                ProximityEvaluator.Snapshot result = read(evaluator, 40588, null, -1);
                assertTrue(result.lockCandidate);
                assertEquals(episode == 0 ? DEPARTURE : NONE, result.event);
                if (episode != 0) assertEquals(episode, result.episodeId);
                for (int at : new int[]{43578, 46576, 49577, 52691, 55579})
                    assertEquals(result.episodeId, read(evaluator, at, null, -1).episodeId);
            }
        }
    }

    private static long recordedRetreat() {
        AdvertisementRetreat retreat = new AdvertisementRetreat();
        for (int[] ad : ADS) retreat.sample(ZERO + ad[0], ad[1]);
        return retreat.retreatAt(ZERO + 23212);
    }

    @Test public void earlyDisconnectNeedsBothRadioTrendsAndFreshNativeAbsence() throws Exception {
        assertEquals(ZERO + 22389, recordedRetreat());
        for (int window : new int[]{4000, 6000}) {
            for (long retreat : new long[]{-1, ZERO + 19302, ZERO + 24000, recordedRetreat()}) {
                ProximityEvaluator evaluator = start(-32, -38, window, 4000);
                assertFalse(read(evaluator, 1428, null, -1).lockCandidate);
                assertFalse(read(evaluator, 3441, null, -1).lockCandidate);
                assertFalse(read(evaluator, 4276, null, -1).lockCandidate);
                for (int[] sample : EARLY)
                    assertFalse(read(evaluator, sample[0], sample[1], -1).lockCandidate);
                assertFalse(read(evaluator, 23223, null, retreat).lockCandidate);
                assertFalse(read(evaluator, 24607, null, -1).lockCandidate);
                boolean qualified = retreat == recordedRetreat();
                assertEquals(qualified, read(evaluator, 25224, null, -1).lockCandidate);
                for (int at : new int[]{26596, 29602, 32604, 35525, 38241, 41242})
                    assertEquals(qualified, read(evaluator, at, null, -1).lockCandidate);
            }
        }
    }

    @Test public void aReturnToTheDoorOrExpiredEvidenceCannotLock() throws Exception {
        for (boolean returned : new boolean[]{true, false}) {
            ProximityEvaluator evaluator = start(-26, -35, 6000, 4000);
            for (int[] sample : RECOVERY) read(evaluator, sample[0], sample[1], -1);
            read(evaluator, 37000, returned ? -20 : -31, -1);
            int drop = returned ? 37500 : 40000;
            for (int at = drop; at <= drop + 12000; at += 3000)
                assertFalse(read(evaluator, at, null, -1).lockCandidate);
        }
        ProximityEvaluator evaluator = start(-32, -38, 6000, 4000);
        for (int[] sample : EARLY) read(evaluator, sample[0], sample[1], -1);
        read(evaluator, 23000, -25, -1);
        assertFalse(read(evaluator, 23223, null, recordedRetreat()).lockCandidate);
        assertFalse(read(evaluator, 26596, null, -1).lockCandidate);
    }

    @Test public void anUnrelatedPlatformStillRequiresCurrentAwayReadings() throws Exception {
        ProximityEvaluator evaluator = new ProximityEvaluator(new ProximityEvaluator.Config(-26, -35,
                6000, 4000, 5000, 2000, 1000, ProximityEvaluator.UnlockTrigger.AWAY_TO_NEAR), true);
        for (int[] sample : RECOVERY) read(evaluator, sample[0], sample[1], -1);
        assertFalse(read(evaluator, 37333, null, -1).lockCandidate);
        assertFalse(read(evaluator, 40588, null, -1).lockCandidate);
    }

    @Test public void missingProofOrANewVisitCancelsPendingEvidence() throws Exception {
        for (String cause : new String[]{"missing", "unknown", "power", "reset", "stale"}) {
            ProximityEvaluator evaluator = start(-26, -35, 6000, 4000);
            for (int[] sample : RECOVERY) read(evaluator, sample[0], sample[1], -1);
            switch (cause) {
                case "missing": evaluator.observe(PHONE, null, ZERO + 37000, true, true,
                        BluetoothConnectionEvidence.parse(BluetoothConnectionEvidenceTest.packet(
                                "connected", ZERO + 37000))); break;
                case "unknown": evaluator.observe(PHONE, null, ZERO + 37000, false, true, null); break;
                case "power": evaluator.observe(PHONE, null, ZERO + 37000, false, false, null); break;
                case "reset": evaluator.reset(); break;
                case "stale": evaluator.snapshot(ZERO + 42000); break;
            }
            int at = cause.equals("stale") ? 42100 : 37333;
            assertFalse(read(evaluator, at, null, -1).lockCandidate);
            assertFalse(read(evaluator, at + 3100, null, -1).lockCandidate);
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
