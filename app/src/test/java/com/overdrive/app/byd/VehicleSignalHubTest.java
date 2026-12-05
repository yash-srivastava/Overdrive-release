package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

public class VehicleSignalHubTest {

    @Test
    public void servesOnlyFreshSamplesInTheSameUnit() {
        AtomicLong now = new AtomicLong(1_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.SPEED_KMH, 72.5, 1.0, 900L);
        hub.offer(VehicleSignalHub.GEAR, 4.0, 1.0, 950L);

        assertEquals(72.5, hub.fresh(VehicleSignalHub.SPEED_KMH, 1.0, 100L), 0.0);
        assertEquals(4.0, hub.fresh(VehicleSignalHub.GEAR, 1.0, 50L), 0.0);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.SPEED_KMH, 1.60934, 150L)));
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 49L)));

        now.set(1_001L);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 50L)));
    }

    @Test
    public void olderSamplesCannotReplaceNewerObservations() {
        AtomicLong now = new AtomicLong(2_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.GEAR, 4.0, 1.0, 1_990L);
        hub.offer(VehicleSignalHub.GEAR, 2.0, 1.0, 1_980L);

        assertEquals(4.0, hub.fresh(VehicleSignalHub.GEAR, 1.0, 20L), 0.0);
    }

    @Test
    public void invalidSamplesAreNotPublished() {
        AtomicLong now = new AtomicLong(3_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.GEAR, Double.NaN, 1.0, 3_000L);
        hub.offer(VehicleSignalHub.GEAR, Double.POSITIVE_INFINITY, 1.0, 3_000L);

        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 0L)));
    }
    // ── Pushes: the event value stands for the car's until the hold, else the poller reads ──────────────────────

    private static final int SPEED = VehicleSignalHub.SPEED_KMH;
    private static final long HOLD = VehicleSignalHub.PUSH_HOLD_MS;

    @Test
    public void aPushStandsForTheCarUntilTheHoldWhateverThePollersOwnAge() {
        AtomicLong now = new AtomicLong(10_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 0.0, 1.0);
        assertTrue(hub.pushFed(SPEED));

        now.set(10_000L + HOLD - 1);
        assertEquals(0.0, hub.fresh(SPEED, 1.0, 100L), 0.0);
        now.set(10_000L + HOLD);
        assertEquals(0.0, hub.fresh(SPEED, 1.0, 100L), 0.0);
        now.set(10_000L + HOLD + 1);
        assertTrue("past the hold the poller reads", Double.isNaN(hub.fresh(SPEED, 1.0, 100L)));
    }

    @Test
    public void untilTheFirstPushThePollersReadOnTheirOwnCadence() {
        AtomicLong now = new AtomicLong(10_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(SPEED, 42.0, 1.0, 10_000L);
        assertFalse(hub.pushFed(SPEED));

        now.set(10_100L);
        assertEquals(42.0, hub.fresh(SPEED, 1.0, 100L), 0.0);
        now.set(10_101L);
        assertTrue(Double.isNaN(hub.fresh(SPEED, 1.0, 100L)));
        // A poller that takes none of another's reads always reads.
        assertTrue(Double.isNaN(hub.fresh(SPEED, 1.0, 0L)));
    }

    @Test
    public void aConfirmingReadPastTheHoldKeepsThePushesTrusted() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 0.0, 1.0);
        hub.offer(SPEED, 0.0, 1.0, HOLD + 100L);
        assertTrue(hub.pushFed(SPEED));

        now.set(2 * HOLD);
        assertEquals("the read restarts the hold", 0.0, hub.fresh(SPEED, 1.0, 0L), 0.0);
    }

    @Test
    public void aReadThatDisagreesPastTheHoldMeansAChangeWentUnpushed() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 50.0, 1.0);
        now.set(HOLD + 200L);
        hub.offer(SPEED, 52.4, 1.0, HOLD + 200L);
        assertFalse(hub.pushFed(SPEED));

        now.set(HOLD + 250L);
        assertEquals(52.4, hub.fresh(SPEED, 1.0, 100L), 0.0);
        now.set(HOLD + 301L);
        assertTrue("back on the poller's own 100 ms", Double.isNaN(hub.fresh(SPEED, 1.0, 100L)));

        hub.push(SPEED, 53.0, 1.0);
        assertTrue("the next push trusts them again", hub.pushFed(SPEED));
        assertEquals(53.0, hub.fresh(SPEED, 1.0, 0L), 0.0);
    }

    @Test
    public void aDisagreeingReadWithinTheHoldIsNoEvidence() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 50.0, 1.0);
        // Another reader's live read while the car accelerates; its push may still be queued.
        hub.offer(SPEED, 50.6, 1.0, 300L);
        assertTrue(hub.pushFed(SPEED));
        now.set(500L);
        assertEquals(50.6, hub.fresh(SPEED, 1.0, 0L), 0.0);
    }

    @Test
    public void aPushIsStampedWhenItWasQueuedAndALateQueueIsNotTrusted() {
        AtomicLong now = new AtomicLong(10_000L);
        AtomicLong delay = new AtomicLong(VehicleSignalHub.MAX_PUSH_DELAY_MS + 150L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get, delay::get);
        hub.push(SPEED, 30.0, 1.0);
        assertFalse("pushes from a late queue are old", hub.pushFed(SPEED));
        assertTrue(Double.isNaN(hub.fresh(SPEED, 1.0, 100L)));
        // A live read is newer than the late push and is kept over it.
        hub.offer(SPEED, 31.0, 1.0, 9_990L);
        assertEquals(31.0, hub.fresh(SPEED, 1.0, 100L), 0.0);

        delay.set(80L);
        now.set(10_100L);
        hub.push(SPEED, 32.0, 1.0);
        assertTrue(hub.pushFed(SPEED));
        now.set(10_100L + HOLD - 80L);
        assertEquals(32.0, hub.fresh(SPEED, 1.0, 0L), 0.0);
        now.set(10_100L + HOLD - 79L);
        assertTrue("its age counts from when it was queued", Double.isNaN(hub.fresh(SPEED, 1.0, 0L)));
    }

    @Test
    public void droppedSdkEventsUntrustThePushesUntilTheNextOne() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 20.0, 1.0);
        hub.push(VehicleSignalHub.TURN_FLASH, 2.0, 1.0);
        hub.forgetPushes();
        assertFalse(hub.pushFed(SPEED));
        assertFalse(hub.pushFed(VehicleSignalHub.TURN_FLASH));
        now.set(200L);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.TURN_FLASH, 1.0, 50L)));
    }

    @Test
    public void aPushInAnotherUnitIsNeverServed() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(SPEED, 80.0, 1.60934);
        assertTrue(Double.isNaN(hub.fresh(SPEED, 1.0, 0L)));
        assertEquals(80.0, hub.fresh(SPEED, 1.60934, 0L), 0.0);
    }

    @Test
    public void signalsArePushedApart() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.push(VehicleSignalHub.STOP_LAMP, 3.0, 1.0);
        assertTrue(hub.pushFed(VehicleSignalHub.STOP_LAMP));
        assertFalse(hub.pushFed(VehicleSignalHub.LOW_BEAM));
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.LOW_BEAM, 1.0, 1_000L)));
    }

    @Test
    public void theSummaryCountsPushesReadsAndServedReadingsAndStartsOver() {
        AtomicLong now = new AtomicLong(0L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        assertNull(hub.drainSummary());
        hub.push(SPEED, 10.0, 1.0);
        hub.push(SPEED, 11.0, 1.0);
        hub.fresh(SPEED, 1.0, 0L);
        hub.offer(VehicleSignalHub.STOP_LAMP, 3.0, 1.0, 0L);
        String line = hub.drainSummary();
        assertTrue(line, line.contains("speed 2p/0r/1s"));
        assertTrue(line, line.contains("stop 0p/1r/0s (polled)"));
        assertNull(hub.drainSummary());
    }
}
