package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Unit tests for Sealion 7's {@code 0x2140440a} ({@code KEY_BATTERY_LEVELR}) burst classifier,
 * modelling the live approach, 2-minute welcome-zone dwell, walk-away, door-button auth and
 * post-lock walk-away traces captured on {@code eng.scm.20260603.212028}.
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
    public void verifiedTwoMinuteDwellTraceEmitsSingleNearThenAwayAfterSilence() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();

        // Replays live Sealion 7 trace (2026-12-06 22:46:47 -> 22:49:45):
        // Car transitions 1 -> 2 (locked) at t=0; post-lock settle armed.
        classifier.reset(0L, true, 10_000L);

        // +10.7 s: post-lock walk-away (+6 frames, val=0) absorbed as AWAY.
        feedBurst(classifier, 10_700L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);

        // 54.0 s away (silent) -> Approach #1 at +64.7 s (+6 frames, val=0) emits NEAR once.
        feedBurst(classifier, 64_700L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(1).mask);

        // +46.2 s while still standing next to locked car (welcome lights cycle #2):
        // +7 frames, val=0 refreshes presence silently (no AWAY, no duplicate NEAR).
        long repoll1Start = 64_700L + 46_200L;
        feedBurst(classifier, repoll1Start, new int[]{0, 0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());

        // +36.2 s later (welcome lights cycle #3): +6 frames, val=0 refreshes again silently.
        long repoll2Start = repoll1Start + 36_200L;
        feedBurst(classifier, repoll2Start, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());

        // Still before 60 s silence from repoll #2 -> remains NEAR (no AWAY yet).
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
    public void doorHandleAndFobButtonAuthBurstsAndNoiseAreRejected() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);

        // 9-frame active unlock auth burst starting with val=2 (normal fob battery).
        feedBurst(classifier, 5_000L, new int[]{2, 0, 0, 0, 0, 0, 0, 0, 0}, events);
        // 11-frame active lock auth burst starting with val=2.
        feedBurst(classifier, 8_000L, new int[]{2, 2, 2, 0, 0, 0, 0, 0, 0, 0, 0}, events);
        // 9-frame zero burst (> MAX_PROXIMITY_FRAMES = 8) is ignored.
        feedBurst(classifier, 12_000L, new int[]{0, 0, 0, 0, 0, 0, 0, 0, 0}, events);
        // Stray 2-frame and 3-frame noise (< MIN_PROXIMITY_FRAMES = 4) are ignored.
        feedBurst(classifier, 15_000L, new int[]{0, 0}, events);
        feedBurst(classifier, 18_000L, new int[]{0, 0, 0}, events);
        assertTrue(events.isEmpty());
    }

    @Test
    public void postLockWalkAwayBurstIsAbsorbedAsAwayAndDoesNotUnlock() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        // Car just transitioned 1 -> 2 (locked) at t=10_000.
        classifier.reset(10_000L, true, 10_000L);

        // Driver walks away 3 seconds later -> 6-frame val=0 burst absorbed as AWAY.
        feedBurst(classifier, 13_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);

        // Driver returns 7 seconds later -> settle window already consumed, emits NEAR.
        feedBurst(classifier, 20_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(1).mask);
    }

    @Test
    public void silentPostLockSettleArmsAwayWhenNoWalkAwayBurstArrives() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        // Car locked from afar at t=10_000 with a 20 s configured quiet window.
        classifier.reset(10_000L, true, 20_000L);

        // Still silent before quiet window ends -> nothing emitted yet.
        classifier.tick(29_000L, (mask, at) -> events.add(new Event(mask, at)));
        assertTrue(events.isEmpty());

        // Quiet window expires with silence -> emits AWAY so away_to_near mode is armed.
        classifier.tick(30_000L, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(0).mask);

        // Subsequent approach emits NEAR cleanly.
        feedBurst(classifier, 35_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(1).mask);
    }

    @Test
    public void presenceHoldResetsOnEachRepollAndExpiresOnlyAfterFullSilenceWindow() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);

        // Initial 7-frame passive approach emits NEAR.
        feedBurst(classifier, 5_000L, new int[]{0, 0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(0).mask);
        long firstAt = events.get(0).atMs;

        // Re-poll 46 s later refreshes hold; must NOT expire at firstAt + PRESENCE_HOLD_MS.
        feedBurst(classifier, firstAt + 46_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());
        classifier.tick(firstAt + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS + 5_000L,
                (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(1, events.size());

        // Expires once full PRESENCE_HOLD_MS passes after the re-poll's last frame.
        long repollLastFrame = firstAt + 46_000L + 250L;
        classifier.tick(repollLastFrame + Sealion7KeyFobReceiver.PRESENCE_HOLD_MS,
                (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(1).mask);
    }

    @Test
    public void wakeInMsTargetsBurstFlushPostLockSettleAndPresenceExpiry() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);
        assertEquals(Long.MAX_VALUE, classifier.wakeInMs(1_000L));

        // Burst flush deadline.
        classifier.onFrame(0, 2_000L, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(Sealion7KeyFobReceiver.BURST_GAP_MS, classifier.wakeInMs(2_000L));
        assertEquals(80L, classifier.wakeInMs(2_100L));

        // Post-lock settle deadline.
        classifier.reset(10_000L, true, 10_000L);
        assertEquals(Sealion7KeyFobReceiver.POST_LOCK_SETTLE_MS, classifier.wakeInMs(10_000L));
        assertEquals(5_000L, classifier.wakeInMs(20_000L));

        // Presence hold expiry deadline after NEAR.
        classifier.reset(1_000L, false, 10_000L);
        feedBurst(classifier, 5_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        long enteredAt = events.get(0).atMs;
        assertEquals(Sealion7KeyFobReceiver.PRESENCE_HOLD_MS - 1_000L,
                classifier.wakeInMs(enteredAt + 1_000L));
    }
}
