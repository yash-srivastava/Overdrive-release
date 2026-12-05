package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Unit tests for Sealion 7's {@code 0x2140440a} ({@code KEY_BATTERY_LEVELR}) burst classifier,
 * modelling the live approach, walk-away, door-button auth and post-lock walk-away traces.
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
    public void approachWalkAwayAndSecondApproachEmitNearAwayNear() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);

        // Approach #1 (welcome lights ON): 6 frames of val=0.
        feedBurst(classifier, 10_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(0).mask);

        // Walk-away #1 without unlocking (welcome lights OFF): 6 frames of val=0.
        feedBurst(classifier, 17_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(1).mask);

        // Approach #2 (welcome lights ON again): 6 frames of val=0 -> NEAR again.
        feedBurst(classifier, 32_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(3, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(2).mask);
    }

    @Test
    public void doorHandleAndFobButtonAuthBurstsAreRejected() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);

        // 9-frame active auth burst starting with val=2 (normal fob battery).
        feedBurst(classifier, 5_000L, new int[]{2, 0, 0, 0, 0, 0, 0, 0, 0}, events);
        // 7-frame zero burst (> MAX_PROXIMITY_FRAMES) is also ignored.
        feedBurst(classifier, 8_000L, new int[]{0, 0, 0, 0, 0, 0, 0}, events);
        // Stray 2-frame noise (< MIN_PROXIMITY_FRAMES) is ignored.
        feedBurst(classifier, 11_000L, new int[]{0, 0}, events);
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
    public void missedDepartureBurstExpiresToAwayAfterWelcomeZoneTimeout() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);

        feedBurst(classifier, 5_000L, new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(1, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(0).mask);

        long enteredAt = events.get(0).atMs;
        classifier.tick(enteredAt + Sealion7KeyFobReceiver.WELCOME_ZONE_TIMEOUT_MS,
                (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(2, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_AWAY, events.get(1).mask);

        // Next approach emits NEAR cleanly.
        feedBurst(classifier, enteredAt + Sealion7KeyFobReceiver.WELCOME_ZONE_TIMEOUT_MS + 5_000L,
                new int[]{0, 0, 0, 0, 0, 0}, events);
        assertEquals(3, events.size());
        assertEquals(Sealion7KeyFobReceiver.MASK_NEAR, events.get(2).mask);
    }

    @Test
    public void wakeInMsTargetsBurstFlushAndWelcomeZoneExpiry() {
        Sealion7KeyFobReceiver.BurstClassifier classifier = new Sealion7KeyFobReceiver.BurstClassifier();
        List<Event> events = new ArrayList<>();
        classifier.reset(1_000L, false, 10_000L);
        assertEquals(Long.MAX_VALUE, classifier.wakeInMs(1_000L));

        classifier.onFrame(0, 2_000L, (mask, at) -> events.add(new Event(mask, at)));
        assertEquals(Sealion7KeyFobReceiver.BURST_GAP_MS, classifier.wakeInMs(2_000L));
        assertEquals(80L, classifier.wakeInMs(2_100L));
    }
}
