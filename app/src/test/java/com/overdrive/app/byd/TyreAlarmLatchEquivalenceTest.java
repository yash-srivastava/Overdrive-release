package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Random;
import org.junit.Test;

/**
 * TyreAlarmLatch decides exactly what the inline evaluatePressureCorner did: the same fire
 * level, direction, re-arm and latched level on every reading of a seeded random stream.
 */
public class TyreAlarmLatchEquivalenceTest {

    private static final long SEED = 20260212L;
    private static final int SEQUENCES = 20_000;
    private static final int READINGS_PER_CORNER = 60;
    private static final int CORNERS = 4;
    private static final int UNAVAILABLE = BydVehicleData.UNAVAILABLE;

    /** What one evaluation decided, in the terms the caller acts on. */
    private static final class Outcome {
        int fireLevel;
        boolean over;
        boolean rearmed;

        @Override public String toString() {
            return "fire=" + fireLevel + (fireLevel > 0 ? (over ? " over" : " under") : "")
                    + " rearmed=" + rearmed;
        }
    }

    /**
     * Verbatim state machine of BydDataCollector.evaluatePressureCorner as of upstream/main
     * 0106270e8 (before the extraction). Only the notification text, payload and publish are
     * replaced by the recorded Outcome; the re-arm log line becomes Outcome.rearmed and the
     * publish-failure rollback is rollback().
     */
    private static final class FormerPressureCorner {
        private static final int TYRE_ALARM_FIRE_STREAK = 2;
        private static final int TYRE_ALARM_REARM_STREAK = 2;
        private static final int TYRE_KPA_DEAD_STREAK = 4;

        private final int[] tyrePressureLatchedLevel = new int[4];
        private final int[] tyrePressureWarnStreak = new int[4];
        private final int[] tyrePressureCritStreak = new int[4];
        private final int[] tyrePressureNormalStreak = new int[4];
        private final boolean[] tyrePressureEnumEverWorked = new boolean[4];
        private final int[] tyrePressureKpaInvalidStreak = new int[4];

        Outcome evaluatePressureCorner(int i, int kPa, int pState,
                                       int lowWarnKpa, int highWarnKpa, int lowAlertKpa) {
            Outcome out = new Outcome();
            boolean kPaValid = kPa > 0 && kPa != BydVehicleData.UNAVAILABLE;
            boolean enumOver = BydVehicleData.isTyreOverpressureState(pState);
            boolean enumUnder = BydVehicleData.isTyreUnderpressureState(pState);
            boolean stateValid =
                    pState == BydVehicleData.TYRE_PRESSURE_STATE_NORMAL
                            || enumOver || enumUnder;
            boolean enumAlarm = enumOver || enumUnder;
            if (enumAlarm) tyrePressureEnumEverWorked[i] = true;
            if (kPaValid) tyrePressureKpaInvalidStreak[i] = 0;
            else if (tyrePressureKpaInvalidStreak[i] < Integer.MAX_VALUE) tyrePressureKpaInvalidStreak[i]++;

            if (!kPaValid && !stateValid) return out;

            int level = 0;
            boolean under = false, over = false;
            if (enumAlarm) {
                level = 1;
                over = enumOver;
                under = enumUnder;
            }
            if (kPaValid) {
                if (kPa <= lowAlertKpa) { level = 2; under = true; over = false; }
                else if (kPa < lowWarnKpa) { level = Math.max(level, 1); under = true; over = false; }
                else if (kPa > highWarnKpa) { level = Math.max(level, 1); over = true; under = false; }
            }

            if (level == 0) {
                boolean kPaDead = tyrePressureKpaInvalidStreak[i] >= TYRE_KPA_DEAD_STREAK;
                boolean normalConfirmed = kPaValid
                        || (stateValid && tyrePressureEnumEverWorked[i] && kPaDead);
                if (!normalConfirmed) return out;

                tyrePressureWarnStreak[i] = 0;
                tyrePressureCritStreak[i] = 0;
                if (tyrePressureLatchedLevel[i] != 0) {
                    if (++tyrePressureNormalStreak[i] >= TYRE_ALARM_REARM_STREAK) {
                        tyrePressureLatchedLevel[i] = 0;
                        tyrePressureNormalStreak[i] = 0;
                        out.rearmed = true;
                    }
                }
                return out;
            }

            tyrePressureNormalStreak[i] = 0;
            tyrePressureWarnStreak[i]++;
            if (level >= 2) tyrePressureCritStreak[i]++; else tyrePressureCritStreak[i] = 0;

            int warnRequired = enumAlarm ? 1 : TYRE_ALARM_FIRE_STREAK;
            int critRequired = TYRE_ALARM_FIRE_STREAK;

            int fireLevel = 0;
            if (level >= 2 && tyrePressureCritStreak[i] >= critRequired) fireLevel = 2;
            else if (tyrePressureWarnStreak[i] >= warnRequired) fireLevel = 1;

            if (fireLevel > tyrePressureLatchedLevel[i]) {
                tyrePressureLatchedLevel[i] = fireLevel;
                out.fireLevel = fireLevel;
                out.over = over;
            }
            return out;
        }

        /** The catch block of the publish: roll the latch back so the next abnormal read retries. */
        void rollback(int i) {
            tyrePressureLatchedLevel[i] = 0;
        }

        int latchedLevel(int i) {
            return tyrePressureLatchedLevel[i];
        }
    }

    /** Random readings for one corner: kPa around the thresholds, sentinels, dropouts, enum modes. */
    private static final class CornerFeed {
        private final Random random;
        private final int low, high, critical;
        private final int enumMode;
        private int lastKpa = 250;
        private int dropoutLeft;

        CornerFeed(Random random, int low, int high, int critical) {
            this.random = random;
            this.low = low;
            this.high = high;
            this.critical = critical;
            // 0 = enum stuck at normal, 1 = live enum, 2 = enum noise incl. invalid values.
            this.enumMode = random.nextInt(3);
        }

        int nextKpa() {
            if (dropoutLeft > 0) {
                dropoutLeft--;
                return random.nextBoolean() ? UNAVAILABLE : -1;
            }
            int roll = random.nextInt(100);
            if (roll < 6) {
                dropoutLeft = random.nextInt(7); // up to 7 reads, crossing the dead-channel streak
                return random.nextInt(3) == 0 ? 0 : (random.nextBoolean() ? UNAVAILABLE : -1);
            }
            if (roll < 55) return lastKpa; // persisting condition
            int[] edges = {critical - 1, critical, critical + 1, low - 1, low, low + 1,
                    high - 1, high, high + 1};
            if (roll < 80) lastKpa = edges[random.nextInt(edges.length)];
            else lastKpa = 100 + random.nextInt(260);
            return lastKpa;
        }

        int nextState() {
            switch (enumMode) {
                case 0: return BydVehicleData.TYRE_PRESSURE_STATE_NORMAL;
                case 1: return random.nextInt(5) == 0
                        ? random.nextInt(3) : BydVehicleData.TYRE_PRESSURE_STATE_NORMAL;
                default:
                    int[] values = {0, 0, 1, 2, 3, -1, 99, UNAVAILABLE};
                    return values[random.nextInt(values.length)];
            }
        }
    }

    @Test
    public void latchDecidesLikeTheFormerInlineCodeOnSeededRandomReadings() {
        Random random = new Random(SEED);
        int fires = 0, critical = 0, over = 0, rearms = 0, rollbacks = 0;
        for (int seq = 0; seq < SEQUENCES; seq++) {
            int low = 200 + random.nextInt(61);
            int high = 290 + random.nextInt(51);
            int crit = 120 + random.nextInt(61);
            FormerPressureCorner former = new FormerPressureCorner();
            TyreAlarmLatch latch = new TyreAlarmLatch();
            CornerFeed[] feeds = new CornerFeed[CORNERS];
            for (int c = 0; c < CORNERS; c++) feeds[c] = new CornerFeed(random, low, high, crit);

            for (int step = 0; step < READINGS_PER_CORNER; step++) {
                for (int c = 0; c < CORNERS; c++) {
                    int kPa = feeds[c].nextKpa();
                    int state = feeds[c].nextState();
                    Outcome expected = former.evaluatePressureCorner(c, kPa, state, low, high, crit);
                    TyreAlarmLatch.Result actual = latch.evaluate(c, kPa, state, low, high, crit);

                    String where = "seed=" + SEED + " seq=" + seq + " step=" + step + " corner=" + c
                            + " kPa=" + kPa + " state=" + state
                            + " limits=" + low + "/" + high + "/" + crit;
                    int actualFire = actual == null ? 0 : actual.fireLevel;
                    boolean actualRearmed = actual != null && actual.rearmed;
                    assertEquals("fire level, " + where + " expected " + expected, expected.fireLevel, actualFire);
                    if (expected.fireLevel > 0) {
                        assertEquals("direction, " + where, expected.over, actual.over);
                    }
                    assertEquals("re-arm, " + where, expected.rearmed, actualRearmed);
                    assertEquals("latched level, " + where, former.latchedLevel(c), latch.latchedLevel(c));

                    if (expected.fireLevel > 0) {
                        fires++;
                        if (expected.fireLevel == 2) critical++;
                        if (expected.over) over++;
                        if (random.nextInt(8) == 0) { // the publish failed
                            former.rollback(c);
                            latch.rollback(c);
                            rollbacks++;
                            assertEquals("latched level after rollback, " + where,
                                    former.latchedLevel(c), latch.latchedLevel(c));
                        }
                    }
                    if (expected.rearmed) rearms++;
                }
            }
        }
        // The stream must actually exercise every outcome, or a match proves nothing.
        assertTrue("fires " + fires, fires > 10_000);
        assertTrue("critical fires " + critical, critical > 1_000);
        assertTrue("over fires " + over, over > 1_000);
        assertTrue("re-arms " + rearms, rearms > 10_000);
        assertTrue("rollbacks " + rollbacks, rollbacks > 1_000);
    }
}
