package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Unit tests for Sealion 7's {@code 0x2140440a} ({@code KEY_BATTERY_LEVELR}) burst classifier,
 * modelling the live approach, 2-minute welcome-zone dwell, walk-away, fob-in-range garage dwell,
 * restart around lock, and door-button auth traces captured on {@code eng.scm.20260603.212028}.
 */
public class Sealion7KeyFobReceiverTest {

    private static final class Event {
        final int mask;
        final long atMs;

        Event(int mask, long atMs) {
            this.mask = mask;
            this.atMs = atMs;
        }
    }

    private static void feedBurst(Sealion7KeyFobReceiver.BurstClassifier classifier,
                                  long startMs, int[] values, List<Event> out) {
        long t = startMs;
        for (int v : values) {
            classifier.onFrame(v, t, (mask, at) -> out.add(new Event(mask, at)));
            t += 50L;
        }
        classifier.tick(t - 50L + Sealion7KeyFobReceiver.BURST_GAP_MS,
                (mask, at) -> out.add(new Event(mask, at)));
    }

    @Test
    public void approachAfterFullSilenceEmitsAwayThenSingleNearThenReArmsAfterSilence() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();

        // Car transitions 1 -> 2 (locked) at t=0; activation counts as a burst at t=0.
        classifier.reset(0L, true, 10_000L);

        // +10.7 s: post-lock walk-away (+6 frames, val=0) refreshes lastBurstAtMs without NEAR.
        feedBurst(classifier, 10_700L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertTrue(events.isEmpty());
        long walkAwayEnd = 10_700L + 250L;

        // 59 s of silence is not yet enough to arm AWAY or trigger NEAR.
        classifier.tick(walkAwayEnd + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS - 1_000L,
                (mask, at) -> events.add(new Event(mask, at)));
        assertTrue(events.isEmpty());

        // 60 s of real silence after walk-away -> emits AWAY to arm.
        long armedAt = walkAwayEnd + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS;
        classifier.tick(armedAt, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);

        // Genuine approach at armedAt + 5 s (+6 frames, val=0) emits NEAR once.
        long approachStart = armedAt + 5_000L;
        feedBurst(classifier, approachStart, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(1).mask);

        // +46.2 s while still standing next to locked car (welcome lights cycle #2):
        // +7 frames, val=0 refreshes presence silently (no AWAY, no duplicate NEAR).
        long repoll1Start = approachStart + 46_200L;
        feedBurst(classifier, repoll1Start, new int[]{0, 0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());

        // +36.2 s later (welcome lights cycle #3): +6 frames, val=0 refreshes again silently.
        long repoll2Start = repoll1Start + 36_200L;
        feedBurst(classifier, repoll2Start, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());

        // Still before 60 s silence from repoll #2 -> remains silent (no AWAY yet).
        long repoll2End = repoll2Start + 250L;
        classifier.tick(repoll2End + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS - 1_000L,
                (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(2, events.size());

        // 60 s of silence after walking away -> emits AWAY to re-arm.
        long awayAt = repoll2End + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS;
        classifier.tick(awayAt, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(3, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(2).mask);

        // Next genuine approach (+6 frames, val=0) emits NEAR again.
        feedBurst(classifier, awayAt + 5_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(4, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(3).mask);
    }

    @Test
    public void fobStayingInRangeAfterLockOrInGarageNeverUnlocks() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();

        // Lock at t=0; fob stays beside the car (or hangs in the garage) within PEPS range.
        classifier.reset(0L, true, 10_000L);

        // Post-lock burst at +10.7 s, followed by continuous ~40 s PEPS polls for > 3 minutes.
        long t = 10_700L;
        for (int i = 0; i < 6; i++) {
            feedBurst(classifier, t, new int[]{0, 0, 0, 0, 0, 0}, events);
            t += 40_000L;
        }
        // Zero NEAR and zero AWAY events: every ~40 s poll resets silence before 60 s elapses.
        assertTrue(events.isEmpty());
    }

    @Test
    public void restartAroundLockAbsorbsWalkAwayBurstWithoutFalseUnlock() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();

        // App/worker restarts late around a lock: armPostLockSettle=false, but reset() counts as a burst.
        classifier.reset(100_000L, false, 10_000L);

        // Walk-away burst 10 s after restart must NOT emit NEAR.
        feedBurst(classifier, 110_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertTrue(events.isEmpty());

        // Another poll 40 s later still must NOT emit NEAR.
        feedBurst(classifier, 150_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertTrue(events.isEmpty());

        // Only after 60 s of real silence does an approach emit AWAY + NEAR.
        long silentEnd = 150_250L + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS;
        feedBurst(classifier, silentEnd + 2_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(1).mask);
    }

    @Test
    public void rejectedAndNoiseBurstsResetSilenceAndDoNotEmitNear() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);

        // Wait full 60 s silence -> AWAY emitted.
        long t = 1_000L + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS;
        classifier.tick(t, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);

        // 9-frame active unlock auth burst starting with val=2 is rejected and resets silence.
        feedBurst(classifier, t + 2_000L, new int[]{2, 0, 0, 0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());

        // Passive burst 20 s later (< 60 s after rejected burst) must NOT emit NEAR.
        feedBurst(classifier, t + 22_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());

        // Oversized (> 8 frames) and undersized (< 4 frames) bursts are rejected and reset silence.
        feedBurst(classifier, t + 50_000L, new int[]{0, 0, 0, 0, 0, 0, 0, 0, 0}, events);
        feedBurst(classifier, t + 80_000L, new int[]{0, 0}, events);
        feedBurst(classifier, t + 110_000L, new int[]{0, 0, 0}, events);
        assertEquals(1, events.size());
    }

    @Test
    public void silentPostLockSettleArmsAwayAndHonorsLongerConfiguredQuietWindow() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        // Car locked from afar at t=10_000 with a 90 s configured quiet window (> 60 s hold).
        classifier.reset(10_000L, true, 90_000L);

        // Still silent at 60 s -> quiet window not expired yet.
        classifier.tick(70_000L, (mask, at) -> events.add(new Event(mask, at)));
        assertTrue(events.isEmpty());

        // Quiet window expires at 100_000 -> emits AWAY.
        classifier.tick(100_000L, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);

        // Subsequent approach emits NEAR cleanly.
        feedBurst(classifier, 105_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(1).mask);
    }

    @Test
    public void wakeInMsTargetsBurstFlushAndSilenceExpiryThenSleeps() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);
        assertEquals(Sealion7KeyFobReceiver.PRESENCE_HOLD_MS, classifier.wakeInMs(1_000L));

        // Burst flush deadline takes priority while a burst is open.
        classifier.onFrame(0, 2_000L, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(Sealion7KeyFobReceiver.BURST_GAP_MS, classifier.wakeInMs(2_000L));
        assertEquals(80L, classifier.wakeInMs(2_100L));

        // After silence elapses and AWAY is emitted, no further wakeup is needed until a frame arrives.
        long flushAt = 2_000L + Sealion7KeyFobReceiver.BURST_GAP_MS;
        classifier.tick(flushAt, (mask, at) -> events.add(new Event(mask, at)));
        long awayAt = 2_000L + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS;
        classifier.tick(awayAt, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);
        assertEquals(Long.MAX_VALUE, classifier.wakeInMs(awayAt + 1_000L));
    }

    @Test
    public void reflectionTargetsMatchSealion7TsFrameworkGeneralContract() {
        assertEquals("com.ts.lib.caradapter.general.OnCarGeneralChangedListener",
                Sealion7KeyFobReceiver.LISTENER_CLASS);
        assertEquals("com.ts.lib.caradapter.general.GeneralPacket",
                Sealion7KeyFobReceiver.PACKET_CLASS);
        assertEquals("getKeyBatteryLevelR", Sealion7KeyFobReceiver.PACKET_VALUE_GETTER);
        assertEquals(0x2140440a, Sealion7KeyFobReceiver.PROP_KEY_BATTERY_LEVELR);
    }

    @Test
    public void burstObserverReportsRefreshAwayNearAndRejectedOutcomes() {
        List<String> observed = new ArrayList<>();
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier(
                new Sealion7KeyFobReceiver.BurstObserver() {
                    @Override
                    public void onBurst(int frames, boolean nonZero, long silenceMs, String outcome) {
                        observed.add(outcome + ":" + frames + ":" + nonZero + ":" + silenceMs);
                    }

                    @Override
                    public void onAway(long silenceMs) {
                        observed.add("away:" + silenceMs);
                    }
                });
        List<Event> events = new ArrayList<>();
        classifier.reset(0L, true, 10_000L);

        feedBurst(classifier, 10_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        long firstEnd = 10_250L;
        classifier.tick(firstEnd + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS,
                (mask, at) -> events.add(new Event(mask, at)));
        feedBurst(classifier, firstEnd + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS + 5_000L,
                new int[]{0, 0, 0, 0, 0, 0}, events);
        feedBurst(classifier, firstEnd + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS + 15_000L,
                new int[]{2, 0, 0, 0, 0, 0, 0, 0, 0}, events);

        assertEquals(4, observed.size());
        assertEquals("refresh:6:false:10000", observed.get(0));
        assertEquals("away:60000", observed.get(1));
        assertEquals("near:6:false:65000", observed.get(2));
        assertTrue(observed.get(3).startsWith("rejected:9:true:"));
    }
}
